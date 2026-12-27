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
      var backups=app.getBean(WorkspaceBackupService.class);
      long prior=service.imports(account).getFirst().backupCount();
      assertThrows(IllegalStateException.class,()->backups.exportScheduled(password,bytes->{
        throw new IllegalStateException("Synthetic publication failure");
      }));
      assertEquals(prior,service.imports(account).getFirst().backupCount());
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
  /** Read the same conservative envelope units as admission. All mutations go through the application. */
  private long capacity(ConfigurableApplicationContext app) {
    var jdbc = app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
    var mapper = app.getBean(ObjectMapper.class);
    // These measurements precede recovery. The sole identity fits within the shared reserve.
    long[] left = {BackupCrypto.MAX_BYTES - 1024 - WorkspaceBackupService.RECOVERY_SPACE};
    for (String table : WorkspaceBackupService.ALL_TABLES) {
      if (table.equals("HOUSEHOLD_USERS")) continue;
      jdbc.query("SELECT * FROM " + table, rs -> {
        for (int i=1;i<=rs.getMetaData().getColumnCount();i++) {
          String value = rs.getString(i);
          left[0] -= value == null ? 4 : 4 + 6L * value.length();
        }
        if (table.equals("LEDGER_REVIEW_RECORDS") && rs.getString("KIND").equals("IMPORT_BATCH"))
          left[0] -= 6L * ImportJournal.reserveCharacters(rs.getString("PAYLOAD"),rs.getString("REVISION"),mapper);
      });
    }
    return left[0];
  }

  private void retain(LedgerService service, String id, int number, int padding) {
    String text = "reference,date,description,amount\nitem-" + number + ",2026-01-01,Test,-1\n"
        + "ignored,invalid," + "€".repeat(padding) + ",1\n";
    var p = service.preview(id,new PreviewInput(text,"Synthetic file"));
    service.approve(id,p.id(),new Approval(p.revision(),List.of(p.proposals().getFirst().row()),
        true,List.of(),"synthetic capacity source",false));
  }

  @Test void retainedImportsReserveRoomThroughCounterGrowthAndRejectExcessAtomically() {
    String id, password = "synthetic capacity backup";
    byte[] archive = null;
    try (var app = open("capacity")) {
      var service = app.getBean(LedgerService.class);
      var backups = app.getBean(WorkspaceBackupService.class);
      id = service.create(new AccountInput("Capacity","CASH",LocalDate.of(2026,1,1),"100","Opening")).id();
      for (int i=1;i<=3;i++) retain(service,id,i,98500);
      long before = capacity(app);
      retain(service,id,4,98500);
      long remaining = capacity(app);
      // Three UTF-8 bytes per padding character become four base64 characters.
      long fixed = before - remaining - 98500L * 24;
      retain(service,id,5,Math.toIntExact((remaining-fixed-350)/24));
      assertTrue(capacity(app) >= 0 && capacity(app) < 800);
      var counts = backups.counts();
      var position = service.position(LocalDate.of(2026,1,1));
      assertThrows(IllegalArgumentException.class, () -> retain(service,id,6,1000));
      assertEquals(counts,backups.counts());
      assertEquals(position,service.position(LocalDate.of(2026,1,1)));
      assertEquals(5,service.imports(id).size());
      long admitted = capacity(app);
      for (int n=0;n<10;n++) {
        archive = backups.exportBackup(password);
        assertEquals(admitted,capacity(app));
      }
    }
    try (var app = open("capacity-restored")) {
      app.getBean(WorkspaceBackupService.class).restore(archive,password,"RESTORE INTO EMPTY WORKSPACE");
      var service = app.getBean(LedgerService.class);
      assertEquals(5,service.activity(id).size());
      assertEquals(5,service.imports(id).size());
      assertTrue(service.imports(id).stream().allMatch(v -> v.retained() && v.backupCount()==10));
      assertNotNull(app.getBean(WorkspaceBackupService.class).exportBackup(password));
    }
  }

}
