package com.householdfinance.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.ledger.MoneyRiskProjection.Finding;
import com.householdfinance.ledger.MoneyRiskProjection.Result;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {
    "workspace.password=synthetic-risk-projection-password",
    "spring.datasource.url=jdbc:h2:mem:riskProjection;DB_CLOSE_DELAY=-1"
})
@ExtendWith(OwnerFixture.class)
@Transactional
class MoneyRiskProjectionTest {
  @Autowired MoneyRiskProjection projection;
  @Autowired MoneyRiskInbox inbox;
  @Autowired LedgerService ledger;
  @Autowired LedgerAuditRepository audit;
  @Autowired CommitmentService commitments;
  @Autowired ActivityReviewService review;
  @Autowired DebtService debts;
  @Autowired PlatformTransactionManager transactions;

  private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
  private String category;

  private static String id() {
    return UUID.randomUUID().toString();
  }

  private String account(String kind, String name, String amount) {
    return ledger.create(new LedgerService.AccountInput(name, kind, today.minusMonths(6), amount,
        "Synthetic opening balance")).id();
  }

  private long revision(String id) {
    return ledger.ownedPosition(today).accounts().stream().filter(a -> a.id().equals(id))
        .findFirst().orElseThrow().revision();
  }

  private String plan(String cash, String name, String direction, String amount, LocalDate due) {
    if (category == null) category = review.category(null, new ActivityReviewService.CategoryInput(
        null, "Synthetic bills", null, false, "0", null, "Synthetic category")).id();
    var rule = new CommitmentService.Rule(name, cash, category, direction, "EXPECTED", "FIXED",
        amount, "ONCE", due, null, null, 0, null);
    String schedule = id();
    commitments.batch(new CommitmentService.Batch(commitments.get().state().revision(), id(),
        "Synthetic expectation", List.of(new CommitmentService.Edit(schedule, 0L, due, false, rule))));
    return schedule + "/" + due;
  }

  private void edit(String occurrence, String action, LocalDate date, String amount, LedgerEntry link) {
    commitments.exception(new CommitmentService.ExceptionInput(commitments.get().state().revision(),
        id(), "Synthetic edit", occurrence, date, amount, false, link == null ? null : link.id,
        action, link == null ? null : revision(link.accountId)));
  }

  private String card(String cash, String name, String amount, String minimum, LocalDate due) {
    return card(cash, name, amount, minimum, due, today.minusDays(5));
  }

  private String card(String cash, String name, String amount, String minimum, LocalDate due,
      LocalDate end) {
    String debt = account("DEBT", name, "-" + amount);
    var terms = new DebtService.Terms(debt, name, "CARD", cash, "9999", "0", "0", today.plusYears(3),
        "0", "0", "Synthetic terms", List.of(new DebtService.Rate(today.minusMonths(6), "0")));
    var s = new DebtService.Statement(id(), end.minusMonths(1), end, due, "Synthetic card",
        minimum != null, amount, "0", "0", "0", "0", amount, minimum, null);
    debts.change(new DebtService.Change(debts.get().state().revision(), id(), "Synthetic card",
        id(), terms, s));
    return debt;
  }

  private LedgerEntry activity(String account, String amount, String status) {
    String ref = id();
    ledger.manual(account, new LedgerService.Manual(revision(account),
        new LedgerService.Row(ref, today, "Synthetic activity", amount, status, "ACTIVITY"),
        "Synthetic evidence", true));
    return ledger.activity(account).stream().filter(e -> e.reference.equals(ref))
        .findFirst().orElseThrow();
  }

  private void pay(String cash, String debt, String amount) {
    var debit = activity(cash, "-" + amount, "BOOKED");
    var credit = activity(debt, amount, "BOOKED");
    review.link(debit.id, new ActivityReviewService.Link(revision(cash), credit.id, revision(debt),
        "CARD_SETTLEMENT", "Synthetic paired payment"));
  }

  private Result now() {
    return projection.calculate(today, 30, 0);
  }

  private static List<Finding> ofKind(Result result, String kind) {
    return result.findings().stream().filter(f -> f.risk().kind().equals(kind)).toList();
  }

  private static Finding only(Result result, String kind) {
    var matches = ofKind(result, kind);
    assertEquals(1, matches.size());
    return matches.getFirst();
  }

  private static String text(Finding f) {
    return String.join(" ", f.risk().details());
  }

  @Test
  void sharingAloneKeepsTheSnoozeAndItsDeliveryIdentityPrivate() {
    String cash = account("CASH", "Current", "20");
    card(cash, "Blue", "50", "25", today.plusDays(3));
    var view = inbox.current();
    var warning = view.items().stream().filter(i -> i.risk().kind().equals("CASH")).findFirst().orElseThrow();
    var quiet = inbox.decide(new MoneyRiskInbox.Decision(view.revision(), warning.id(), "SNOOZE", today.plusDays(7)));
    var owner = AccessContext.actor();
    for (boolean shared : List.of(true, false)) {
      ledger.share(cash, new LedgerService.Sharing(revision(cash), shared));
      assertEquals(quiet, inbox.current());
      assertFalse(inbox.eligible().orElseThrow().contains(warning.id()));
      try {
        AccessContext.enter(new AccessContext.Actor(id(), "Synthetic reader", Set.of("READER"), 0, false));
        assertTrue(inbox.current().items().isEmpty());
        assertTrue(inbox.current().history().isEmpty());
      } finally {
        AccessContext.enter(owner);
      }
    }
    ledger.correctOpening(cash, new LedgerService.OpeningCorrection(
        revision(cash), today.minusMonths(6), "10", "Synthetic balance change"));
    assertTrue(inbox.current().items().stream().anyMatch(i -> i.risk().kind().equals("CASH")
        && i.state().equals("OPEN") && !i.id().equals(warning.id())));
  }

  @Test
  void conflictingStatementDatesRetainDecisionsAndRecoverWithoutChangingOtherBalances() {
    String cash = account("CASH", "Current", "100");
    String other = account("CASH", "Unrelated", "-6");
    String debt = card(cash, "Blue", "50", "25", today.minusDays(1));
    var view = inbox.current();
    var warning = view.items().stream().filter(i -> i.risk().kind().equals("CASH")).findFirst().orElseThrow();
    var quiet = inbox.decide(new MoneyRiskInbox.Decision(view.revision(), warning.id(), "ACKNOWLEDGE", null));
    ledger.correctOpening(debt, new LedgerService.OpeningCorrection(
        revision(debt), today, "-50", "Synthetic date change"));
    var incomplete = inbox.current();
    assertTrue(incomplete.problem().contains("opening"));
    assertTrue(incomplete.items().stream().anyMatch(i -> i.risk().kind().equals("CARD")
        && i.risk().details().stream().anyMatch(d -> d.contains("unknown"))));
    assertTrue(incomplete.items().stream().anyMatch(i -> i.risk().account().equals("Unrelated")
        && i.risk().kind().equals("EVIDENCE")));
    assertTrue(incomplete.history().stream().noneMatch(e -> e.id().equals(warning.id()) && e.event().equals("RESOLVED")));
    assertTrue(inbox.eligible().isEmpty());
    ledger.correctOpening(debt, new LedgerService.OpeningCorrection(
        revision(debt), today.minusMonths(6), "-50", "Synthetic date repair"));
    var fixed = inbox.current();
    assertNull(fixed.problem());
    assertTrue(fixed.items().stream().anyMatch(i -> i.id().equals(warning.id()) && i.state().equals("ACKNOWLEDGED")));
    assertTrue(fixed.history().containsAll(quiet.history()));
    assertEquals(-600L, ledger.ownedPosition(today).accounts().stream()
        .filter(a -> a.id().equals(other)).findFirst().orElseThrow().bookedMinor());
  }

  @Test
  void tomorrowCannotMakeTodaysMinimumUncoveredAndTheStatementIsReservedOnce() {
    String cash = account("CASH", "Current", "50");
    card(cash, "Blue", "40", "40", today);
    plan(cash, "Heat", "EXPENSE", "30", today.plusDays(1));
    var result = now();
    var warning = only(result, "CASH");
    assertEquals(today.plusDays(1), warning.risk().date());
    assertEquals(-2000L, warning.risk().lowMinor());
    assertTrue(text(warning).contains("-€20.00"));
    assertEquals(2000L, warning.risk().gapMinor());
    assertTrue(text(warning).contains("Due through today · €50.00"));
    assertTrue(text(warning).contains("No gap on known minimums"));
    assertFalse(text(warning).contains("Uncovered"));
    assertTrue(ofKind(result, "CARD").isEmpty());
  }

  @Test
  void poolsSimultaneousMinimumsAfterOtherOutgoingsAndBeforeSalary() {
    String cash = account("CASH", "Current", "90");
    card(cash, "Blue", "40", "30", today);
    card(cash, "Green", "45", "35", today);
    plan(cash, "Heat", "EXPENSE", "30", today);
    plan(cash, "Salary", "INCOME", "100", today);
    var result = now();
    var warning = only(result, "CASH");
    assertEquals(today, warning.risk().date());
    assertEquals(-2500L, warning.risk().lowMinor());
    assertTrue(text(warning).contains("Known minimums total €65.00"));
    assertTrue(text(warning).contains("Uncovered minimums total €5.00"));
    assertTrue(text(warning).contains("Blue"));
    assertTrue(text(warning).contains("Green"));
    assertTrue(ofKind(result, "CARD").isEmpty());
  }

  @Test
  void laterMinimumAccountsForEarlierFullReservationAndSameDayExpensesOnce() {
    String cash = account("CASH", "Current", "100");
    card(cash, "Blue", "60", "10", today);
    card(cash, "Green", "50", "25", today.plusDays(1));
    plan(cash, "Heat", "EXPENSE", "20", today.plusDays(1));
    var finding = only(now(), "CASH");
    assertEquals(-3000L, finding.risk().lowMinor());
    assertTrue(text(finding).contains("Conservative forecast for " + today.plusDays(1)
        + " · €40.00 before income − €20.00"));
    assertTrue(text(finding).contains("Uncovered minimums total €5.00"));
  }

  @Test
  void overdueMinimumSurvivesAmpleCashUntilConfirmedLinkedSettlement() {
    String cash = account("CASH", "Current", "200");
    String debt = card(cash, "Blue", "100", "40", today.minusDays(2));
    var original = only(now(), "CARD");
    assertEquals(today.minusDays(2), original.risk().date());
    assertTrue(text(original).contains("remaining €40.00"));
    assertTrue(text(original).contains("Due through today · €200.00"));
    pay(cash, debt, "15");
    var partial = only(now(), "CARD");
    assertEquals(original.key(), partial.key());
    assertNotEquals(original.fingerprint(), partial.fingerprint());
    assertTrue(text(partial).contains("remaining €25.00"));
    pay(cash, debt, "25");
    assertTrue(ofKind(now(), "CARD").isEmpty());
    assertEquals(6000L, debts.get().rows().getFirst().remainingPaymentMinor());
  }

  @Test
  void unchangedOverdueEpisodeKeepsIdentityButEnteringArrearsReopensIt() {
    String cash = account("CASH", "Current", "20");
    card(cash, "Blue", "50", "25", today.minusDays(2));
    var due = only(projection.calculate(today.minusDays(2), 30, 0), "CASH");
    var late = only(projection.calculate(today.minusDays(1), 30, 0), "CASH");
    var later = only(now(), "CASH");
    assertEquals(due.key(), late.key());
    assertNotEquals(due.fingerprint(), late.fingerprint());
    assertEquals(late.key(), later.key());
    assertEquals(late.fingerprint(), later.fingerprint());
    assertTrue(later.risk().title().contains("Overdue"));
    assertTrue(ofKind(now(), "CARD").isEmpty());
  }

  @Test
  void delayedPayPendingDebitAndDistinctEpisodesRespectInclusiveHorizonAndBuffer() {
    String cash = account("CASH", "Current", "100");
    activity(cash, "-30", "PENDING");
    activity(cash, "1000", "PENDING");
    String salary = plan(cash, "Salary", "INCOME", "100", today.minusDays(1));
    assertTrue(now().findings().stream().anyMatch(f -> text(f).contains("Salary expected")));
    edit(salary, "OVERRIDE", today.plusDays(3), null, null);
    String rent = plan(cash, "Rent", "EXPENSE", "80", today.plusDays(1));
    plan(cash, "Water", "EXPENSE", "10", today.plusDays(2));
    plan(cash, "Power", "EXPENSE", "75", today.plusDays(4));
    var before = ledger.ownedPosition(today);
    var budget = review.categories();
    long count = audit.count();
    var result = projection.calculate(today, 4, 1000);
    assertEquals(result, projection.calculate(today, 4, 1000));
    var first = only(result, "CASH");
    assertEquals(-2000L, first.risk().lowMinor());
    assertEquals(3000L, first.risk().gapMinor());
    assertTrue(text(first).contains("pending debits €30.00"));
    assertTrue(text(first).contains("Salary"));
    assertEquals(500L, only(result, "BUFFER").risk().gapMinor());
    assertTrue(ofKind(projection.calculate(today, 3, 1000), "BUFFER").isEmpty());
    assertEquals(before, ledger.ownedPosition(today));
    assertEquals(budget, review.categories());
    assertEquals(count, audit.count());
    edit(rent, "OVERRIDE", today.plusDays(2), "80", null);
    var moved = only(projection.calculate(today, 4, 1000), "CASH");
    assertNotEquals(first.fingerprint(), moved.fingerprint());
    assertEquals(first.risk().lowMinor(), moved.risk().lowMinor());
  }

  @Test
  void brokenMatchPreservesEvidenceAndOverdueCardThenRepairRestoresProjection() {
    String cash = account("CASH", "Current", "25");
    card(cash, "Blue", "40", "20", today.minusDays(1));
    String bill = plan(cash, "Heat", "EXPENSE", "10", today);
    var debit = activity(cash, "-10", "PENDING");
    review.classify(debit.id, new ActivityReviewService.Classification(revision(cash), category,
        "CONFIRMED", "Synthetic classification", false));
    edit(bill, "RESERVE", null, null, debit);
    assertEquals(-2500L, only(now(), "CASH").risk().lowMinor());
    ledger.correct(cash, debit.id, new LedgerService.Correction(revision(cash),
        new LedgerService.Row(debit.reference, today, "Synthetic paid", "-10", "BOOKED", "ACTIVITY"),
        "Synthetic settlement"));
    long count = audit.count();
    var broken = new TransactionTemplate(transactions).execute(status -> {
      var result = now();
      assertFalse(status.isRollbackOnly());
      return result;
    });
    assertNotNull(broken.problem());
    assertTrue(ofKind(broken, "CASH").isEmpty());
    assertTrue(text(only(broken, "CARD")).contains("coverage is unknown"));
    assertTrue(ofKind(broken, "EVIDENCE").stream().anyMatch(f -> f.risk().links().contains("forecast")));
    assertEquals(count, audit.count());
    review.classify(debit.id, new ActivityReviewService.Classification(revision(cash), category,
        "CONFIRMED", "Synthetic classification", false));
    edit(bill, "MATCH", null, null, debit);
    var fixed = now();
    assertNull(fixed.problem());
    assertEquals(-2500L, only(fixed, "CASH").risk().lowMinor());
    assertTrue(ofKind(fixed, "CARD").isEmpty());
  }

  @Test
  void salaryBecomingOverdueChangesTheRiskEvenWhenTheLowIsUnchanged() {
    String cash = account("CASH", "Current", "-20");
    plan(cash, "Salary", "INCOME", "100", today.minusDays(1));
    var before = only(projection.calculate(today.minusDays(1), 30, 0), "CASH");
    var result = now();
    var missed = only(result, "CASH");
    assertEquals(today, missed.risk().date());
    assertEquals(before.key(), missed.key());
    assertEquals(before.risk().lowMinor(), missed.risk().lowMinor());
    assertNotEquals(before.fingerprint(), missed.fingerprint());
    assertTrue(text(missed).contains("Excluded income"));
    assertTrue(ofKind(result, "EVIDENCE").stream().anyMatch(f -> text(f).contains("Salary")));
  }

  @Test
  void staleClosingEvidenceAndUnreviewedActivityAreActionableWithoutAShortfall() {
    var cash = account("CASH", "Current", "200");
    ledger.reconcile(cash, today.minusDays(31), new LedgerService.Reconcile(0L, "200",
        "Synthetic old reconciliation", true, false));
    activity(cash, "-2", "BOOKED");
    var end = today.minusDays(46);
    var debt = card(cash, "Old statement", "10", "5", today.plusDays(1), end);
    ledger.reconcile(debt, end, new LedgerService.Reconcile(0L, "-10",
        "Synthetic closing evidence", true, false));
    var result = now();
    assertEquals(2, result.findings().size());
    var issues = ofKind(result, "EVIDENCE");
    assertTrue(issues.stream().anyMatch(f -> text(f).contains("45 days") && f.risk().links().contains("debts")));
    assertTrue(issues.stream().anyMatch(f -> text(f).contains("30 days") && f.risk().links().contains("review")));
    assertTrue(issues.stream().allMatch(f -> f.key().matches("[a-f0-9]{64}")
        && f.fingerprint().matches("[a-f0-9]{64}")));
  }

  @Test
  void incompleteAndMissingStatementsNeverImplyKnownMinimumsOrExposeSharedAccounts() {
    String cash = account("CASH", "Current", "15");
    card(cash, "Incomplete", "40", null, today.minusDays(2));
    String noStatement = account("DEBT", "No statement", "-15");
    var result = now();
    assertTrue(ofKind(result, "CARD").isEmpty());
    assertTrue(text(only(result, "CASH")).contains("Minimum unknown"));
    assertTrue(ofKind(result, "EVIDENCE").stream().anyMatch(f -> text(f).contains("No debt statement")));
    assertFalse(result.findings().stream().anyMatch(f -> text(f).contains(noStatement)));
    ledger.share(cash, new LedgerService.Sharing(revision(cash), true));
    AccessContext.enter(new AccessContext.Actor(id(), "Synthetic reader", Set.of("READER"), 0, false));
    assertEquals(new Result(false, null, List.of()), now());
  }
}
