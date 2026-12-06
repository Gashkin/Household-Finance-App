package com.householdfinance.claims;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.claims.ClaimService.Allocation;
import com.householdfinance.claims.ClaimService.Claim;
import com.householdfinance.claims.ClaimService.Ref;
import com.householdfinance.claims.ClaimService.Save;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.LedgerService;
import com.householdfinance.workspace.WorkspaceBackupService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = {"workspace.password=synthetic-claims-password",
    "spring.datasource.url=jdbc:h2:mem:claim-journey;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc(addFilters = false)
@ExtendWith(OwnerFixture.class)
class ClaimJourneyTest {
  private static final LocalDate DATE = LocalDate.of(2026, 1, 15);
  private static final String REASON = "Synthetic reviewed activity";
  @Autowired ClaimService claims;
  @Autowired MockMvc http;
  @Autowired LedgerService ledger;
  @Autowired ActivityReviewService reviews;
  @Autowired WorkspaceBackupService backup;
  @Autowired AccessService access;
  @Autowired JdbcTemplate db;
  @Autowired ObjectMapper json;
  private String account;
  private String category;

  @BeforeEach void setUp() {
    access.ensureOwner();
    var tables = new ArrayList<>(backup.counts().keySet());
    Collections.reverse(tables);
    tables.forEach(table -> db.update("delete from " + table));
    account = ledger.create(new LedgerService.AccountInput("Synthetic cash", "CASH", DATE, "500.00", REASON)).id();
    category = reviews.category(null, new ActivityReviewService.CategoryInput(null, "Reviewed expense", null,
        false, "0.00", null, REASON)).id();
  }

  private static String uuid() { return UUID.randomUUID().toString(); }
  private long accountRevision() {
    return db.queryForObject("select revision from ledger_accounts where id=?", Long.class, account);
  }
  private String entry(String label, String amount) {
    var saved = ledger.manual(account, new LedgerService.Manual(accountRevision(),
        new LedgerService.Row(label, DATE, label, amount, "BOOKED", "ACTIVITY"), REASON, true));
    String id = db.queryForObject("select id from ledger_entries where account_id=? and reference=?",
        String.class, account, label);
    reviews.classify(id, new ActivityReviewService.Classification(saved.revision(), category, "CONFIRMED", REASON, false));
    return id;
  }
  private Ref ref(String entry) {
    var source = claims.workspace().sources().stream().filter(s -> s.id().equals(entry)).findFirst().orElseThrow();
    return new Ref(source.id(), source.fingerprint());
  }
  private Allocation use(String entry, long amount) {
    var source = ref(entry);
    return new Allocation(source.id(), source.fingerprint(), amount);
  }
  private Claim claim(String id) {
    return claims.workspace().claims().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
  }
  private Save save(String id, long revision, String decision, Long approved, List<Ref> expenses, List<Allocation> receipts) {
    return new Save(id, revision, uuid(), "Synthetic payer", "INSURER",
        expenses.isEmpty() ? "Synthetic claim reference" : null, 12_000L, approved, DATE, DATE.plusDays(14),
        decision, null, expenses, receipts);
  }
  private void assertConflict(Runnable action) {
    assertEquals(409, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
  }
  private void totals(String id, long received, long outstanding, long uncertain, long disallowed, String settlement) {
    var claim = claim(id);
    assertAll(() -> assertEquals(received, claim.receivedMinor()),
        () -> assertEquals(outstanding, claim.outstandingMinor()),
        () -> assertEquals(uncertain, claim.uncertainMinor()),
        () -> assertEquals(disallowed, claim.disallowedMinor()),
        () -> assertEquals(settlement, claim.settlement()));
  }

  @Test void partialApprovalTwoReceiptsAndCorrectionPreserveBankActivityAndImmutableHistory() {
    var firstExpense = entry("Synthetic outlay one", "-90.00");
    var secondExpense = entry("Synthetic outlay two", "-30.00");
    var firstReceipt = entry("Synthetic payment one", "50.00");
    var secondReceipt = entry("Synthetic payment two", "30.00");
    var bank = ledger.position(DATE);
    var audit = ledger.history(account);
    assertEquals(46_000L, bank.cashMinor());
    var expenses = List.of(ref(firstExpense), ref(secondExpense));
    var id = uuid();
    var first = save(id, 0, "SUBMITTED", null, expenses, List.of());
    claims.save(first);
    claims.save(first);
    assertEquals(1, claim(id).revision());
    assertEquals(12_000L, claim(id).uncertainMinor());

    claims.save(save(id, 1, "APPROVED", 8_000L, expenses, List.of()));
    totals(id, 0, 8_000, 8_000, 4_000, "UNPAID");
    var partial = save(id, 2, "APPROVED", 8_000L, expenses, List.of(use(firstReceipt, 5_000)));
    claims.save(partial);
    totals(id, 5_000, 3_000, 3_000, 4_000, "PARTIALLY_RECEIVED");
    var allocated = List.of(use(firstReceipt, 5_000), use(secondReceipt, 3_000));
    claims.save(save(id, 3, "APPROVED", 8_000L, expenses, allocated));
    totals(id, 8_000, 0, 0, 4_000, "FULLY_RECEIVED");
    claims.save(partial);
    assertEquals(4, claim(id).revision());
    var earlierHistory = claim(id).history();

    claims.save(save(id, 4, "APPROVED", 8_000L, expenses, List.of(use(secondReceipt, 3_000))));
    totals(id, 3_000, 5_000, 5_000, 4_000, "PARTIALLY_RECEIVED");
    assertEquals(5, claim(id).history().size());
    assertTrue(claim(id).history().containsAll(earlierHistory));
    assertEquals(bank, ledger.position(DATE));
    assertEquals(audit.size(), ledger.history(account).size());
  }

  @Test void staleWritesAndFailedAtomicCorrectionLeaveClaimsAndBankUnchanged() {
    var a = uuid();
    var b = uuid();
    var receipt = entry("Synthetic separately allocated receipt", "80.00");
    var aPart = use(receipt, 3_000);
    var bPart = use(receipt, 5_000);
    var first = save(a, 0, "APPROVED", 12_000L, List.of(), List.of(aPart));
    claims.save(first);
    claims.save(save(b, 0, "APPROVED", 12_000L, List.of(), List.of(bPart)));
    var beforeA = claim(a);
    var beforeB = claim(b);
    var bank = ledger.position(DATE);
    assertConflict(() -> claims.save(save(a, 0, "APPROVED", 12_000L, List.of(), List.of())));
    assertConflict(() -> claims.save(new Save(first.id(), first.revision(), first.operationId(), "Changed payer",
        first.payerType(), first.manualSource(), first.submittedMinor(), first.approvedMinor(), first.submittedDate(),
        first.expectedDate(), first.decision(), first.planId(), first.expenses(), first.receipts())));
    assertConflict(() -> claims.save(save(a, 1, "APPROVED", 12_000L, List.of(), List.of(use(receipt, 3_001)))));
    assertEquals(beforeA, claim(a));
    assertEquals(beforeB, claim(b));
    assertEquals(bank, ledger.position(DATE));
  }

  @Test void failureAfterInsertRollsBackRevisionAndAllowsExactOperationToBeRetried() {
    var id = uuid();
    var initial = save(id, 0, "SUBMITTED", null, List.of(), List.of());
    claims.save(initial);
    var before = claim(id);
    var update = save(id, 1, "APPROVED", 8_000L, List.of(), List.of());
    // Simulate failure of the real post-insert backup admission check. A legacy
    // oversize row causes that check to fail after the new version is inserted.
    db.update("insert into migration_artifacts(created_at,artifact_type,import_id,payload) values(current_timestamp,?,?,?)",
        "SYNTHETIC", "claims-capacity-fixture", "x".repeat(1_800_000));
    var rejected = assertThrows(IllegalArgumentException.class, () -> claims.save(update));
    assertTrue(rejected.getMessage().contains("backup limit"));
    assertEquals(before, claim(id));
    db.update("delete from migration_artifacts where import_id=?", "claims-capacity-fixture");
    claims.save(update);
    totals(id, 0, 8_000, 8_000, 4_000, "UNPAID");
    assertEquals(2, claim(id).revision());
  }

  @Test void merchantRefundMustMatchItsOriginalAndClosedClaimRetainsOnlyAlreadyReceivedMoney() {
    var expense = entry("Purchase covered by refund", "-120.00");
    var otherExpense = entry("Different purchase", "-120.00");
    var credit = entry("Merchant refund", "50.00");
    var reversal = entry("Reversed purchase", "-12.00");
    var reversedBy = entry("Reversal", "12.00");
    reviews.link(reversedBy, new ActivityReviewService.Link(accountRevision(), reversal, accountRevision(), "REVERSAL", REASON));
    reviews.link(credit, new ActivityReviewService.Link(accountRevision(), expense, accountRevision(), "REFUND", REASON));
    var candidates = claims.workspace().sources();
    assertFalse(candidates.stream().anyMatch(s -> s.id().equals(reversedBy) || s.id().equals(reversal)));
    var id = uuid();
    var wrong = save(id, 0, "APPROVED", 8_000L, List.of(ref(otherExpense)), List.of(use(credit, 5_000)));
    assertThrows(IllegalArgumentException.class, () -> claims.save(wrong));
    assertTrue(claims.workspace().claims().isEmpty());
    var source = List.of(ref(expense));
    var allocation = List.of(use(credit, 5_000));
    claims.save(save(id, 0, "DRAFT", null, source, List.of()));
    assertEquals(0L, claim(id).uncertainMinor());
    claims.save(save(id, 1, "QUERIED", null, source, List.of()));
    assertEquals(12_000L, claim(id).uncertainMinor());
    claims.save(save(id, 2, "APPROVED", 8_000L, source, allocation));
    claims.save(save(id, 3, "REJECTED", null, source, allocation));
    var denied = claim(id);
    assertAll(() -> assertEquals(5_000L, denied.receivedMinor()),
        () -> assertEquals(7_000L, denied.disallowedMinor()),
        () -> assertEquals(0L, denied.outstandingMinor()),
        () -> assertEquals(0L, denied.uncertainMinor()));
    claims.save(save(id, 4, "WITHDRAWN", null, source, allocation));
    assertEquals(0L, claim(id).uncertainMinor());
    assertEquals(5_000L, claim(id).receivedMinor());
  }

  private void assertNeedsReview(Claim claim) throws Exception {
    var body = http.perform(get("/api/claims")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
    var response = json.readTree(body).required("claims").required(0);
    assertAll(() -> assertTrue(claim.stale()),
        () -> assertEquals(claim.id(), response.required("id").asText()),
        () -> assertEquals("NEEDS_REVIEW", response.required("settlement").asText()),
        () -> assertTrue(response.required("receivedMinor").isNull()),
        () -> assertTrue(response.required("outstandingMinor").isNull()),
        () -> assertTrue(response.required("disallowedMinor").isNull()),
        () -> assertNull(claim.history().getLast().receivedMinor()),
        () -> assertEquals(0, claim.uncertainMinor()));
  }

  @Test void staleExpenseWithCurrentReceiptWithholdsSettlementUntilEvidenceIsReconfirmed() throws Exception {
    var expense = entry("Purchase", "-120.00");
    var receipt = entry("Current receipt", "50.00");
    var id = uuid();
    var allocated = List.of(use(receipt, 5_000));
    claims.save(save(id, 0, "APPROVED", 8_000L, List.of(ref(expense)), allocated));
    db.update("update ledger_entries set description=? where id=?", "Corrected purchase label", expense);
    var stale = claim(id);
    assertNeedsReview(stale);
    assertEquals(allocated, stale.receipts());
    var memo = claims.outlook().getFirst();
    assertTrue(memo.stale());
    assertEquals(0L, memo.uncertainMinor());
    claims.save(save(id, 1, "APPROVED", 8_000L, List.of(ref(expense)), allocated));
    totals(id, 5_000, 3_000, 3_000, 4_000, "PARTIALLY_RECEIVED");
  }

  @Test void onlyCreditsLinkedToTheOriginalPurchaseCanSettleClaimsOnDebtAccounts() {
    account = ledger.create(new LedgerService.AccountInput("Synthetic card", "DEBT", DATE, "0.00", REASON)).id();
    var purchase = entry("Card purchase", "-120.00");
    var payment = entry("Ordinary card payment", "80.00");
    var refund = entry("Merchant refund", "50.00");
    assertTrue(claims.workspace().sources().stream().noneMatch(s -> s.id().equals(payment) || s.id().equals(refund)));
    var id = uuid();
    var purchaseRefs = List.of(ref(purchase));
    var cardPayment = new Allocation(payment, "0".repeat(64), 8_000L);
    assertConflict(() -> claims.save(save(id, 0, "APPROVED", 8_000L, purchaseRefs, List.of(cardPayment))));
    assertTrue(claims.workspace().claims().isEmpty());

    reviews.link(refund, new ActivityReviewService.Link(accountRevision(), purchase, accountRevision(), "REFUND", REASON));
    var credit = use(refund, 5_000);
    assertThrows(IllegalArgumentException.class, () -> claims.save(save(id, 0, "APPROVED", 8_000L, List.of(), List.of(credit))));
    var bank = ledger.position(DATE);
    claims.save(save(id, 0, "APPROVED", 8_000L, List.of(ref(purchase)), List.of(credit)));
    totals(id, 5_000, 3_000, 3_000, 4_000, "PARTIALLY_RECEIVED");
    assertEquals(bank, ledger.position(DATE));
  }

  @Test void concurrentClaimsCannotBothSpendTheSameReceiptCapacity() throws Exception {
    var receipt = entry("Synthetic contested receipt", "80.00");
    var allocation = use(receipt, 8_000);
    var signal = new CountDownLatch(1);
    var ready = new CountDownLatch(2);
    var actor = AccessContext.actor();
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = new ArrayList<java.util.concurrent.Future<Integer>>();
      for (int i = 0; i < 2; i++) {
        var request = save(uuid(), 0, "APPROVED", 12_000L, List.of(), List.of(allocation));
        jobs.add(pool.submit(() -> {
          AccessContext.enter(actor);
          try {
            ready.countDown();
            assertTrue(signal.await(10, TimeUnit.SECONDS));
            claims.save(request);
            return 200;
          } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
          } finally {
            AccessContext.clear();
          }
        }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      signal.countDown();
      List<Integer> results = new ArrayList<>();
      for (var job : jobs) results.add(job.get(20, TimeUnit.SECONDS));
      Collections.sort(results);
      assertEquals(List.of(200, 409), results);
    }
    var remaining = claims.workspace().claims();
    assertEquals(1, remaining.size());
    assertEquals(8_000L, remaining.getFirst().receivedMinor());
    assertEquals(1, remaining.getFirst().history().size());
  }

  @Test void voidedReceiptHiddenInHistoryCanBeRemovedAndPermissionsApplyToEveryReadAndWrite() throws Exception {
    var label = "Formerly visible payment reference";
    var receipt = entry(label, "50.00");
    var allocation = use(receipt, 5_000);
    var id = uuid();
    claims.save(save(id, 0, "APPROVED", 8_000L, List.of(), List.of(allocation)));
    db.update("update ledger_entries set status='VOID' where id=?", receipt);
    var stale = claim(id);
    assertTrue(stale.stale());
    assertNeedsReview(stale);
    assertFalse(json.writeValueAsString(stale).contains(label));
    assertFalse(json.writeValueAsString(stale).contains(receipt));
    assertEquals(0L, stale.uncertainMinor());
    assertConflict(() -> claims.save(save(id, 1, "APPROVED", 8_000L, List.of(), List.of(allocation))));
    claims.save(save(id, 1, "APPROVED", 8_000L, List.of(), List.of()));
    assertFalse(claim(id).stale());
    totals(id, 0, 8_000, 8_000, 4_000, "UNPAID");
    assertFalse(json.writeValueAsString(claim(id).history()).contains(label));

    var owner = AccessContext.actor();
    try {
      AccessContext.enter(new AccessContext.Actor("owner", "owner", Set.of("READER"), 2, true));
      assertEquals(403, assertThrows(ResponseStatusException.class, claims::workspace).getStatusCode().value());
      var withdrawal = save(id, 2, "WITHDRAWN", null, List.of(), List.of());
      assertEquals(403, assertThrows(ResponseStatusException.class, () -> claims.save(withdrawal)).getStatusCode().value());
      db.update("merge into household_users(id,username,roles,state) key(id) values('editor2','editor2','EDITOR','ACTIVE')");
      AccessContext.enter(new AccessContext.Actor("editor2", "editor2", Set.of("EDITOR"), 1, false));
      assertTrue(claims.workspace().claims().isEmpty());
      assertTrue(claims.workspace().sources().isEmpty());
    } finally {
      AccessContext.enter(owner);
    }
    assertEquals(2, claim(id).revision());
  }
}
