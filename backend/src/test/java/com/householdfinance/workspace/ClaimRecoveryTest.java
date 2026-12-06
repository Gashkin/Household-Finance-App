package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.claims.ClaimService;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.LedgerService;
import com.householdfinance.ledger.NetWorthService;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

@ExtendWith(OwnerFixture.class)
class ClaimRecoveryTest {
  private static final String PASSPHRASE = "synthetic-claim-recovery-passphrase";
  private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";
  private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
  @TempDir Path directory;

  private ConfigurableApplicationContext open(String name) {
    var app = new SpringApplicationBuilder(HouseholdFinanceApplication.class).web(WebApplicationType.NONE).run(
        "--spring.datasource.url=jdbc:h2:file:" + directory.resolve(name) + ";DB_CLOSE_ON_EXIT=FALSE",
        "--workspace.password=synthetic-claim-workspace-password", "--spring.main.banner-mode=off", "--logging.level.root=ERROR");
    app.getBean(AccessService.class).ensureOwner();
    return app;
  }

  private void reviewed(LedgerService ledger, ActivityReviewService review, String account, String category,
      long revision, String ref, String amount) {
    var row = new LedgerService.Row(ref, today, ref, amount, "BOOKED", "ACTIVITY");
    ledger.manual(account, new LedgerService.Manual(revision, row, "Synthetic statement", true));
    String id = ledger.activity(account).stream().filter(e -> ref.equals(e.reference)).findFirst().orElseThrow().id;
    review.classify(id, new ActivityReviewService.Classification(revision + 1, category, "CONFIRMED", "Synthetic review", false));
  }

  private ClaimService.Save decision(String id, long revision, List<ClaimService.Ref> expenses,
      List<ClaimService.Allocation> receipts) {
    return new ClaimService.Save(id, revision, UUID.randomUUID().toString(), "Synthetic payer", "INSURER", null,
        12000L, 8000L, today, today.plusDays(14), "APPROVED", null, expenses, receipts);
  }

  private void verifyPartial(ConfigurableApplicationContext app, ClaimService.Save recorded) {
    var service = app.getBean(ClaimService.class);
    service.save(recorded); // Retrying the pre-backup operation must preserve one allocation and two revisions.
    var claims = service.workspace().claims();
    assertEquals(1, claims.size());
    var result = claims.getFirst();
    assertEquals(recorded.id(), result.id());
    assertEquals(2, result.revision());
    assertEquals(2, result.history().size());
    assertEquals(1, result.expenses().size());
    assertEquals(1, result.receipts().size());
    assertFalse(result.stale());
    assertEquals(5000L, result.receivedMinor());
    assertEquals(3000L, result.outstandingMinor());
    assertEquals(3000L, result.uncertainMinor());
    assertEquals(4000L, result.disallowedMinor());
    assertEquals(43000L, app.getBean(LedgerService.class).position(today).cashMinor());
    var wealth = app.getBean(NetWorthService.class);
    assertEquals(1, wealth.editor().holdings().size());
    assertEquals(900000L, wealth.history(wealth.editor().holdings().getFirst().id()).getFirst().amountMinor());
  }

  @Test void partialReceiptAndHistorySurviveRestartAndEncryptedRestore() throws Exception {
    byte[] encrypted, brokenHistory, duplicateAllocation, inflatedClaim, legacy, netWorthLegacy, claimsLegacy, previousFormat;
    ClaimService.Save recorded;
    try (var app = open("source")) {
      var ledger = app.getBean(LedgerService.class);
      var review = app.getBean(ActivityReviewService.class);
      String account = ledger.create(new LedgerService.AccountInput("Synthetic account", "CASH", today,
          "500.00", "Synthetic evidence")).id();
      String category = review.category(null, new ActivityReviewService.CategoryInput(null, "Synthetic category",
          null, false, "0.00", null, "Synthetic evidence")).id();
      reviewed(ledger, review, account, category, 0, "Synthetic expense", "-120.00");
      reviewed(ledger, review, account, category, 2, "Synthetic receipt", "50.00");
      var service = app.getBean(ClaimService.class);
      var sources = service.workspace().sources();
      var expense = sources.stream().filter(s -> s.amountMinor() == -12000L).findFirst().orElseThrow();
      var receipt = sources.stream().filter(s -> s.amountMinor() == 5000L).findFirst().orElseThrow();
      String id = UUID.randomUUID().toString();
      var refs = List.of(new ClaimService.Ref(expense.id(), expense.fingerprint()));
      service.save(decision(id, 0, refs, List.of()));
      recorded = decision(id, 1, refs, List.of(new ClaimService.Allocation(receipt.id(), receipt.fingerprint(), 5000L)));
      service.save(recorded);
      app.getBean(NetWorthService.class).create(UUID.randomUUID().toString(), new NetWorthService.Create(
          "Synthetic property", NetWorthService.Kind.PROPERTY, null,
          new NetWorthService.Valuation(today, "9000", "Synthetic valuation", true)));
      var json = app.getBean(ObjectMapper.class);
      encrypted = app.getBean(WorkspaceBackupService.class).exportBackup(PASSPHRASE);
      var archive = json.readValue(BackupCrypto.decrypt(encrypted, PASSPHRASE), WorkspaceBackupService.Archive.class);
      assertEquals(18, archive.version());
      previousFormat = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(
          17, archive.createdAt(), LegacyArchiveFixture.tables(archive, 17))), PASSPHRASE);
      netWorthLegacy = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(
          14, archive.createdAt(), LegacyArchiveFixture.tables(archive, 14))), PASSPHRASE);
      claimsLegacy = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(
          15, archive.createdAt(), LegacyArchiveFixture.tables(archive, 15))), PASSPHRASE);
      var tables = new LinkedHashMap<>(archive.tables());
      var revisions = tables.get("CLAIM_REVISIONS");
      int versionColumn = revisions.columns().indexOf("REVISION");
      var missingOriginal = revisions.rows().stream().filter(row -> !"1".equals(row.get(versionColumn))).toList();
      assertEquals(1, missingOriginal.size());
      tables.put("CLAIM_REVISIONS", new WorkspaceBackupService.TableData(revisions.columns(), missingOriginal));
      brokenHistory = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(archive.version(), archive.createdAt(), tables)), PASSPHRASE);
      // Keep every revision internally consistent, but forge a second beneficiary for the same €50 receipt.
      var doubled = new ArrayList<>(revisions.rows());
      String otherClaim = UUID.randomUUID().toString();
      for (var original : revisions.rows()) {
        var row = new ArrayList<>(original);
        String operation = UUID.randomUUID().toString();
        int payloadColumn = revisions.columns().indexOf("PAYLOAD");
        ObjectNode payload = (ObjectNode) json.readTree(row.get(payloadColumn));
        payload.put("id", otherClaim).put("operationId", operation);
        row.set(revisions.columns().indexOf("CLAIM_ID"), otherClaim);
        row.set(revisions.columns().indexOf("OPERATION_ID"), operation);
        row.set(payloadColumn, json.writeValueAsString(payload));
        doubled.add(row);
      }
      tables.put("CLAIM_REVISIONS", new WorkspaceBackupService.TableData(revisions.columns(), doubled));
      duplicateAllocation = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(archive.version(), archive.createdAt(), tables)), PASSPHRASE);
      var inflated = new ArrayList<List<String>>();
      for (var original : revisions.rows()) {
        var row = new ArrayList<>(original);
        if ("2".equals(row.get(versionColumn))) {
          int payloadColumn = revisions.columns().indexOf("PAYLOAD");
          ObjectNode payload = (ObjectNode) json.readTree(row.get(payloadColumn));
          payload.put("submittedMinor", 12001L); // €120.01 from a single reviewed €120 debit
          row.set(payloadColumn, json.writeValueAsString(payload));
        }
        inflated.add(row);
      }
      tables.put("CLAIM_REVISIONS", new WorkspaceBackupService.TableData(revisions.columns(), inflated));
      inflatedClaim = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(archive.version(), archive.createdAt(), tables)), PASSPHRASE);
      legacy = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(
          11, archive.createdAt(), LegacyArchiveFixture.tables(archive, 11))), PASSPHRASE);
    }
    try (var app = open("source")) {
      verifyPartial(app, recorded);
    }
    try (var app = open("recovered")) {
      var backups = app.getBean(WorkspaceBackupService.class);
      var empty = backups.counts();
      assertThrows(IllegalArgumentException.class, () -> backups.restore(brokenHistory, PASSPHRASE, CONFIRM));
      assertEquals(empty, backups.counts());
      assertThrows(IllegalArgumentException.class, () -> backups.restore(duplicateAllocation, PASSPHRASE, CONFIRM));
      assertEquals(empty, backups.counts());
      var overclaim = assertThrows(IllegalArgumentException.class, () -> backups.restore(inflatedClaim, PASSPHRASE, CONFIRM));
      assertEquals("Claimed amount exceeds the linked expenses", overclaim.getMessage());
      assertEquals(empty, backups.counts());
      assertEquals(2L, backups.restore(encrypted, PASSPHRASE, CONFIRM).get("CLAIM_REVISIONS"));
      verifyPartial(app, recorded);
    }
    try (var app = open("previous-format")) {
      var counts = app.getBean(WorkspaceBackupService.class).restore(previousFormat, PASSPHRASE, CONFIRM);
      assertEquals(0L, counts.get("SPLIT_REVISIONS"));
      verifyPartial(app, recorded);
    }
    try (var app = open("legacy")) {
      var counts = app.getBean(WorkspaceBackupService.class).restore(legacy, PASSPHRASE, CONFIRM);
      assertEquals(0L, counts.get("CLAIM_REVISIONS"));
      assertTrue(app.getBean(ClaimService.class).workspace().claims().isEmpty());
      assertEquals(43000L, app.getBean(LedgerService.class).position(today).cashMinor());
      assertTrue(app.getBean(NetWorthService.class).editor().holdings().isEmpty());
    }
    try (var app = open("net-worth-legacy")) {
      var counts = app.getBean(WorkspaceBackupService.class).restore(netWorthLegacy, PASSPHRASE, CONFIRM);
      assertEquals(0L, counts.get("CLAIM_REVISIONS"));
      assertEquals(1, app.getBean(NetWorthService.class).editor().holdings().size());
      assertEquals(43000L, app.getBean(LedgerService.class).position(today).cashMinor());
    }
    try (var app = open("claims-legacy")) {
      var counts = app.getBean(WorkspaceBackupService.class).restore(claimsLegacy, PASSPHRASE, CONFIRM);
      assertEquals(2L, counts.get("CLAIM_REVISIONS"));
      assertEquals(0L, counts.get("WEALTH_HOLDINGS"));
      assertEquals(5000L, app.getBean(ClaimService.class).workspace().claims().getFirst().receivedMinor());
      assertEquals(43000L, app.getBean(LedgerService.class).position(today).cashMinor());
    }
  }
}
