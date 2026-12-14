package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.*;
import com.householdfinance.ledger.*;
import com.householdfinance.ledger.MoneyRiskInbox.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(OwnerFixture.class)
class MoneyRiskRecoveryTest {
  @TempDir Path directory;
  private static final String PASSWORD = "synthetic-risk-backup-passphrase";
  private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";

  private ConfigurableApplicationContext start(String name) {
    var app = new SpringApplicationBuilder(HouseholdFinanceApplication.class)
        .web(WebApplicationType.NONE).run(
            "--spring.datasource.url=jdbc:h2:file:" + directory.resolve(name) + ";DB_CLOSE_ON_EXIT=FALSE",
            "--workspace.password=synthetic-risk-workspace-password",
            "--spring.main.banner-mode=off", "--logging.level.root=ERROR");
    app.getBean(AccessService.class).ensureOwner();
    return app;
  }

  @Test void realRecalculationPreservesQuietDecisionsAndClosedHistoryThroughEncryptedRestore() {
    byte[] archive;
    View saved;
    var day = LocalDate.now(ZoneId.of("Europe/Dublin"));
    try (var app = start("source")) {
      var inbox = app.getBean(MoneyRiskInbox.class);
      var ledger = app.getBean(LedgerService.class);
      var account = ledger.create(new LedgerService.AccountInput(
          "Synthetic personal account", "CASH", day, "-20.00", "Synthetic balance"));
      var view = inbox.configure(new Settings(0L, 7, "10.25"));
      var id = view.items().stream().filter(i -> i.risk().kind().equals("CASH")).findFirst().orElseThrow().id();
      var quiet = inbox.decide(new Decision(view.revision(), id, "SNOOZE", day.plusDays(3)));
      assertEquals(quiet, inbox.current());
      ledger.correctOpening(account.id(), new LedgerService.OpeningCorrection(
          account.revision(), day, "30.00", "Synthetic correction"));
      var resolved = inbox.current();
      assertTrue(resolved.history().stream().anyMatch(e -> e.id().equals(id) && e.event().equals("RESOLVED")));
      assertTrue(resolved.items().stream().noneMatch(i -> i.id().equals(id)));
      var evidence = resolved.items().stream().filter(i -> i.risk().kind().equals("EVIDENCE")).findFirst().orElseThrow();
      saved = inbox.decide(new Decision(resolved.revision(), evidence.id(), "ACKNOWLEDGE", null));
      assertEquals(3000, ledger.position(day).cashMinor());
      assertEquals(2, app.getBean(LedgerAuditRepository.class).count());
      // Model a persisted reservation at backup time. Restore must never revive this opt-in.
      var sql = app.getBean(JdbcTemplate.class);
      sql.update("""
          INSERT INTO LEDGER_REVIEW_RECORDS(ID,OWNER_ID,KIND,REVISION,PAYLOAD)
          VALUES (?,'owner','RISK_EMAIL',1,?)
          """, UUID.randomUUID().toString(), """
          {"destinationHash":"synthetic","seen":["id"],"pending":[{"key":"reserved","ids":["id"],
          "attempts":1,"first":"2026-01-02T10:00:00Z","next":"2026-01-02T10:01:00Z"}],"failed":false}
          """);
      archive = app.getBean(WorkspaceBackupService.class).exportBackup(PASSWORD);
    }
    try (var app = start("source")) {
      assertEquals(saved, app.getBean(MoneyRiskInbox.class).current());
    }
    try (var app = start("restored")) {
      var backup = app.getBean(WorkspaceBackupService.class);
      var tampered = archive.clone();
      tampered[tampered.length - 1] ^= 1;
      assertThrows(IllegalArgumentException.class, () -> backup.restore(tampered, PASSWORD, CONFIRM));
      assertTrue(backup.counts().values().stream().allMatch(n -> n == 0));
      backup.restore(archive, PASSWORD, CONFIRM);
      assertEquals(saved, app.getBean(MoneyRiskInbox.class).current());
      assertEquals(2, app.getBean(LedgerAuditRepository.class).count());
      assertEquals(3000, app.getBean(LedgerService.class).position(day).cashMinor());
      assertEquals(0, app.getBean(JdbcTemplate.class).queryForObject(
          "SELECT COUNT(*) FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL'", Integer.class));
    }
  }
}
