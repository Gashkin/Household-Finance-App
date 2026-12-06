package com.householdfinance.workspace;

import static com.householdfinance.ledger.ActivityReviewService.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.BudgetService;
import com.householdfinance.ledger.LedgerService;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

@ExtendWith(OwnerFixture.class)
class CategorySplitRecoveryTest {
  private static final String PASSWORD = "synthetic-split-workspace-password";
  private static final String PASSPHRASE = "synthetic-split-backup-passphrase";
  private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";
  private static final String REASON = "Synthetic recovery evidence";
  private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));

  @TempDir Path root;

  @Test void splitAndRefundSurviveFileRestartAndEncryptedRecoveryWhileLegacyRemainsUnsplit() throws Exception {
    byte[] current, legacy, invalid;
    String account, purchaseId, refundId, periodId, groceryId;
    try (var app = start("source")) {
      var backup = app.getBean(WorkspaceBackupService.class);
      var json = app.getBean(ObjectMapper.class);
      var ledger = app.getBean(LedgerService.class);
      var review = app.getBean(ActivityReviewService.class);
      var budgets = app.getBean(BudgetService.class);
      account = ledger.create(new LedgerService.AccountInput("Synthetic restart account","CASH",today,
          "500.00",REASON)).id();
      groceryId = review.category(null,new CategoryInput(null,"Groceries",null,false,"0.00",null,REASON)).id();
      String household = review.category(null,new CategoryInput(null,"Household",null,false,"0.00",null,REASON)).id();
      var template = budgets.template(null,new BudgetService.TemplateInput(null,"Synthetic budget","120.00","CALENDAR",1,
          List.of(new BudgetService.LineInput(groceryId,"80.00",false,null),
              new BudgetService.LineInput(household,"40.00",false,null)),REASON));
      periodId = budgets.instantiate(template.id(),new BudgetService.Instantiate(template.revision(),today,REASON)).id();
      add(ledger,account,0,"purchase","-100.00");
      purchaseId = ledger.activity(account).getFirst().id;
      review.classify(purchaseId,new Classification(1L,groceryId,"CONFIRMED",REASON,false));
      var old = archive(json,backup.exportBackup(PASSPHRASE));
      legacy = encrypt(json,new WorkspaceBackupService.Archive(9,old.createdAt(),LegacyArchiveFixture.tables(old,9)));

      add(ledger,account,2,"refund","20.01");
      refundId = ledger.activity(account).stream().filter(e -> e.reference.equals("refund")).findFirst().orElseThrow().id;
      review.link(refundId,new Link(3L,purchaseId,3L,"REFUND",REASON));
      review.classify(refundId,new Classification(4L,groceryId,"PROVISIONAL",REASON,false));
      review.split(purchaseId,new SplitChange(5L,0L,List.of(new AllocationInput(groceryId,"65.01"),
          new AllocationInput(household,"34.99")),Map.of(refundId,List.of(new AllocationInput(household,"20.01"))),
          null,REASON));
      ledger.reconcile(account,today,new LedgerService.Reconcile(5L,"420.01",REASON,true,false));
      assertRestored(app,account,purchaseId,refundId,periodId,groceryId);
      current = backup.exportBackup(PASSPHRASE);
      var saved = archive(json,current);
      assertEquals(17, saved.version());
      var tables = new LinkedHashMap<>(saved.tables());
      var entries = tables.get("LEDGER_ENTRIES");
      int id = entries.columns().indexOf("ID"), allocations = entries.columns().indexOf("ALLOCATIONS");
      var rows = entries.rows().stream().map(row -> {
        var copy = new ArrayList<>(row);
        if (refundId.equals(row.get(id))) copy.set(allocations,null);
        return (List<String>) copy;
      }).toList();
      tables.put("LEDGER_ENTRIES",new WorkspaceBackupService.TableData(entries.columns(),rows));
      invalid = encrypt(json,new WorkspaceBackupService.Archive(saved.version(),saved.createdAt(),tables));
    }
    try (var app = start("source")) {
      assertRestored(app,account,purchaseId,refundId,periodId,groceryId);
    }
    try (var app = start("restored")) {
      var backup = app.getBean(WorkspaceBackupService.class);
      var counts = backup.counts();
      assertThrows(IllegalArgumentException.class,() -> backup.restore(invalid,PASSPHRASE,CONFIRM));
      assertEquals(counts,backup.counts());
      backup.restore(current,PASSPHRASE,CONFIRM);
      assertRestored(app,account,purchaseId,refundId,periodId,groceryId);
    }
    try (var app = start("legacy")) {
      app.getBean(WorkspaceBackupService.class).restore(legacy,PASSPHRASE,CONFIRM);
      var purchase = app.getBean(LedgerService.class).activity(account).getFirst();
      assertEquals(purchaseId,purchase.id);
      assertEquals(groceryId,purchase.categoryId);
      assertTrue(purchase.allocations.isEmpty());
      assertEquals(0,purchase.allocationRevision);
      assertEquals(10000L,app.getBean(BudgetService.class).report(periodId).actualMinor());
    }
  }

  private ConfigurableApplicationContext start(String name) {
    var app = new SpringApplicationBuilder(HouseholdFinanceApplication.class).web(WebApplicationType.NONE).run(
        "--spring.datasource.url=jdbc:h2:file:"+root.resolve(name)+";DB_CLOSE_ON_EXIT=FALSE",
        "--workspace.password="+PASSWORD,"--spring.main.banner-mode=off","--logging.level.root=ERROR");
    app.getBean(AccessService.class).ensureOwner();
    return app;
  }

  private WorkspaceBackupService.Archive archive(ObjectMapper json,byte[] encrypted) throws Exception {
    return json.readValue(BackupCrypto.decrypt(encrypted,PASSPHRASE),WorkspaceBackupService.Archive.class);
  }

  private byte[] encrypt(ObjectMapper json,WorkspaceBackupService.Archive archive) throws Exception {
    return BackupCrypto.encrypt(json.writeValueAsBytes(archive),PASSPHRASE);
  }

  private void add(LedgerService ledger,String account,long revision,String reference,String amount) {
    ledger.manual(account,new LedgerService.Manual(revision,new LedgerService.Row(reference,today,
        "Synthetic "+reference,amount,"BOOKED","ACTIVITY"),REASON,true));
  }

  private void assertRestored(ConfigurableApplicationContext app,String account,String purchaseId,String refundId,
      String periodId,String groceryId) {
    var ledger = app.getBean(LedgerService.class);
    var detail = app.getBean(ActivityReviewService.class).splitDetails(purchaseId);
    assertEquals("purchase",detail.purchase().reference);
    assertEquals(6501L,detail.purchase().allocations.getFirst().amountMinor());
    assertEquals(refundId,detail.refunds().getFirst().id);
    assertEquals("CONFIRMED",detail.refunds().getFirst().reviewState);
    assertEquals(2001L,detail.refunds().getFirst().allocations.getFirst().amountMinor());
    assertEquals(2,ledger.activity(account).size());
    var position = ledger.position(today);
    assertEquals(42001L,position.cashMinor());
    assertTrue(position.accounts().getFirst().reconciled());
    var budget = app.getBean(BudgetService.class).report(periodId);
    assertEquals(7999L,budget.actualMinor());
    assertEquals(6501L,budget.rows().stream().filter(row -> row.categoryId().equals(groceryId)).findFirst().orElseThrow().actualMinor());
    assertTrue(ledger.history(account).stream().anyMatch(a -> a.action.equals("CATEGORY_SPLIT") && a.actorId.equals("owner")));
  }
}
