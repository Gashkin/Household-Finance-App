package com.householdfinance.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.AccessService;
import com.householdfinance.workspace.BackupCrypto;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.workspace.WorkspaceBackupService;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.householdfinance.contracts.ContractReview.*;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OwnerFixture.class)
class ContractRecoveryTest {
  @TempDir Path directory;
  private static final String PASSPHRASE = "synthetic-contract-archive-passphrase";
  private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";

  @Test
  void analysisSurvivesRestartEncryptedRecoveryAndLifecycleWithoutCachingTrust() throws Exception {
    byte[] encrypted; String id; SubscriptionAnalysis.Input input; Comparison compared;
    try(var app=start("analysis-source")) {
      var service=app.getBean(ContractsService.class); var analysis=app.getBean(SubscriptionAnalysis.class);
      var today=app.getBean(ContractAlerts.class).today();
      var terms=new Terms("Synthetic streaming","Plan",TermType.ROLLING,today.minusMonths(1),true,
          null,null,null,null,null,today,null,null,Frequency.MONTHLY,null,new Price("12.00","EUR",today.minusMonths(1)),null,null,null);
      var detail=service.create(new ContractsService.Create(UUID.randomUUID().toString().replace("-",""),"Synthetic value",Kind.SUBSCRIPTION,null,terms));
      id=detail.summary().id();
      input=new SubscriptionAnalysis.Input(today.minusDays(30),today,java.util.List.of(),5,"Synthetic diary",
          today,today.plusDays(90),today.plusDays(30),new Price("6.00","EUR",today.plusDays(30)),Frequency.MONTHLY,new Price("2.00","EUR",null),"Synthetic original assumption");
      var preview=analysis.preview(id,new SubscriptionAnalysis.Request(1L,input));
      var decision=analysis.decide(id,new SubscriptionAnalysis.Reviewed(1L,input,preview.fingerprint(),Decision.CANCEL,"CANCEL","Synthetic review"));
      compared=decision.terms().getFirst().term().decisions().getFirst().comparison();
      assertNull(analysis.load(id).input());
      input=new SubscriptionAnalysis.Input(input.from(),input.to(),java.util.List.of(),10,"Synthetic changed diary",
          input.horizonStart(),input.horizonEnd(),today.plusDays(45),new Price("9.00","EUR",today.plusDays(45)),Frequency.YEARLY,new Price("3.00","EUR",null),"Changed assumption");
      analysis.save(id,new SubscriptionAnalysis.Request(2L,input));
      service.confirm(id,detail.latestTermId(),new ContractsService.ConfirmInput(3L,Outcome.CANCELLED,today,today,"Synthetic confirmation",null));
      var reactivated=new Terms("Synthetic streaming","Plan",TermType.ROLLING,today,true,
          null,null,null,null,null,today,null,null,Frequency.MONTHLY,null,new Price("12.00","EUR",today),null,null,null);
      service.reactivate(id,new ContractsService.Reactivate(4L,reactivated));
      assertEquals(input,analysis.load(id).input()); assertNull(analysis.load(id).actual());
      assertEquals(compared,service.detail(id).terms().getFirst().term().decisions().getFirst().comparison());
      encrypted=app.getBean(WorkspaceBackupService.class).exportBackup(PASSPHRASE);
    }
    try(var app=start("analysis-source")) {
      var loaded=app.getBean(SubscriptionAnalysis.class).load(id);
      assertEquals(input,loaded.input()); assertNull(loaded.actual()); assertNull(loaded.perUse());
      assertEquals(compared,app.getBean(ContractsService.class).detail(id).terms().getFirst().term().decisions().getFirst().comparison());
    }
    try(var app=start("analysis-restored")) {
      app.getBean(WorkspaceBackupService.class).restore(encrypted,PASSPHRASE,CONFIRM);
      assertEquals(input,app.getBean(SubscriptionAnalysis.class).load(id).input());
      assertNull(app.getBean(SubscriptionAnalysis.class).load(id).actual());
      assertEquals(compared,app.getBean(ContractsService.class).detail(id).terms().getFirst().term().decisions().getFirst().comparison());
    }
    try(var app=start("analysis-invalid")) {
      var json=app.getBean(ObjectMapper.class);
      var archive=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(BackupCrypto.decrypt(encrypted,PASSPHRASE));
      var table=archive.at("/tables/HOUSEHOLD_CONTRACTS");
      int payload=-1;for(int n=0;n<table.path("columns").size();n++)if(table.path("columns").get(n).asText().equals("PAYLOAD"))payload=n;
      var row=(com.fasterxml.jackson.databind.node.ArrayNode)table.path("rows").get(0);
      var record=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(row.get(payload).asText());
      ((com.fasterxml.jackson.databind.node.ObjectNode)record.path("analysis")).put("uses",1.5);
      row.set(payload,json.getNodeFactory().textNode(json.writeValueAsString(record)));
      var invalid=BackupCrypto.encrypt(json.writeValueAsBytes(archive),PASSPHRASE);
      var backup=app.getBean(WorkspaceBackupService.class);var before=backup.counts();
      assertThrows(IllegalArgumentException.class,()->backup.restore(invalid,PASSPHRASE,CONFIRM));
      assertEquals(before,backup.counts());
      assertEquals(0,app.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM HOUSEHOLD_CONTRACTS",Integer.class));
      var privateArchive=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(BackupCrypto.decrypt(encrypted,PASSPHRASE));
      var privateRow=(com.fasterxml.jackson.databind.node.ArrayNode)privateArchive.at("/tables/HOUSEHOLD_CONTRACTS/rows/0");
      var privateRecord=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(privateRow.get(payload).asText());
      var privateTerms=(com.fasterxml.jackson.databind.node.ObjectNode)privateRecord.at("/terms/0/decisions/0/comparison/basis/0/terms");
      privateTerms.set("references",json.createObjectNode().putNull("billId").put("accountId",UUID.randomUUID().toString()).put("transactionId",UUID.randomUUID().toString()));
      privateRow.set(payload,json.getNodeFactory().textNode(json.writeValueAsString(privateRecord)));
      var privateEnvelope=BackupCrypto.encrypt(json.writeValueAsBytes(privateArchive),PASSPHRASE);
      assertThrows(IllegalArgumentException.class,()->backup.restore(privateEnvelope,PASSPHRASE,CONFIRM));
      assertEquals(before,backup.counts());
    }
    try(var app=start("analysis-legacy")) {
      var json=app.getBean(ObjectMapper.class);
      var archive=json.readValue(BackupCrypto.decrypt(encrypted,PASSPHRASE),WorkspaceBackupService.Archive.class);
      var tables=new LinkedHashMap<>(archive.tables()); var contracts=tables.get("HOUSEHOLD_CONTRACTS");
      var rows=new java.util.ArrayList<java.util.List<String>>();
      for(var row:contracts.rows()) {
        var copy=new java.util.ArrayList<>(row);int payload=contracts.columns().indexOf("PAYLOAD");
        var record=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(copy.get(payload));record.remove("analysis");
        for(var term:record.path("terms"))for(var decision:term.path("decisions"))((com.fasterxml.jackson.databind.node.ObjectNode)decision).remove("comparison");
        copy.set(payload,json.writeValueAsString(record));rows.add(copy);
      }
      tables.put("HOUSEHOLD_CONTRACTS",new WorkspaceBackupService.TableData(contracts.columns(),rows));
      var old=BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(9,archive.createdAt(),tables)),PASSPHRASE);
      app.getBean(WorkspaceBackupService.class).restore(old,PASSPHRASE,CONFIRM);
      assertNull(app.getBean(SubscriptionAnalysis.class).load(id).input());
      assertNull(app.getBean(ContractsService.class).detail(id).terms().getFirst().term().decisions().getFirst().comparison());
    }
  }

  @Test
  void migratesVersionFourAndRestoresContractHistoryAndAlertDisposition() throws Exception {
    String source = url("source");
    Flyway.configure().dataSource(source, "sa", "").locations("classpath:db/migration").target("4").load().migrate();
    var baseline = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(source, "sa", ""));
    baseline.update("INSERT INTO ACCOUNTS(ID,NAME,TYPE,BALANCE) VALUES('synthetic','Synthetic retained cash','Cash',12.34)");
    ContractsService.Detail snapshot;
    LocalDate snooze;
    byte[] currentBackup;
    byte[] legacyBackup;
    byte[] versionEightBackup;
    try (var app = start("source")) {
      var service = app.getBean(ContractsService.class);
      var alerts = app.getBean(ContractAlerts.class);
      var backup = app.getBean(WorkspaceBackupService.class);
      assertEquals(1L, backup.counts().get("ACCOUNTS"));
      assertEquals(0L, backup.counts().get("HOUSEHOLD_CONTRACTS"));
      var today = alerts.today();
      snooze = today.plusDays(10);
      var terms = new Terms("Synthetic insurer", "Synthetic renewal", TermType.FIXED, today.minusYears(1), true,
          new DatedEvidence(Certainty.VERIFIED, today.plusDays(29), "Synthetic policy", null),
          null, null, null, null, null, null, null, Frequency.YEARLY,
          null, new Price("124.00", "EUR", today.minusYears(1)), null, null, null);
      var stored = service.create(new ContractsService.Create(UUID.randomUUID().toString().replace("-", ""),
          "Synthetic annual contract", Kind.CONTRACT, null, terms));
      var id = stored.summary().id();
      var termId = stored.latestTermId();
      snapshot = service.decide(id, termId, new ContractsService.DecisionInput(1L, Decision.RENEW, today, "Synthetic comparison"));
      var row = alerts.inbox().notifications().getFirst();
      alerts.change(id, termId, new ContractAlerts.Change(ContractAlerts.Action.SNOOZE, snooze, row.timing()));

      var jdbc = app.getBean(JdbcTemplate.class);
      jdbc.update("INSERT INTO REVIEW_EMAIL_PREFERENCES VALUES('owner','synthetic@example.test',TRUE,TRUE,NULL,NULL,NULL,CURRENT_TIMESTAMP,0)");
      jdbc.update("INSERT INTO REVIEW_EMAIL_DELIVERIES VALUES(?, 'owner', ?, ?, ?, 'synthetic@example.test', 'RETRY', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
          ReviewEmails.hash("synthetic-delivery"), id, termId, row.timing());

      currentBackup = backup.exportBackup(PASSPHRASE);
      var json = app.getBean(ObjectMapper.class);
      var parsed = json.readValue(BackupCrypto.decrypt(currentBackup, PASSPHRASE), WorkspaceBackupService.Archive.class);
      assertEquals(9, parsed.version());
      var v8 = new LinkedHashMap<>(parsed.tables());
      v8.remove("REVIEW_EMAIL_PREFERENCES");
      v8.remove("REVIEW_EMAIL_DELIVERIES");
      versionEightBackup = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(8, parsed.createdAt(), v8)), PASSPHRASE);
      var legacy = new LinkedHashMap<>(parsed.tables());
      legacy.remove("HOUSEHOLD_CONTRACTS");
      legacy.remove("CONTRACT_REVIEW_ALERTS");
      legacy.remove("REVIEW_EMAIL_PREFERENCES");
      legacy.remove("REVIEW_EMAIL_DELIVERIES");
      legacyBackup = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(7, parsed.createdAt(), legacy)), PASSPHRASE);
    }

    try (var app = start("source")) {
      assertRestored(app, snapshot, snooze);
      var jdbc = app.getBean(JdbcTemplate.class);
      assertTrue(jdbc.queryForObject("SELECT ENABLED FROM REVIEW_EMAIL_PREFERENCES", Boolean.class));
      assertEquals("RETRY", jdbc.queryForObject("SELECT STATE FROM REVIEW_EMAIL_DELIVERIES", String.class));
    }
    try (var app = start("restored")) {
      // Email setup can precede importing the first financial backup.
      app.getBean(JdbcTemplate.class).update("INSERT INTO REVIEW_EMAIL_PREFERENCES VALUES('owner','previous@example.test',TRUE,TRUE,NULL,NULL,NULL,CURRENT_TIMESTAMP,0)");
      app.getBean(WorkspaceBackupService.class).restore(currentBackup, PASSPHRASE, CONFIRM);
      assertRestored(app, snapshot, snooze);
      var jdbc = app.getBean(JdbcTemplate.class);
      assertFalse(jdbc.queryForObject("SELECT ENABLED FROM REVIEW_EMAIL_PREFERENCES", Boolean.class));
      assertFalse(jdbc.queryForObject("SELECT VERIFIED FROM REVIEW_EMAIL_PREFERENCES", Boolean.class));
      assertEquals("", jdbc.queryForObject("SELECT ADDRESS FROM REVIEW_EMAIL_PREFERENCES", String.class));
      assertEquals("SUPPRESSED", jdbc.queryForObject("SELECT STATE FROM REVIEW_EMAIL_DELIVERIES", String.class));
    }
    try (var app = start("legacy")) {
      var counts = app.getBean(WorkspaceBackupService.class).restore(legacyBackup, PASSPHRASE, CONFIRM);
      assertEquals(1L, counts.get("ACCOUNTS"));
      assertEquals(0L, counts.get("HOUSEHOLD_CONTRACTS"));
      assertEquals(0L, counts.get("CONTRACT_REVIEW_ALERTS"));
    }
    try (var app = start("version-eight")) {
      app.getBean(WorkspaceBackupService.class).restore(versionEightBackup, PASSPHRASE, CONFIRM);
      assertRestored(app, snapshot, snooze);
      assertEquals(0L, app.getBean(JdbcTemplate.class).queryForObject("SELECT COUNT(*) FROM REVIEW_EMAIL_PREFERENCES", Long.class));
    }
  }

  private void assertRestored(ConfigurableApplicationContext app, ContractsService.Detail expected, LocalDate snooze) {
    var id = expected.summary().id();
    var saved = app.getBean(ContractsService.class).detail(id);
    assertEquals(expected.summary(), saved.summary());
    assertEquals(expected.terms().getFirst().term(), saved.terms().getFirst().term());
    var inbox = app.getBean(ContractAlerts.class).inbox();
    assertEquals(1, inbox.notifications().size());
    assertEquals(snooze, inbox.notifications().getFirst().snoozedUntil());
    assertFalse(inbox.notifications().getFirst().unread());
  }

  private String url(String name) {
    return "jdbc:h2:file:" + directory.resolve(name) + ";DB_CLOSE_ON_EXIT=FALSE";
  }

  private ConfigurableApplicationContext start(String name) {
    var app = new SpringApplicationBuilder(HouseholdFinanceApplication.class).web(WebApplicationType.NONE)
        .run("--spring.datasource.url=" + url(name), "--workspace.password=synthetic-contract-recovery-password",
            "--spring.main.banner-mode=off", "--logging.level.root=ERROR");
    app.getBean(AccessService.class).ensureOwner();
    return app;
  }
}
