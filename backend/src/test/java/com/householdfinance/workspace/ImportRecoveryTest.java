package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.HouseholdFinanceApplication;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.*;
import com.householdfinance.ledger.*;
import com.householdfinance.ledger.LedgerService.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

@ExtendWith(OwnerFixture.class)
class ImportRecoveryTest {
  @TempDir Path directory;

  private ConfigurableApplicationContext open(String name) {
    var app = new SpringApplicationBuilder(HouseholdFinanceApplication.class)
        .web(WebApplicationType.NONE).run(
            "--spring.datasource.url=jdbc:h2:file:" + directory.resolve(name) + ";DB_CLOSE_ON_EXIT=FALSE",
            "--workspace.password=synthetic-import-workspace-password",
            "--spring.main.banner-mode=off", "--logging.level.root=ERROR");
    app.getBean(AccessService.class).ensureOwner();
    return app;
  }

  @Test void reconciledMigrationSurvivesRestartEncryptedRecoveryAndDeletion() throws Exception {
    var today = LocalDate.now(ZoneId.of("Europe/Dublin"));
    String original = "synthetic source passphrase", password = "synthetic workspace passphrase";
    String source = "\ufeffreference,date,description,amount\r\none," + today + ",Synthetic,-12.34\r\n";
    var input = new PreviewInput(source,"Synthetic period","source.csv",null,null);
    byte[] archive;
    String account, id;
    Approval approval;
    try (var app = open("source")) {
      var service = app.getBean(LedgerService.class);
      account = service.create(new AccountInput("Synthetic","CASH",today,"100","Opening")).id();
      var preview = service.preview(account,input);
      id = preview.id();
      approval = new Approval(preview.revision(),List.of(preview.proposals().getFirst().row()),
          true,List.of(),original,false);
      var saved = service.approve(account,id,approval);
      var result = service.reconcile(account,today,new Reconcile(saved.revision(),"87.66","Closing",true,false));
      assertEquals(0,result.differenceMinor());
    }
    try (var app = open("source")) {
      var service = app.getBean(LedgerService.class);
      assertThrows(IllegalArgumentException.class, () -> service.approve(account,id,approval));
      assertEquals("DUPLICATE",service.preview(account,input).proposals().getFirst().disposition());
      archive = app.getBean(WorkspaceBackupService.class).exportBackup(password);
      assertEquals(1,service.imports(account).getFirst().backupCount());
    }
    try (var app = open("recovered")) {
      var backups = app.getBean(WorkspaceBackupService.class);
      var json = app.getBean(ObjectMapper.class);
      var parsed = json.readValue(BackupCrypto.decrypt(archive,password),WorkspaceBackupService.Archive.class);
      var table = parsed.tables().get("LEDGER_REVIEW_RECORDS");
      table.rows().getFirst().set(table.columns().indexOf("OWNER_ID"), "other-owner");
      var damaged = BackupCrypto.encrypt(json.writeValueAsBytes(parsed),password);
      assertThrows(IllegalArgumentException.class,
          () -> backups.restore(damaged,password,"RESTORE INTO EMPTY WORKSPACE"));
      assertTrue(backups.counts().values().stream().allMatch(n -> n == 0));
      backups.restore(archive,password,"RESTORE INTO EMPTY WORKSPACE");
    }
    try (var app = open("recovered")) {
      var service = app.getBean(LedgerService.class);
      var restored = service.position(today).accounts().getFirst();
      assertEquals(8766,restored.bookedMinor());
      assertTrue(restored.reconciled());
      var batch = service.imports(account).getFirst();
      assertEquals(1,batch.backupCount());
      assertEquals(id,batch.receipt().id());
      String data = service.original(account,id,new ImportJournal.Action(batch.version(),"DOWNLOAD",original)).data();
      assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Base64.getDecoder().decode(data));
      service.original(account,id,new ImportJournal.Action(batch.version(),"DELETE",null));
    }
    try (var app = open("recovered")) {
      var service = app.getBean(LedgerService.class);
      assertFalse(service.imports(account).getFirst().retained());
      assertTrue(service.history(account).stream().anyMatch(a -> a.action.equals("ORIGINAL_DELETED")));
      assertTrue(service.history(account).stream().anyMatch(a -> a.action.equals("ORIGINAL_ACCESSED")));
      assertTrue(service.position(today).accounts().getFirst().reconciled());
      assertTrue(service.preview(account,input).seenBefore());
    }
  }
}
