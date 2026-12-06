package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.forecast.AlternativeCalculator.Assumption;
import com.householdfinance.forecast.AlternativeEntity;
import com.householdfinance.forecast.AlternativeService;
import com.householdfinance.ledger.LedgerService;
import java.time.LocalDate;
import java.time.ZoneId;
import com.householdfinance.forecast.AlternativeRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
    "workspace.password=synthetic-alternative-owner-password",
    "spring.datasource.url=jdbc:h2:mem:alternative-recovery;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class AlternativeRecoveryTest {
    private static final String PASSWORD = "synthetic-alternative-archive-password";
    private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";
    @Autowired WorkspaceBackupService backup;
    @Autowired AlternativeRepository repository;
    @Autowired AccessService access;
    @Autowired ObjectMapper json;
    @Autowired AlternativeService alternatives;
    @Autowired LedgerService ledger;
    @Autowired JdbcTemplate jdbc;

    @AfterEach void emptySyntheticWorkspace() {
        repository.deleteAll();
        jdbc.update("DELETE FROM LEDGER_AUDIT");
        jdbc.update("DELETE FROM LEDGER_ENTRIES");
        jdbc.update("DELETE FROM LEDGER_ACCOUNTS");
    }

    @Test void restoredRelativeAssumptionTracksTheLiveAccountWithoutWritingActuals() {
        access.ensureOwner();
        var today = LocalDate.now(ZoneId.of("Europe/Dublin"));
        var account = ledger.create(new LedgerService.AccountInput(
            "Synthetic current account", "CASH", today, "100.00", "Synthetic statement"));
        var posted = ledger.manual(account.id(), new LedgerService.Manual(account.revision(),
            new LedgerService.Row("test-expense", today, "Synthetic expense", "-15.00", "BOOKED", "ACTIVITY"),
            "Synthetic receipt", true));
        var entryId = ledger.activity(account.id()).getFirst().id;
        var id = UUID.randomUUID().toString();
        var uplift = new Assumption("RELATIVE", account.id(), 1000L, null, null, null);
        var saved = alternatives.save(new AlternativeService.Input(id, 0L, "Synthetic uplift", "OUTLOOK", List.of(uplift)));
        assertEquals(8500, saved.comparison().baseline().closingMinor());
        assertEquals(9500, saved.comparison().scenario().closingMinor());
        byte[] encrypted = backup.exportBackup(PASSWORD);

        emptySyntheticWorkspace();
        backup.restore(encrypted, PASSWORD, CONFIRM);
        var reopened = alternatives.open(id);
        assertEquals(saved.assumptions(), reopened.assumptions());
        assertEquals(saved.comparison(), reopened.comparison());
        assertEquals(posted, ledger.position(today).accounts().getFirst());
        assertEquals(entryId, ledger.activity(account.id()).getFirst().id);
        assertEquals(1, ledger.activity(account.id()).size());

        var deposit = ledger.manual(account.id(), new LedgerService.Manual(posted.revision(),
            new LedgerService.Row("test-deposit", today, "Synthetic deposit", "20.00", "BOOKED", "ACTIVITY"),
            "Synthetic receipt", true));
        var recalculated = alternatives.open(id);
        assertEquals(10500, recalculated.comparison().baseline().closingMinor());
        assertEquals(11500, recalculated.comparison().scenario().closingMinor());
        assertTrue(recalculated.warnings().stream().anyMatch(w -> w.contains("changed since")));
        assertEquals(deposit, ledger.position(today).accounts().getFirst());
        assertEquals(2, ledger.activity(account.id()).size());
    }

    @Test void encryptedRecoveryPreservesAssumptionsAndRejectsBrokenArchivesAtomically() throws Exception {
        access.ensureOwner();
        var scenario = new AlternativeEntity();
        scenario.id = UUID.randomUUID().toString();
        scenario.ownerId = "owner";
        scenario.name = "Synthetic bill deferral";
        scenario.basis = "FORECAST";
        scenario.revision = 2;
        scenario.payload = """
            [{"action":"CANCEL","target":"synthetic-future-event"}]
            """.strip();
        scenario.fingerprint = "a".repeat(64);
        repository.saveAndFlush(scenario);
        byte[] encrypted = backup.exportBackup(PASSWORD);
        var archive = json.readValue(BackupCrypto.decrypt(encrypted, PASSWORD), WorkspaceBackupService.Archive.class);
        assertEquals(17, archive.version());
        assertThrows(IllegalArgumentException.class, () -> backup.restore(encrypted, PASSWORD, CONFIRM));
        repository.deleteAll();

        var data = archive.tables().get("FORECAST_ALTERNATIVES");
        for (String column : List.of("OWNER_ID", "PAYLOAD", "FINGERPRINT")) {
            var broken = new ArrayList<>(data.rows().get(0));
            broken.set(data.columns().indexOf(column), "broken");
            var tables = new HashMap<>(archive.tables());
            tables.put("FORECAST_ALTERNATIVES", new WorkspaceBackupService.TableData(data.columns(), List.of(broken)));
            byte[] invalid = BackupCrypto.encrypt(json.writeValueAsBytes(new WorkspaceBackupService.Archive(
                archive.version(), archive.createdAt(), tables)), PASSWORD);
            assertThrows(IllegalArgumentException.class, () -> backup.restore(invalid, PASSWORD, CONFIRM));
            assertEquals(0, repository.count());
        }

        backup.restore(encrypted, PASSWORD, CONFIRM);
        var restored = repository.findAllByOwnerIdOrderByNameAsc("owner").getFirst();
        assertEquals(scenario.id, restored.id);
        assertEquals(scenario.name, restored.name);
        assertEquals(2, restored.revision);
        assertEquals(scenario.payload, restored.payload);
        assertEquals(scenario.fingerprint, restored.fingerprint);

        repository.deleteAll();
        for (int version : List.of(11, 13)) {
            var old = new WorkspaceBackupService.Archive(version, archive.createdAt(), LegacyArchiveFixture.tables(archive, version));
            backup.restore(BackupCrypto.encrypt(json.writeValueAsBytes(old), PASSWORD), PASSWORD, CONFIRM);
            assertEquals(version == 13 ? 1 : 0, repository.count());
            repository.deleteAll();
        }
    }
}
