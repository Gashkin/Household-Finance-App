package com.householdfinance.workspace;

import com.householdfinance.claims.ClaimService;
import com.householdfinance.splits.SplitRecovery;
import com.householdfinance.ledger.CategoryAllocations;
import com.householdfinance.ledger.ImportJournal;
import com.householdfinance.forecast.AlternativeCalculator;
import com.fasterxml.jackson.databind.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WorkspaceBackupService {
    // Fixed dependency order, controlled by code. Names in a backup never become SQL identifiers.
    static final List<String> V1_TABLES = List.of("ACCOUNTS", "CATEGORIES", "COMMITMENTS", "MONTHLY_COMMITMENTS", "TRANSACTIONS", "MIGRATION_ARTIFACTS", "CASH_POSITION_SNAPSHOTS", "CASH_POSITION_LINES");
    static final List<String> V2_TABLES = java.util.stream.Stream.concat(V1_TABLES.stream(), java.util.stream.Stream.of("LEDGER_ACCOUNTS","LEDGER_ENTRIES","LEDGER_AUDIT")).toList();
    static final List<String> V3_TABLES = java.util.stream.Stream.concat(V2_TABLES.stream(), java.util.stream.Stream.of("FORECAST_PLANS")).toList();
    static final List<String> TABLES = java.util.stream.Stream.concat(V3_TABLES.stream(), java.util.stream.Stream.of("DECISION_PLANS")).toList();
    static final List<String> ACCESS_TABLES = List.of("HOUSEHOLD_USERS","ACCESS_AUDIT");
    static final List<String> V5_TABLES = java.util.stream.Stream.concat(TABLES.stream(),ACCESS_TABLES.stream()).toList();
    static final List<String> V6_TABLES = java.util.stream.Stream.concat(V5_TABLES.stream(),java.util.stream.Stream.of("MEMBER_RECORDS")).toList();
    static final List<String> V7_TABLES = java.util.stream.Stream.concat(V6_TABLES.stream(),java.util.stream.Stream.of("LEDGER_REVIEW_RECORDS")).toList();
    static final List<String> CONTRACT_TABLES = List.of("HOUSEHOLD_CONTRACTS", "CONTRACT_REVIEW_ALERTS");
    static final List<String> V8_TABLES = java.util.stream.Stream.concat(V7_TABLES.stream(), CONTRACT_TABLES.stream()).toList();
    static final List<String> EMAIL_TABLES = List.of("REVIEW_EMAIL_PREFERENCES", "REVIEW_EMAIL_DELIVERIES");
    static final List<String> V10_TABLES = java.util.stream.Stream.concat(V8_TABLES.stream(), EMAIL_TABLES.stream()).toList();
    static final List<String> PAYROLL_TABLES = List.of("PAYROLL_SLIPS", "PAYROLL_BASELINES", "PAYROLL_LAYOUTS");
    static final List<String> V11_TABLES = java.util.stream.Stream.concat(V10_TABLES.stream(), PAYROLL_TABLES.stream()).toList();
    static final List<String> WEALTH_TABLES = List.of("WEALTH_HOLDINGS", "WEALTH_VALUATIONS");
    static final int CURRENT_FORMAT = 18;
    static final List<String> V13_TABLES = java.util.stream.Stream.concat(V11_TABLES.stream(), java.util.stream.Stream.of("FORECAST_ALTERNATIVES")).toList();
    static final List<String> V14_TABLES = java.util.stream.Stream.concat(V13_TABLES.stream(), WEALTH_TABLES.stream()).toList();
    static final List<String> V15_TABLES = java.util.stream.Stream.concat(V13_TABLES.stream(), java.util.stream.Stream.of("CLAIM_REVISIONS")).toList();
    static final List<String> V17_TABLES = java.util.stream.Stream.concat(V14_TABLES.stream(), java.util.stream.Stream.of("CLAIM_REVISIONS")).toList();
    static final List<String> ALL_TABLES = java.util.stream.Stream.concat(V17_TABLES.stream(), java.util.stream.Stream.of("SPLIT_REVISIONS")).toList();
    public record TableData(List<String> columns, List<List<String>> rows) {}
    public record Archive(int version, String createdAt, Map<String, TableData> tables) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    public WorkspaceBackupService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc; this.json = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
    @Transactional(readOnly=true, isolation=Isolation.SERIALIZABLE)
    public Map<String, Long> counts() {
        com.householdfinance.access.AccessContext.requireCustodian();
        Map<String, Long> result = new LinkedHashMap<>();
        for (String table : TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        result.put("MEMBER_RECORDS",jdbc.queryForObject("SELECT COUNT(*) FROM MEMBER_RECORDS",Long.class));
        result.put("LEDGER_REVIEW_RECORDS",jdbc.queryForObject("SELECT COUNT(*) FROM LEDGER_REVIEW_RECORDS",Long.class));
        for (String table : CONTRACT_TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        for (String table : PAYROLL_TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        result.put("CLAIM_REVISIONS", jdbc.queryForObject("SELECT COUNT(*) FROM CLAIM_REVISIONS", Long.class));
        for (String table : WEALTH_TABLES) result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        result.put("FORECAST_ALTERNATIVES", jdbc.queryForObject("SELECT COUNT(*) FROM FORECAST_ALTERNATIVES", Long.class));
        result.put("SPLIT_REVISIONS", jdbc.queryForObject("SELECT COUNT(*) FROM SPLIT_REVISIONS", Long.class));
        return result;
    }
    private List<String> columns(String table) {
        return jdbc.query("SELECT * FROM " + table + " WHERE 1=0", rs -> {
            List<String> names = new ArrayList<>(); var metadata = rs.getMetaData();
            for (int i=1; i<=metadata.getColumnCount(); i++) {
                String name = metadata.getColumnName(i);
                // Internal migration row IDs are not referenced; let H2 generate fresh IDs after recovery.
                if (!(table.equals("MIGRATION_ARTIFACTS") && name.equals("ID"))) names.add(name);
            }
            return names;
        });
    }
    private void checkSchema() {
        Set<String> actual = new HashSet<>(jdbc.queryForList("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_TYPE='BASE TABLE'", String.class));
        // Flyway owns its checksum/version ledger; recovery never imports schema history.
        actual.remove("flyway_schema_history");
        if (!actual.equals(new HashSet<>(ALL_TABLES))) throw new IllegalArgumentException("Database schema is not supported by this backup version");
    }
    // Hold admission through transaction completion, including direct domain-service callers.
    // HTTP mutations are additionally serialized by the existing WorkspaceFilter.
    private final ReentrantLock planWrites = new ReentrantLock(true);
    public void guardPlanMutation() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Plan admission requires a transaction");
        planWrites.lock();
        try {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { planWrites.unlock(); }
                });
        } catch (RuntimeException e) { planWrites.unlock(); throw e; }
    }
    // Recovery resets up to 30 identities and appends an access-audit event. Charge
    // this space once, allowing those rows to use the reserve during a restore.
    static final int RECOVERY_SPACE = 64 * 1024;
    private static class Budget {
        int used, recovery;
        boolean retained;

        void charge(int bytes) {
            used += bytes;
            if (used > BackupCrypto.MAX_BYTES - 1024)
                throw new IllegalArgumentException("Workspace exceeds local backup limit");
        }
    }

    private Archive snapshot() {
        checkSchema();
        Map<String, TableData> tables = new LinkedHashMap<>();
        Budget budget = new Budget();
        for (String table : ALL_TABLES) {
            List<String> cols = columns(table);
            List<List<String>> rows = jdbc.query("SELECT " + String.join(",", cols) + " FROM " + table, rs -> {
                List<List<String>> result = new ArrayList<>();
                while (rs.next()) {
                    if (result.size() >= 50_000) throw new IllegalArgumentException("Too many records for local backup");
                    int start = budget.used;
                    List<String> row = new ArrayList<>();
                    for (int i=1;i<=cols.size();i++) {
                        String value = rs.getString(i);
                        budget.charge(value == null ? 4 : value.length() * 6 + 4);
                        row.add(value);
                    }
                    if (table.equals("LEDGER_REVIEW_RECORDS") && "IMPORT_BATCH".equals(row.get(cols.indexOf("KIND")))) {
                        int reserve = ImportJournal.reserveCharacters(
                            row.get(cols.indexOf("PAYLOAD")), row.get(cols.indexOf("REVISION")), json);
                        budget.retained |= reserve > 0;
                        budget.charge(6 * reserve);
                    } else if (table.equals("HOUSEHOLD_USERS") || (table.equals("ACCESS_AUDIT")
                            && "RESTORE_ACCESS".equals(row.get(cols.indexOf("ACTION"))))) {
                        budget.recovery += budget.used - start;
                    }
                    result.add(row);
                }
                return result;
            });
            tables.put(table, new TableData(cols, rows));
        }
        if (budget.retained) budget.charge(Math.max(0, RECOVERY_SPACE - budget.recovery));
        return new Archive(CURRENT_FORMAT, Instant.now().toString(), tables);
    }
    private byte[] encodeSnapshot() {
        byte[] plain;
        try { plain = json.writeValueAsBytes(snapshot()); }
        catch (java.io.IOException e) { throw new IllegalStateException("Cannot encode backup", e); }
        if (plain.length > BackupCrypto.MAX_BYTES - 64) {
            Arrays.fill(plain, (byte)0);
            throw new IllegalArgumentException("Workspace exceeds the 10 MiB backup limit");
        }
        return plain;
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public void assertPlanMutationRecoverable() {
        // Same manifest, row bounds, conservative accounting and encoded-size limit as export.
        // Caller has flushed its pending mutation; a rejection rolls back that whole transaction.
        byte[] plain = encodeSnapshot();
        Arrays.fill(plain, (byte)0);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public void assertMutationRecoverable() {
        // Flush *all* pending JPA writes into this same transaction before the
        // authoritative snapshot. A rejection rolls back every affected table.
        entityManager.flush();
        byte[] plain=encodeSnapshot();
        Arrays.fill(plain,(byte)0);
    }
    @org.springframework.beans.factory.annotation.Autowired private ImportJournal imports;

    @Transactional(isolation=Isolation.SERIALIZABLE)
    public byte[] exportBackup(String password) {
        com.householdfinance.access.AccessContext.requireCustodian();
        BackupCrypto.validatePassword(password);
        imports.preparingBackup();
        entityManager.flush();
        byte[] plain = encodeSnapshot();
        try { return BackupCrypto.encrypt(plain,password); }
        finally { Arrays.fill(plain,(byte)0); }
    }
    /** Keep retained-source backup receipts transactional until the encrypted file is published.
     * A failed publication rolls back the receipt. An interrupted commit may leave an unregistered
     * encrypted file, which retention deliberately never removes. */
    @Transactional(isolation=Isolation.SERIALIZABLE)
    public void exportScheduled(String password, java.util.function.Consumer<byte[]> publish) {
        publish.accept(exportBackup(password));
    }
    private List<String> archiveTables(int version) {
        return switch (version) {
            case 1 -> V1_TABLES;
            case 2 -> V2_TABLES;
            case 3 -> V3_TABLES;
            case 4 -> TABLES;
            case 5 -> V5_TABLES;
            case 6 -> V6_TABLES;
            case 7 -> V7_TABLES;
            case 8 -> V8_TABLES;
            case 9, 10 -> V10_TABLES;
            case 11 -> V11_TABLES;
            case 13 -> V13_TABLES;
            case 14 -> V14_TABLES;
            case 15 -> V15_TABLES;
            case 17 -> V17_TABLES;
            case CURRENT_FORMAT -> ALL_TABLES;
            default -> throw new IllegalArgumentException("Incomplete or unsupported backup");
        };
    }
    private List<String> expectedColumns(int version,String table) {
        var expected=columns(table);
        if(version<10 && table.equals("LEDGER_ENTRIES"))
            expected=expected.stream().filter(c -> !Set.of("ALLOCATIONS","ALLOCATION_REVISION").contains(c)).toList();
        if(version<7 && table.equals("LEDGER_ENTRIES"))
            expected=expected.stream().filter(c -> !Set.of("CATEGORY_ID","REVIEW_STATE","LINKED_ENTRY_ID","LINK_TYPE").contains(c)).toList();
        if(version<5)expected=expected.stream().filter(c -> !Set.of("OWNER_ID","SHARED","ACTOR_ID","SCOPE_REFS").contains(c)).toList();
        return expected;
    }
    /** Authenticate and check a supported archive manifest without changing the workspace. */
    @Transactional(readOnly=true)
    public Map<String, Long> verifyCurrent(byte[] envelope, String password) {
        com.householdfinance.access.AccessContext.requireCustodian();
        checkSchema();
        byte[] plain=BackupCrypto.decrypt(envelope,password);
        try {
            Archive archive=json.readValue(plain,Archive.class);
            if(archive==null || archive.createdAt()==null || archive.tables()==null)
                throw new IllegalArgumentException("Unsupported backup manifest");
            List<String> tables=archiveTables(archive.version());
            if(!archive.tables().keySet().equals(new HashSet<>(tables)))
                throw new IllegalArgumentException("Unsupported backup manifest");
            Instant.parse(archive.createdAt());
            Map<String,Long> counts=new LinkedHashMap<>();
            for(String table:tables) {
                TableData data=archive.tables().get(table);
                List<String> expected=expectedColumns(archive.version(),table);
                if(data==null || data.columns()==null || data.columns().size()!=expected.size()
                        || !new HashSet<>(data.columns()).equals(new HashSet<>(expected))
                        || data.rows()==null || data.rows().size()>50_000
                        || data.rows().stream().anyMatch(r->r==null || r.size()!=expected.size()))
                    throw new IllegalArgumentException("Backup schema mismatch");
                counts.put(table,(long)data.rows().size());
            }
            return counts;
        } catch (java.io.IOException | java.time.DateTimeException e) {
            throw new IllegalArgumentException("Invalid backup manifest");
        } finally { Arrays.fill(plain,(byte)0); }
    }

    @Transactional(isolation=Isolation.SERIALIZABLE, rollbackFor=Exception.class)
    public Map<String, Long> restore(byte[] envelope, String password, String confirmation) {
        com.householdfinance.access.AccessContext.requireCustodian();
        guardPlanMutation();
        if (!"RESTORE INTO EMPTY WORKSPACE".equals(confirmation)) throw new IllegalArgumentException("Explicit restore confirmation is required");
        checkSchema();
        if (counts().values().stream().anyMatch(n -> n != 0)) throw new IllegalArgumentException("Restore requires an empty workspace; existing records were kept");
        byte[] plain = BackupCrypto.decrypt(envelope,password);
        Archive archive;
        try { archive = json.readValue(plain,Archive.class); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid backup contents"); }
        finally { Arrays.fill(plain,(byte)0); }
        if (archive == null || archive.createdAt() == null || archive.tables() == null)
            throw new IllegalArgumentException("Incomplete or unsupported backup");
        List<String> restoreTables = archiveTables(archive.version());
        if (!archive.tables().keySet().equals(new HashSet<>(restoreTables))) throw new IllegalArgumentException("Incomplete or unsupported backup");
        var currentOwner=jdbc.queryForList("SELECT CREDENTIAL FROM HOUSEHOLD_USERS WHERE ID='owner'");
        try { Instant.parse(archive.createdAt()); } catch (Exception e) { throw new IllegalArgumentException("Invalid backup timestamp"); }
        // Validate the entire manifest before the first insert. A later constraint error rolls back all tables.
        for (String table : restoreTables) {
            TableData data = archive.tables().get(table);
            var expected=expectedColumns(archive.version(),table);
            if (data==null || data.columns()==null || data.columns().size()!=expected.size()
                || !new HashSet<>(expected).equals(new HashSet<>(data.columns()))
                || data.rows()==null || data.rows().size()>50_000) throw new IllegalArgumentException("Backup schema mismatch");
            for (var row : data.rows()) {
                if (row==null || row.size()!=data.columns().size()) throw new IllegalArgumentException("Incomplete backup row");
                if (table.equals("LEDGER_REVIEW_RECORDS") && "BILL_ESTIMATES".equals(row.get(data.columns().indexOf("KIND"))))
                    com.householdfinance.ledger.VariableBillEstimates.validateRecovery(row.get(data.columns().indexOf("PAYLOAD")), json);
                String amountColumn=switch(table) {
                    case "ACCOUNTS" -> "BALANCE";
                    case "COMMITMENTS", "MONTHLY_COMMITMENTS", "TRANSACTIONS" -> "AMOUNT";
                    default -> null;
                };
                if (amountColumn!=null) {
                    String value=row.get(data.columns().indexOf(amountColumn));
                    if (value==null) throw new IllegalArgumentException("Missing legacy amount in backup");
                    com.householdfinance.service.LegacyMoney.require(new java.math.BigDecimal(value),
                        table.equals("ACCOUNTS") || table.equals("TRANSACTIONS"));
                }
                if (table.equals("CATEGORIES"))
                    com.householdfinance.service.LegacyMoney.parse(row.get(data.columns().indexOf("BUDGET")),false);
                if (archive.version()>=10 && table.equals("LEDGER_ENTRIES")) {
                    java.util.function.Function<String,String> field = name -> row.get(data.columns().indexOf(name));
                    CategoryAllocations.validateBackup(
                        field.apply("ALLOCATIONS"), field.apply("ALLOCATION_REVISION"), field.apply("AMOUNT_MINOR"),
                        field.apply("REVIEW_STATE"), field.apply("STATUS"), field.apply("KIND"), field.apply("LINK_TYPE"));
                }
                if (table.equals("HOUSEHOLD_CONTRACTS"))
                    com.householdfinance.contracts.SubscriptionAnalysis.validateRecovery(row.get(data.columns().indexOf("PAYLOAD")), json);
            }
        }
        if(archive.version()>=5){
            if(jdbc.queryForObject("SELECT COUNT(*) FROM HOUSEHOLD_USERS WHERE ID<>'owner'",Long.class)>0)throw new IllegalArgumentException("Recovery needs a fresh installation without other users");
            var identities=archive.tables().get("HOUSEHOLD_USERS");int id=identities.columns().indexOf("ID"),state=identities.columns().indexOf("STATE"),roles=identities.columns().indexOf("ROLES");
            validateIdentities(archive, identities);
            if(archive.tables().containsKey("WEALTH_HOLDINGS") && identities.rows().isEmpty() && !archive.tables().get("WEALTH_HOLDINGS").rows().isEmpty())
                throw new IllegalArgumentException("Holding recovery requires its archived owner");
            if(!identities.rows().isEmpty()&&(identities.rows().stream().noneMatch(r -> "owner".equals(r.get(id)) && "ACTIVE".equals(r.get(state)))||identities.rows().stream().noneMatch(r -> "ACTIVE".equals(r.get(state)) && Arrays.asList(Objects.toString(r.get(roles),"").split(",")).contains("ADMIN"))))throw new IllegalArgumentException("Recovery must preserve the active recovery custodian and an administrator");
            if(identities.rows().isEmpty()){
                for(String table:List.of("LEDGER_ACCOUNTS","CASH_POSITION_SNAPSHOTS","DECISION_PLANS")){
                    var data=archive.tables().get(table);int owner=data.columns().indexOf("OWNER_ID");
                    if(data.rows().stream().anyMatch(r -> r.get(owner)!=null&&!r.get(owner).equals("owner")))throw new IllegalArgumentException("Backup has records without an owning identity");
                }
            }else {jdbc.update("DELETE FROM ACCESS_AUDIT");jdbc.update("DELETE FROM HOUSEHOLD_USERS");}
        }
        // A financially empty installation may already have email settings. Full recovery
        // replaces those atomically; a rejected import rolls these deletes back too.
        jdbc.update("DELETE FROM REVIEW_EMAIL_DELIVERIES");
        jdbc.update("DELETE FROM REVIEW_EMAIL_PREFERENCES");
        for (String table : restoreTables) {
            TableData data = archive.tables().get(table);
            // Column identities are validated against the fixed schema above.
            // Preserve archive order: ORM upgrades can reorder physical columns.
            List<String> cols = data.columns();
            String sql = "INSERT INTO " + table + " (" + String.join(",",cols) + ") VALUES (" + String.join(",",Collections.nCopies(cols.size(),"?")) + ")";
            for (List<String> row : data.rows()) jdbc.update(sql, statement -> {
                for (int i=0; i<row.size(); i++) statement.setString(i+1,row.get(i));
            });
        }
        imports.validateRestored();
        if (archive.tables().containsKey("WEALTH_HOLDINGS")) com.householdfinance.ledger.NetWorthService.validateRestored(jdbc);
        if(archive.version()>=10) validateAllocationLinks();
        if (archive.version() >= 11) {
            com.householdfinance.payroll.PayrollService.validateRestored(jdbc);
            com.householdfinance.payroll.PayrollExtraction.validateRestored(jdbc);
        }
        if (archive.tables().containsKey("CLAIM_REVISIONS")) ClaimService.validateRecovered(jdbc, json);
        if (archive.tables().containsKey("SPLIT_REVISIONS")) SplitRecovery.validate(jdbc, json);
        // Old archives have no identity fields: only the original owner inherits them.
        if(archive.version()<5){
            for(String table:List.of("LEDGER_ACCOUNTS","CASH_POSITION_SNAPSHOTS","DECISION_PLANS"))jdbc.update("UPDATE "+table+" SET OWNER_ID='owner' WHERE OWNER_ID IS NULL");
            jdbc.update("UPDATE LEDGER_AUDIT SET ACTOR_ID='owner' WHERE ACTOR_ID IS NULL");
        }
        if(archive.version()>=5&&!archive.tables().get("HOUSEHOLD_USERS").rows().isEmpty()){
            // An old archive must not silently reactivate former users, invitations or recovery codes.
            jdbc.update("UPDATE HOUSEHOLD_USERS SET STATE='DISABLED',INVITATION_HASH=NULL,INVITATION_EXPIRY=NULL,RECOVERY_HASH=NULL,REVISION=REVISION+1 WHERE ID<>'owner'");
            jdbc.update("UPDATE HOUSEHOLD_USERS SET STATE='ACTIVE',ROLES='ADMIN,EDITOR,READER',RECOVERY_HASH=NULL,INVITATION_HASH=NULL,INVITATION_EXPIRY=NULL,REVISION=REVISION+1 WHERE ID='owner'");
            if(!currentOwner.isEmpty())jdbc.update("UPDATE HOUSEHOLD_USERS SET CREDENTIAL=? WHERE ID='owner'",currentOwner.get(0).get("CREDENTIAL"));
            jdbc.update("INSERT INTO ACCESS_AUDIT(ID,ACTOR_ID,TARGET_ID,ACTION,OUTCOME,RECORDED_AT) VALUES(?,'owner','owner','RESTORE_ACCESS','REVIEW_USERS',?)",UUID.randomUUID().toString(),java.sql.Timestamp.from(Instant.now()));
        }
        // Restoring a backup never authorizes fresh external mail or replays pending sends.
        com.householdfinance.ledger.MoneyRiskInbox.validateRestored(jdbc, json);
        jdbc.update("DELETE FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL'");
        jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET ENABLED=FALSE,VERIFIED=FALSE,ADDRESS='',CODE_HASH=NULL,CHALLENGE=NULL,CODE_EXPIRES=NULL");
        jdbc.update("UPDATE REVIEW_EMAIL_DELIVERIES SET STATE='SUPPRESSED' WHERE STATE IN ('READY','RETRY')");
        return counts();
    }

    private void validateAllocationLinks() {
        var allocations = jdbc.query("""
            SELECT e.ID, a.ID, COALESCE(a.OWNER_ID, 'owner'), e.LINKED_ENTRY_ID, e.LINK_TYPE, e.ACTIVITY_DATE, e.ALLOCATIONS
            FROM LEDGER_ENTRIES e LEFT JOIN LEDGER_ACCOUNTS a ON e.ACCOUNT_ID = a.ID
            WHERE e.ALLOCATIONS IS NOT NULL OR (e.STATUS = 'BOOKED'
                AND e.LINK_TYPE IN ('REFUND', 'REVERSAL')
                AND EXISTS (SELECT 1 FROM LEDGER_ENTRIES source
                    WHERE source.ID = e.LINKED_ENTRY_ID AND source.ALLOCATIONS IS NOT NULL))
            """, (rs, row) -> new CategoryAllocations.Recovered(rs.getString(1),rs.getString(2),
                rs.getString(3),rs.getString(4),rs.getString(5),rs.getObject(6,java.time.LocalDate.class),rs.getString(7)));
        if (allocations.isEmpty()) return;
        Map<String,String> categoryOwners = jdbc.query(
            "SELECT ID, OWNER_ID FROM LEDGER_REVIEW_RECORDS WHERE KIND = 'CATEGORY'", rs -> {
                var owners = new HashMap<String,String>();
                while(rs.next()) owners.put(rs.getString(1),rs.getString(2));
                return owners;
            });
        CategoryAllocations.validateRecovered(allocations,categoryOwners);
    }

    private void validateAlternatives(TableData data, Set<String> owners) {
        // Treat recovered assumptions exactly like a saved draft. A target may have disappeared
        // since export; reopening checks live permissions and references before projection.
        for (var row : data.rows()) {
            java.util.function.Function<String, String> field = key -> row.get(data.columns().indexOf(key));
            try {
                String name = field.apply("NAME");
                String id = field.apply("ID");
                if (!owners.contains(field.apply("OWNER_ID")) || !UUID.fromString(id).toString().equals(id)
                        || Long.parseLong(field.apply("REVISION")) < 1 || name == null || name.isBlank()
                        || !name.equals(name.strip()) || name.length() > 80 || !field.apply("FINGERPRINT").matches("[a-f0-9]{64}"))
                    throw new IllegalArgumentException();
                var assumptions = json.readerForListOf(AlternativeCalculator.Assumption.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .<List<AlternativeCalculator.Assumption>>readValue(field.apply("PAYLOAD"));
                AlternativeCalculator.validate(field.apply("BASIS"), assumptions);
            } catch (Exception e) {
                throw new IllegalArgumentException("Invalid saved cash-flow alternative in backup");
            }
        }
    }

    private void validateIdentities(Archive archive, TableData identities) {
        Set<String> ids=new HashSet<>(), names=new HashSet<>();
        var cols=identities.columns();
        for(var row:identities.rows()) {
            String id=row.get(cols.indexOf("ID")), name=row.get(cols.indexOf("USERNAME"));
            String state=row.get(cols.indexOf("STATE")), roles=row.get(cols.indexOf("ROLES"));
            String credential=row.get(cols.indexOf("CREDENTIAL"));
            if(id==null || !(id.equals("owner") || id.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) || !ids.add(id)
                    || name==null || !name.matches("[a-z][a-z0-9_.-]{2,39}") || !names.add(name)
                    || !Set.of("ACTIVE","DISABLED","INVITED").contains(Objects.toString(state,""))
                    || roles==null || !Arrays.stream(roles.isEmpty()?new String[0]:roles.split(",",-1)).allMatch(com.householdfinance.access.AccessService.ROLES::contains)
                    || ("ACTIVE".equals(state) && credential==null)
                    || (credential!=null && !credential.matches("[A-Za-z0-9+/]{22}==:[A-Za-z0-9+/]{43}=")))
                throw new IllegalArgumentException("Invalid recovery identity");
            try { if(Long.parseLong(row.get(cols.indexOf("REVISION")))<0)throw new NumberFormatException(); }
            catch(RuntimeException e){throw new IllegalArgumentException("Invalid recovery identity revision");}
            if(id.equals("owner") && !name.equals("owner"))throw new IllegalArgumentException("Invalid recovery custodian");
        }
        if (archive.version() >= 13)
            validateAlternatives(archive.tables().get("FORECAST_ALTERNATIVES"), ids);
        if(ids.isEmpty())ids.add("owner"); // Older direct-service archives contained no login catalogue.
        if(archive.version()>=6){
            var members=archive.tables().get("MEMBER_RECORDS");
            int owner=members.columns().indexOf("OWNER_ID"),kind=members.columns().indexOf("KIND"),version=members.columns().indexOf("VERSION");
            for(var row:members.rows()){
                if(!ids.contains(row.get(owner))||!Set.of("BOARD","PURCHASE","PREFERENCES","EVENT").contains(Objects.toString(row.get(kind),"")))throw new IllegalArgumentException("Invalid member record ownership or kind");
                try{if(Long.parseLong(row.get(version))<0)throw new NumberFormatException();}catch(RuntimeException e){throw new IllegalArgumentException("Invalid member record revision");}
            }
        }
        if(archive.version()>=8){
            var contracts=archive.tables().get("HOUSEHOLD_CONTRACTS");
            int owner=contracts.columns().indexOf("OWNER_ID");
            if(contracts.rows().stream().anyMatch(row -> !ids.contains(row.get(owner))))
                throw new IllegalArgumentException("Backup has contracts without an owning identity");
            var accountData=archive.tables().get("LEDGER_ACCOUNTS");
            var entryData=archive.tables().get("LEDGER_ENTRIES");
            Map<String,String> accountOwners=new HashMap<>(), entryAccounts=new HashMap<>();
            for(var row:accountData.rows())accountOwners.put(row.get(accountData.columns().indexOf("ID")),row.get(accountData.columns().indexOf("OWNER_ID")));
            for(var row:entryData.rows())entryAccounts.put(row.get(entryData.columns().indexOf("ID")),row.get(entryData.columns().indexOf("ACCOUNT_ID")));
            for(var row:contracts.rows())for(var reference:com.householdfinance.contracts.SubscriptionAnalysis.recoveryReferences(row.get(contracts.columns().indexOf("PAYLOAD")),json)) {
                // Missing/deleted evidence is retained as an unavailable reference, never as a cached total.
                if(entryAccounts.containsKey(reference) && !Objects.equals(row.get(owner),Objects.toString(accountOwners.get(entryAccounts.get(reference)),"owner")))
                    throw new IllegalArgumentException("Backup analysis references activity owned by another identity");
            }
            var alerts=archive.tables().get("CONTRACT_REVIEW_ALERTS");
            int recipient=alerts.columns().indexOf("RECIPIENT_ID");
            if(alerts.rows().stream().anyMatch(row -> !ids.contains(row.get(recipient))))
                throw new IllegalArgumentException("Backup has alerts without a recipient identity");
        }
        for(String table:List.of("LEDGER_ACCOUNTS","CASH_POSITION_SNAPSHOTS","DECISION_PLANS")) {
            var data=archive.tables().get(table); int owner=data.columns().indexOf("OWNER_ID");
            for(var row:data.rows())if(!ids.contains(Objects.toString(row.get(owner),"owner")))
                throw new IllegalArgumentException("Backup has records without an owning identity");
        }
    }
}
