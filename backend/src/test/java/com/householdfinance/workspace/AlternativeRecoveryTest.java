package com.householdfinance.workspace;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.forecast.AlternativeEntity;
import com.householdfinance.forecast.AlternativeRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
        assertEquals(13, archive.version());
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
        var old = new WorkspaceBackupService.Archive(11, archive.createdAt(), LegacyArchiveFixture.tables(archive, 11));
        backup.restore(BackupCrypto.encrypt(json.writeValueAsBytes(old), PASSWORD), PASSWORD, CONFIRM);
        assertEquals(0, repository.count());
    }
}
