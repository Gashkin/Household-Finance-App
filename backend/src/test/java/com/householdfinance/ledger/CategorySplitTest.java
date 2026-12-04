package com.householdfinance.ledger;

import static com.householdfinance.ledger.ActivityReviewService.*;
import static com.householdfinance.ledger.HouseholdReportService.*;
import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.workspace.WorkspaceBackupService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"workspace.password=synthetic-split-password",
    "spring.datasource.url=jdbc:h2:mem:category-splits;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class CategorySplitTest {
  private static final String REASON = "Synthetic checked receipt";
  private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
  private final LocalDate current = today.withDayOfMonth(1);
  private final LocalDate prior = current.minusMonths(1);
  private final LocalDate purchaseDate = current.minusDays(1);

  @Autowired ActivityReviewService review;
  @Autowired LedgerService ledger;
  @Autowired BudgetService budgets;
  @Autowired HouseholdReportService reports;
  @Autowired WorkspaceBackupService backup;
  @Autowired JdbcTemplate jdbc;

  String account;
  String groceries;
  String household;

  @BeforeEach void setUp() {
    var tables = new ArrayList<>(backup.counts().keySet());
    Collections.reverse(tables);
    tables.forEach(table -> jdbc.update("DELETE FROM " + table));
    account = ledger.create(new LedgerService.AccountInput("Synthetic cash", "CASH",
        prior.minusDays(1), "500.00", REASON)).id();
    groceries = category("Groceries");
    household = category("Household");
  }

  @Test void splitAndLaterCreditsKeepSourceIdentityAndUseSeparateBudgetPeriods() {
    var purchase = entry("receipt-100", purchaseDate, "-100.00", "ACTIVITY");
    var template = budgets.template(null, new BudgetService.TemplateInput(null, "Synthetic plan", "200.00",
        "CALENDAR", 1, List.of(new BudgetService.LineInput(groceries,"100.00",true,null),
            new BudgetService.LineInput(household,"100.00",false,null)), REASON));
    var earlier = budgets.instantiate(template.id(),new BudgetService.Instantiate(template.revision(),prior,REASON));
    var later = budgets.instantiate(template.id(),new BudgetService.Instantiate(template.revision(),current,REASON));
    ledger.reconcile(account,purchaseDate,new LedgerService.Reconcile(revision(),"400.00",REASON,true,false));
    var reconciled = ledger.position(purchaseDate);
    var before = preview(prior,purchaseDate);
    var detail = save(purchase.id,purchaseLines("65.01","34.99"),Map.of(),null);

    assertEquals(reconciled,ledger.position(purchaseDate));
    assertEquals(purchase.id,detail.purchase().id);
    assertEquals(purchase.reference,detail.purchase().reference);
    assertEquals(purchase.source,detail.purchase().source);
    assertEquals(purchase.date,detail.purchase().date);
    assertEquals("CONFIRMED",detail.purchase().reviewState);
    assertEquals(1,ledger.activity(account).size());
    assertTrue(review.queue(account,prior,purchaseDate,null,null).getFirst().issues().isEmpty());
    var report = preview(prior,purchaseDate);
    assertNotEquals(before.fingerprint(),report.fingerprint());
    assertEquals(10000L,report.report().actuals().spentMinor());
    assertEquals(1,report.report().activity().size());
    assertEquals(List.of(6501L,3499L),report.report().activity().getFirst().allocations().stream().map(Allocation::spendMinor).toList());
    assertEquals(Map.of(groceries,6501L,household,3499L),actual(earlier.id()));
    assertEquals(10000L,later.rollover().get(groceries));
    assertEquals(3499L,budgets.report(later.id()).carryPreview().amountsMinor().get(groceries));
    assertTrue(budgets.report(later.id()).warnings().stream().anyMatch(w -> w.contains("Earlier period changed")));
    var legacyCsv = HouseholdReportFiles.csv(report.report(),HouseholdReportFiles.Dataset.ACTIVITY);
    assertTrue(legacyCsv.contains("\"source\",\"category\",\"spending_minor\",\"income_minor\",\"review_issue\""));
    assertTrue(legacyCsv.contains(",\"Split\",10000,0,"));
    var csv = HouseholdReportFiles.csv(report.report(),HouseholdReportFiles.Dataset.ALLOCATIONS);
    assertTrue(csv.contains("\"" + purchase.id + "\",\"receipt-100\","));
    assertTrue(csv.contains("\"Groceries\",6501"));
    assertTrue(HouseholdReportFiles.readable(report.report()).contains("Allocation | receipt-100 | Household | EUR 34.99"));

    var refund = entry("late-refund",current,"20.01","ACTIVITY");
    link(purchase.id,refund.id,"REFUND",List.of(line(groceries,"15.00"),line(household,"5.01")));
    var reversal = entry("late-reversal",current,"10.00","ACTIVITY");
    link(purchase.id,reversal.id,"REVERSAL",List.of(line(household,"10.00")));
    assertEquals(Map.of(groceries,6501L,household,3499L),actual(earlier.id()));
    assertEquals(Map.of(groceries,-1500L,household,-1501L),actual(later.id()));
    var refundReport = preview(current,today).report();
    assertEquals(-3001L,refundReport.actuals().spentMinor());
    assertTrue(refundReport.activity().stream().allMatch(row -> purchase.id.equals(row.originalActivityId())
        && purchase.reference.equals(row.originalReference())));
    var refundCsv = HouseholdReportFiles.csv(refundReport,HouseholdReportFiles.Dataset.ALLOCATIONS);
    assertTrue(refundCsv.contains("\"late-refund\",\"" + purchase.id + "\",\"receipt-100\""));
    assertEquals(43001,ledger.position(today).cashMinor());
    assertEquals(3,ledger.activity(account).size());

    var link = new Link(revision(),purchase.id,revision(),"REVERSAL",REASON,
        review.splitDetails(purchase.id).purchase().allocationRevision,null);
    review.unlink(reversal.id,link);
    assertEquals(purchaseDate,ledger.position(today).accounts().getFirst().reconciledDate());
    assertTrue(review.splitDetails(purchase.id).refunds().stream().noneMatch(r -> r.id.equals(reversal.id)));
    assertTrue(ledger.activity(account).stream().filter(e -> e.id.equals(reversal.id)).findFirst().orElseThrow().allocations.isEmpty());
    assertEquals(43001,ledger.position(today).cashMinor());
  }

  @Test void rejectsInvalidTotalsCategoryChangesAndConcurrentReplaysAtomically() throws Exception {
    var purchase = entry("invalid-receipt",purchaseDate,"-100.00","ACTIVITY");
    var transfer = entry("transfer",purchaseDate,"-100.00","TRANSFER");
    long revision = revision();
    var before = ledger.history(account);
    for (var lines : List.of(purchaseLines("65.01","34.98"),purchaseLines("-0.01","100.01"),
        purchaseLines("65.001","34.99"),List.of(line(groceries,"60.00"),line(groceries,"40.00")),
        List.of(line(groceries,"65.01"),line("missing","34.99")))) {
      assertThrows(IllegalArgumentException.class,() -> review.split(purchase.id,
          new SplitChange(revision,0L,lines,Map.of(),null,REASON)));
    }
    assertThrows(IllegalArgumentException.class,() -> review.split(transfer.id,
        new SplitChange(revision,0L,purchaseLines("65.01","34.99"),Map.of(),null,REASON)));
    assertEquals(before.size(),ledger.history(account).size());
    assertTrue(review.splitDetails(purchase.id).purchase().allocations.isEmpty());
    assertEquals("PROVISIONAL",review.splitDetails(purchase.id).purchase().reviewState);

    var input = new SplitChange(revision,0L,purchaseLines("65.01","34.99"),Map.of(),null,REASON);
    var actor = AccessContext.actor();
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = new ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i=0;i<2;i++) jobs.add(pool.submit(() -> {
        AccessContext.enter(actor);
        try {
          start.await();
          review.split(purchase.id,input);
          return true;
        } catch (IllegalArgumentException stale) {
          assertTrue(stale.getMessage().contains("allocations changed"));
          return false;
        } finally {
          AccessContext.clear();
        }
      }));
      start.countDown();
      assertNotEquals(jobs.get(0).get(30,TimeUnit.SECONDS),jobs.get(1).get(30,TimeUnit.SECONDS));
    }
    assertThrows(IllegalArgumentException.class,() -> review.split(purchase.id,input));
    assertEquals(before.size()+1,ledger.history(account).size());
    assertEquals(1,review.splitDetails(purchase.id).purchase().allocationRevision);
    assertEquals(revision,revision());

    var credit = entry("ordinary-credit",current,"100.00","ACTIVITY");
    assertThrows(IllegalArgumentException.class,() -> review.link(credit.id,
        new Link(revision(),purchase.id,revision(),"REFUND",REASON,1L,List.of(line(groceries,"100.00")))));
    var leg = ledger.create(new LedgerService.AccountInput("Synthetic other cash","CASH",prior,"0.00",REASON));
    ledger.manual(leg.id(),new LedgerService.Manual(0L,new LedgerService.Row("counterpart",current,
        "Synthetic transfer leg","100.00","BOOKED","ACTIVITY"),REASON,true));
    var other = ledger.activity(leg.id()).getFirst();
    assertThrows(IllegalArgumentException.class,() -> review.link(purchase.id,
        new Link(revision(),other.id,1L,"TRANSFER",REASON)));
    assertThrows(IllegalArgumentException.class,() -> ledger.correct(account,purchase.id,
        new LedgerService.Correction(revision(),new LedgerService.Row(purchase.reference,purchaseDate,
            "Synthetic correction","-99.00","BOOKED","ACTIVITY"),REASON)));
    assertEquals(1,review.splitDetails(purchase.id).purchase().allocationRevision);
    assertEquals(10000,ledger.position(today).spendingMinor() - LedgerService.spendingContribution(transfer));
  }

  @Test void legacyRefundsRequireExplicitAmountsAndRetirementAndClearPreserveHistory() {
    var purchase = entry("historical-purchase",purchaseDate,"-100.00","ACTIVITY");
    review.classify(purchase.id,new Classification(revision(),groceries,"CONFIRMED",REASON,false));
    var refund = entry("historical-refund",current,"25.00","ACTIVITY");
    review.link(refund.id,new Link(revision(),purchase.id,revision(),"REFUND",REASON));
    review.classify(refund.id,new Classification(revision(),groceries,"PROVISIONAL",REASON,false));
    int before = ledger.history(account).size();
    assertThrows(IllegalArgumentException.class,() -> save(purchase.id,purchaseLines("65.01","34.99"),Map.of(),null));
    assertThrows(IllegalArgumentException.class,() -> save(purchase.id,purchaseLines("80.00","20.00"),
        Map.of(refund.id,List.of(line(household,"25.00"))),null));
    assertEquals(before,ledger.history(account).size());
    var allocated=save(purchase.id,purchaseLines("65.01","34.99"),Map.of(refund.id,List.of(line(household,"25.00"))),null);
    assertEquals("CONFIRMED",allocated.refunds().getFirst().reviewState);
    assertEquals(-2500L,preview(current,today).report().actuals().spentMinor());
    review.category(household,new CategoryInput(0L,"Household",null,true,"0.00",null,REASON));
    review.category(groceries,new CategoryInput(0L,"Groceries",null,true,"0.00",null,REASON));
    assertThrows(IllegalArgumentException.class,() -> review.category(household,
        new CategoryInput(1L,"Household",null,true,"0.00",category("Destination"),REASON)));
    String active = category("Other active costs");
    var revised = List.of(line(groceries,"55.01"),line(household,"34.99"),line(active,"10.00"));
    save(purchase.id,revised,Map.of(),null);
    assertThrows(IllegalArgumentException.class,() -> save(purchase.id,
        List.of(line(household,"35.00"),line(active,"65.00")),Map.of(),null));
    var credit = entry("later-credit",current,"5.00","ACTIVITY");
    link(purchase.id,credit.id,"REFUND",List.of(line(household,"5.00")));
    var cleared = save(purchase.id,List.of(),Map.of(),groceries);
    assertEquals(groceries,cleared.purchase().categoryId);
    assertTrue(cleared.purchase().allocations.isEmpty());
    assertTrue(cleared.refunds().stream().allMatch(e -> e.allocations.isEmpty()
        && purchase.id.equals(e.linkedEntryId) && groceries.equals(e.categoryId)));
    assertEquals(-3000L,preview(current,today).report().categories().getFirst().spendMinor());
    assertTrue(ledger.history(account).stream().filter(a -> a.action.equals("CATEGORY_SPLIT"))
        .allMatch(a -> a.actorId.equals("owner") && a.source.equals(REASON)));
    assertTrue(ledger.history(account).stream().anyMatch(a -> a.action.equals("REFUND_ALLOCATION")
        && a.beforeJson.contains("2500") && a.afterJson.contains("\"allocations\":[]")));
  }

  @Test void ownedAllocationsStayPrivateAndLegacyIncomeReversalStillReducesIncome() {
    var expense = entry("private-category-receipt",purchaseDate,"-100.00","ACTIVITY");
    save(expense.id,purchaseLines("65.01","34.99"),Map.of(),null);
    var income = entry("original-income",purchaseDate,"50.00","ACTIVITY");
    review.classify(income.id,new Classification(revision(),groceries,"CONFIRMED",REASON,false));
    var debit = entry("income-reversal",current,"-10.00","ACTIVITY");
    review.link(debit.id,new Link(revision(),income.id,revision(),"REVERSAL",REASON));
    assertEquals(-1000L,preview(current,today).report().actuals().incomeMinor());
    ledger.share(account,new LedgerService.Sharing(revision(),true));
    var owner = AccessContext.actor();
    try {
      AccessContext.enter(new AccessContext.Actor("other-editor","other",Set.of("EDITOR"),0,false));
      assertThrows(IllegalArgumentException.class,() -> review.splitDetails(expense.id));
      assertThrows(IllegalArgumentException.class,() -> review.split(expense.id,
          new SplitChange(revision(),1L,purchaseLines("40.00","60.00"),Map.of(),null,REASON)));
      assertTrue(ledger.activity(account).stream().allMatch(e -> e.allocations.isEmpty() && e.categoryId==null));
      assertTrue(ledger.history(account).isEmpty());
      var shared = reports.preview(new Filter(Scope.SHARED,PeriodKind.CUSTOM,null,prior,purchaseDate,null,false)).report();
      assertEquals(10000L,shared.actuals().spentMinor());
      assertTrue(shared.categories().isEmpty());
      assertTrue(shared.activity().stream().allMatch(e -> e.allocations().isEmpty() && e.reference()==null && e.originalReference()==null));
    } finally {
      AccessContext.enter(owner);
    }
  }

  private String category(String name) {
    return review.category(null,new CategoryInput(null,name,null,false,"0.00",null,REASON)).id();
  }

  private long revision() { return ledger.position(today).accounts().stream().filter(a -> a.id().equals(account)).findFirst().orElseThrow().revision(); }

  private LedgerEntry entry(String reference,LocalDate date,String euro,String kind) {
    ledger.manual(account,new LedgerService.Manual(revision(),new LedgerService.Row(reference,date,
        "Synthetic " + reference,euro,"BOOKED",kind),REASON,true));
    return ledger.activity(account).stream().filter(e -> e.reference.equals(reference)).findFirst().orElseThrow();
  }

  private AllocationInput line(String category,String euros) { return new AllocationInput(category,euros); }

  private List<AllocationInput> purchaseLines(String first,String second) {
    return List.of(line(groceries,first),line(household,second));
  }

  private SplitDetails save(String purchase,List<AllocationInput> lines,Map<String,List<AllocationInput>> refunds,String fallback) {
    var details = review.splitDetails(purchase);
    return review.split(purchase,new SplitChange(details.revision(),details.purchase().allocationRevision,
        lines,refunds,fallback,REASON));
  }

  private void link(String purchase,String refund,String kind,List<AllocationInput> lines) {
    var details = review.splitDetails(purchase);
    review.link(refund,new Link(details.revision(),purchase,details.revision(),kind,REASON,
        details.purchase().allocationRevision,lines));
  }

  private Preview preview(LocalDate start,LocalDate end) {
    return reports.preview(new Filter(Scope.OWNED,PeriodKind.CUSTOM,null,start,end,null,false));
  }

  private Map<String,Long> actual(String period) {
    return budgets.report(period).rows().stream()
        .collect(Collectors.toMap(BudgetService.Row::categoryId,BudgetService.Row::actualMinor));
  }
}
