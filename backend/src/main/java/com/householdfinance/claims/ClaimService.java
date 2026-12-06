package com.householdfinance.claims;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.plans.DecisionPlanService;
import com.householdfinance.workspace.WorkspaceBackupService;
import com.householdfinance.splits.SplitService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class ClaimService {
    public record Ref(String id, String fingerprint) {}
    public record Allocation(String id, String fingerprint, Long amountMinor) {}
    public record Save(String id, Long revision, String operationId, String payer, String payerType,
            String manualSource, Long submittedMinor, Long approvedMinor, LocalDate submittedDate,
            LocalDate expectedDate, String decision, String planId, List<Ref> expenses, List<Allocation> receipts) {}
    public record Source(String id, String fingerprint, String account, LocalDate date, String description,
            long amountMinor, String originalId) {}
    public record Plan(String id, String title) {}
    public record History(long revision, Instant recordedAt, String decision, long submittedMinor,
            Long approvedMinor, Long receivedMinor, int expenseCount, int receiptCount,
            List<Ref> expenses, List<Allocation> receipts, String payer, String payerType,
            String manualSource, LocalDate submittedDate, LocalDate expectedDate, String planId) {}
    public record Claim(String id, long revision, String payer, String payerType, String manualSource,
            long submittedMinor, Long approvedMinor, LocalDate submittedDate, LocalDate expectedDate,
            String decision, String planId, List<Ref> expenses, List<Allocation> receipts,
            Long receivedMinor, Long outstandingMinor, long uncertainMinor, Long disallowedMinor,
            String settlement, boolean stale, List<History> history) {}
    public record Workspace(List<Claim> claims, List<Source> sources, List<Plan> plans) {}
    public record Outlook(String id, String payer, LocalDate expectedDate, long uncertainMinor, boolean stale, String decision) {}
    private record Row(long revision, Instant recordedAt, Save value) {}

    private static final Set<String> DECISIONS = Set.of("DRAFT","SUBMITTED","QUERIED","APPROVED","REJECTED","WITHDRAWN");
    private static final Set<String> PAYER_TYPES = Set.of("EMPLOYER","INSURER","MERCHANT");
    private static final Set<String> CLOSED = Set.of("REJECTED","WITHDRAWN");
    private static final long MAX_MINOR = 100_000_000_000L;
    private static final String ALL_ROWS = """
        select owner_id,claim_id,revision,operation_id,recorded_at,payload from claim_revisions
        """;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DecisionPlanService plans;
    private final WorkspaceBackupService backup;

    public ClaimService(JdbcTemplate db, ObjectMapper json, DecisionPlanService plans, WorkspaceBackupService backup) {
        this.db = db;
        this.json = json;
        this.plans = plans;
        this.backup = backup;
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    private static void conflict(String message) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static boolean uuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException ex) { return false; }
    }

    private static boolean label(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.chars().noneMatch(Character::isISOControl);
    }

    private static void validRef(String id, String fingerprint) {
        require(label(id, 36) && fingerprint != null && fingerprint.matches("[0-9a-f]{64}"),
                "Choose reviewed evidence from the current list");
    }

    private static void validate(Save s) {
        require(s != null && uuid(s.id()) && uuid(s.operationId()) && s.revision() != null
                && s.revision() >= 0 && s.revision() < Long.MAX_VALUE, "Valid claim, operation and revision required");
        require(label(s.payer(), 80) && PAYER_TYPES.contains(Objects.toString(s.payerType(), "")), "Choose a payer and payer type");
        require(DECISIONS.contains(Objects.toString(s.decision(), "")), "Choose a claim decision");
        require(s.submittedMinor() != null && s.submittedMinor() > 0 && s.submittedMinor() <= MAX_MINOR,
                "Claimed amount must be positive and within one billion euros");
        require(s.approvedMinor() == null || (s.approvedMinor() >= 0 && s.approvedMinor() <= s.submittedMinor()),
                "Approved amount must be between zero and the claimed amount");
        require(!"APPROVED".equals(s.decision()) || (s.approvedMinor() != null && s.approvedMinor() > 0),
                "Enter the approved amount, or record a rejection");
        require(!Set.of("DRAFT","SUBMITTED","QUERIED").contains(s.decision()) || s.approvedMinor() == null,
                "Use the approved decision to record an approved amount");
        require("DRAFT".equals(s.decision()) || s.submittedDate() != null, "Enter the date submitted");
        require(s.expectedDate() == null || s.submittedDate() == null || !s.expectedDate().isBefore(s.submittedDate()),
                "Expected date precedes submission");
        require(s.planId() == null || label(s.planId(), 36), "Invalid follow-up plan");
        require(s.expenses() != null && s.receipts() != null && s.expenses().size() <= 100 && s.receipts().size() <= 100,
                "Choose up to 100 expenses and 100 receipts");
        require(s.manualSource() == null || label(s.manualSource(), 120), "Manual source must be a short nonblank reference");
        require(!s.expenses().isEmpty() || s.manualSource() != null, "Choose reviewed expenses or enter a manual source");
        Set<String> ids = new HashSet<>();
        for (Ref ref : s.expenses()) {
            require(ref != null, "Choose a reviewed expense");
            validRef(ref.id(), ref.fingerprint());
            require(ids.add(ref.id()), "Duplicate expense evidence");
        }
        long received = 0;
        for (Allocation a : s.receipts()) {
            require(a != null, "Choose a reviewed receipt");
            validRef(a.id(), a.fingerprint());
            require(ids.add(a.id()), "Duplicate receipt or expense");
            require(a.amountMinor() != null && a.amountMinor() > 0 && a.amountMinor() <= MAX_MINOR,
                    "Receipt allocation must be a positive amount");
            received = Math.addExact(received, a.amountMinor());
        }
        require(received <= entitlement(s), "Receipt allocations exceed the claim amount");
        require(!"DRAFT".equals(s.decision()) || received == 0, "Draft claims cannot have matched receipts");
    }

    private static long entitlement(Save s) {
        return s.approvedMinor() == null ? s.submittedMinor() : s.approvedMinor();
    }

    private static String hash(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                // SQL text can contain arbitrary punctuation. Prefix the UTF-8 byte length.
                byte[] bytes = Objects.toString(field,"").getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private static Map<String,Source> sources(JdbcTemplate db, String owner) {
        return sources(db,owner,null);
    }

    private static Map<String,Source> sources(JdbcTemplate db, String owner, Set<String> selected) {
        if (selected!=null && selected.isEmpty()) return Map.of();
        String sql = """
            select e.*,a.name as account_name from ledger_entries e join ledger_accounts a on a.id=e.account_id
            where a.owner_id=? and e.kind='ACTIVITY' and e.status='BOOKED' and e.review_state='CONFIRMED'
              and e.amount_minor<>0
              and ((e.link_type is null and e.linked_entry_id is null and (e.amount_minor<0 or a.kind='CASH'))
                    or (e.link_type='REFUND' and e.amount_minor>0 and e.linked_entry_id is not null))
              and not exists (select 1 from ledger_entries r where r.linked_entry_id=e.id
                              and r.link_type='REVERSAL' and r.status<>'VOID')
            """;
        List<Object> parameters = new ArrayList<>();
        parameters.add(owner);
        if (selected!=null) {
            sql += " and e.id in (" + String.join(",",Collections.nCopies(selected.size(),"?")) + ")";
            parameters.addAll(selected);
        }
        sql += " order by e.activity_date desc,a.name,e.description,e.id";
        Map<String,Source> result = new LinkedHashMap<>();
        db.query(sql, rs -> {
            String id = rs.getString("id");
            String fingerprint = hash(id, rs.getString("account_id"), rs.getString("reference"),
                    rs.getString("activity_date"), rs.getString("amount_minor"), rs.getString("description"),
                    rs.getString("category_id"), rs.getString("allocation_revision"), rs.getString("link_type"),
                    rs.getString("linked_entry_id"), rs.getString("source"));
            result.put(id, new Source(id, fingerprint, rs.getString("account_name"), rs.getObject("activity_date",LocalDate.class),
                    rs.getString("description"), rs.getLong("amount_minor"), rs.getString("linked_entry_id")));
        }, parameters.toArray());
        // A linked credit cannot disclose a now-ineligible original purchase identifier.
        result.values().removeIf(source -> source.originalId()!=null && !result.containsKey(source.originalId()));
        return result;
    }

    private static boolean matches(Map<String,Source> sources, String id, String fingerprint) {
        Source item = sources.get(id);
        return item != null && item.fingerprint().equals(fingerprint);
    }

    private static Save decode(ObjectMapper mapper, String payload) {
        try { return mapper.readerFor(Save.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(payload); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid stored claim"); }
    }

    private Map<String,List<Row>> rows(String owner) {
        Map<String,List<Row>> result = new LinkedHashMap<>();
        db.query(ALL_ROWS + " where owner_id=? order by claim_id,revision", rs -> {
            result.computeIfAbsent(rs.getString("claim_id"), unused -> new ArrayList<>())
                    .add(new Row(rs.getLong("revision"), rs.getTimestamp("recorded_at").toInstant(), decode(json,rs.getString("payload"))));
        }, owner);
        return result;
    }

    private List<Plan> visiblePlans() {
        return plans.list().stream().map(p -> new Plan(p.id(),p.data().content().title())).toList();
    }

    public Workspace workspace() {
        AccessContext.requireEdit();
        String owner = AccessContext.userId();
        Map<String,Source> sources = sources(db,owner);
        List<Plan> options = visiblePlans();
        Set<String> planIds = new HashSet<>(options.stream().map(Plan::id).toList());
        List<Claim> claims = rows(owner).values().stream().map(history -> view(history,sources,planIds))
                .sorted(Comparator.comparing(Claim::expectedDate,Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Claim::payer).thenComparing(Claim::id)).toList();
        return new Workspace(claims,List.copyOf(sources.values()),options);
    }

    /** Receipt references remain reserved until explicitly released, even if stale. */
    public static Set<String> activeReceiptIds(JdbcTemplate db, ObjectMapper mapper, String owner) {
        Set<String> result = new HashSet<>();
        db.query(ALL_ROWS + """
                c where c.owner_id=? and not exists
                (select 1 from claim_revisions later where later.owner_id=c.owner_id
                    and later.claim_id=c.claim_id and later.revision>c.revision)
                """, rs -> {
            for (Allocation receipt : decode(mapper,rs.getString("payload")).receipts()) result.add(receipt.id());
        }, owner);
        return result;
    }

    /** Forecast reads current owner-scoped claims only. No plan, audit or candidate data leaves this endpoint. */
    public List<Outlook> outlook() {
        AccessContext.requireEdit();
        String owner = AccessContext.userId();
        List<Row> current = db.query(ALL_ROWS + """
                 c where c.owner_id=? and not exists
                 (select 1 from claim_revisions later where later.owner_id=c.owner_id
                     and later.claim_id=c.claim_id and later.revision>c.revision)
                """, (rs, i) -> new Row(rs.getLong("revision"),rs.getTimestamp("recorded_at").toInstant(),
                        decode(json,rs.getString("payload"))), owner);
        if (current.isEmpty()) return List.of();
        Set<String> referenced = new HashSet<>();
        for (Row row : current) {
            row.value().expenses().forEach(ref -> referenced.add(ref.id()));
            row.value().receipts().forEach(ref -> referenced.add(ref.id()));
        }
        Map<String,Source> eligible = sources(db,owner,referenced);
        return current.stream().map(row -> view(List.of(row),eligible,Set.of()))
                .map(c -> new Outlook(c.id(),c.payer(),c.expectedDate(),c.uncertainMinor(),c.stale(),c.decision()))
                .sorted(Comparator.comparing(Outlook::expectedDate,Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Outlook::payer).thenComparing(Outlook::id)).toList();
    }

    private static History history(Row row, Map<String,Source> sources, Set<String> plans) {
        Save s = row.value();
        List<Ref> expenses = s.expenses().stream().filter(r -> matches(sources,r.id(),r.fingerprint())).toList();
        Set<String> originals = new HashSet<>(expenses.stream().map(Ref::id).toList());
        List<Allocation> receipts = s.receipts().stream().filter(a -> {
            if (!matches(sources,a.id(),a.fingerprint())) return false;
            String original = sources.get(a.id()).originalId();
            return original == null || originals.contains(original);
        }).toList();
        boolean complete = receipts.size() == s.receipts().size() && expenses.size() == s.expenses().size();
        Long received = complete ? receipts.stream().mapToLong(Allocation::amountMinor).sum() : null;
        return new History(row.revision(),row.recordedAt(),s.decision(),s.submittedMinor(),s.approvedMinor(),received,
                expenses.size(),receipts.size(),expenses,receipts,s.payer(),s.payerType(),s.manualSource(),
                s.submittedDate(),s.expectedDate(),s.planId()!=null && plans.contains(s.planId()) ? s.planId() : null);
    }

    private static Claim view(List<Row> rows, Map<String,Source> sources, Set<String> plans) {
        List<History> history = rows.stream().map(row -> history(row,sources,plans)).toList();
        Save s = rows.getLast().value();
        History h = history.getLast();
        Long received = h.receivedMinor();
        Long outstanding = null;
        Long disallowed = null;
        String settlement = "NEEDS_REVIEW";
        long uncertain = 0;
        if (received != null) {
            long remaining = entitlement(s)-received;
            boolean closed = CLOSED.contains(s.decision());
            outstanding = closed ? 0L : remaining;
            if (!closed && !"DRAFT".equals(s.decision())) uncertain = remaining;
            disallowed = "REJECTED".equals(s.decision()) ? s.submittedMinor()-received
                    : s.approvedMinor()==null ? 0L : s.submittedMinor()-s.approvedMinor();
            settlement = received == 0 ? "UNPAID" : remaining == 0 ? "FULLY_RECEIVED" : "PARTIALLY_RECEIVED";
        }
        return new Claim(s.id(),h.revision(),s.payer(),s.payerType(),s.manualSource(),s.submittedMinor(),s.approvedMinor(),
                s.submittedDate(),s.expectedDate(),s.decision(),h.planId(),h.expenses(),h.receipts(),received,
                outstanding,uncertain,disallowed,settlement,received == null,history);
    }

    @Transactional
    public void save(Save s) {
        AccessContext.requireEdit();
        validate(s);
        String owner = AccessContext.userId();
        // Keep the existing workspace admission lock until commit: parallel requests or
        // service calls cannot both spend the same free receipt or exceed backup capacity.
        backup.guardPlanMutation();
        List<String> replay = db.queryForList("select payload from claim_revisions where owner_id=? and operation_id=?",
                String.class,owner,s.operationId());
        if (!replay.isEmpty()) {
            if (!s.equals(decode(json,replay.getFirst()))) conflict("Operation already used with different details");
            return;
        }
        Map<String,List<Row>> history = rows(owner);
        List<Row> prior = history.getOrDefault(s.id(),List.of());
        long revision = prior.isEmpty() ? 0 : prior.getLast().revision();
        if (s.revision() != revision) conflict("Claim changed. Reload before saving");
        if (s.planId()!=null) plans.get(s.planId());
        Map<String,Source> sources = sources(db,owner);
        for (Allocation receipt : s.receipts()) {
            if (SplitService.receiptReserved(db, json, owner, receipt.id()))
                conflict("Receipt is already reserved by a shared expense");
        }
        verifyEvidence(s,sources,history,prior.isEmpty() ? null : prior.getLast().value());
        String payload;
        try { payload=json.writeValueAsString(s); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid claim fields"); }
        db.update("""
                insert into claim_revisions(owner_id,claim_id,revision,operation_id,recorded_at,payload)
                values(?,?,?,?,CURRENT_TIMESTAMP,?)
                """,owner,s.id(),revision+1,s.operationId(),payload);
        backup.assertMutationRecoverable();
    }

    private static void verifyEvidence(Save s, Map<String,Source> sources, Map<String,List<Row>> history, Save prior) {
        verifyExpenseCoverage(s, sources, false);
        Set<String> expenses = new HashSet<>(s.expenses().stream().map(Ref::id).toList());
        Map<String,Long> used = new HashMap<>();
        history.forEach((claimId, revisions) -> {
            if (!claimId.equals(s.id())) for (Allocation a : revisions.getLast().value().receipts())
                used.merge(a.id(),a.amountMinor(), Math::addExact);
        });
        for (Allocation a : s.receipts()) {
            if (!matches(sources,a.id(),a.fingerprint())) conflict("Receipt evidence changed or is unavailable. Re-select or remove it");
            Source source = sources.get(a.id());
            require(source.amountMinor()>0, "Choose a reviewed credit as a receipt");
            require(source.originalId()==null || expenses.contains(source.originalId()), "Link the original expense for this refund");
            if (a.amountMinor()>source.amountMinor()-used.getOrDefault(a.id(),0L))
                conflict("Receipt amount is already allocated or exceeds the available credit");
        }
        validateClosure(s,prior);
    }

    private static void verifyExpenseCoverage(Save claim, Map<String,Source> sources, boolean recovering) {
        long expenseMinor = 0;
        boolean allCurrent = true;
        for (Ref ref : claim.expenses()) {
            if (!matches(sources, ref.id(), ref.fingerprint())) {
                if (!recovering) conflict("Expense evidence changed or is unavailable. Re-select or remove it");
                // Changed or removed evidence keeps its historical link. Its original cost cannot be re-proven.
                allCurrent = false;
                continue;
            }
            long amount = sources.get(ref.id()).amountMinor();
            require(amount < 0, "Expense evidence must be a reviewed debit");
            expenseMinor = Math.min(MAX_MINOR, expenseMinor + Math.min(MAX_MINOR, -amount));
        }
        require(!allCurrent || claim.manualSource() != null || claim.submittedMinor() <= expenseMinor,
                "Claimed amount exceeds the linked expenses");
    }

    private static void validateClosure(Save s, Save prior) {
        if (CLOSED.contains(s.decision())) {
            for (Allocation a : s.receipts())
                require(prior!=null && prior.receipts().stream().anyMatch(old -> old.id().equals(a.id()) &&
                        a.amountMinor()<=old.amountMinor()), "Closed claims can only retain or release prior receipts");
        }
    }

    /** Validate stored values and row identities without requiring superseded bank evidence to still be eligible. */
    public static void validateRecovered(JdbcTemplate db, ObjectMapper mapper) {
        Map<String,String> evidenceOwners = db.query(
                "select e.id,a.owner_id from ledger_entries e join ledger_accounts a on a.id=e.account_id",
                rs -> { Map<String,String> result = new HashMap<>();
                    while (rs.next()) result.put(rs.getString(1),rs.getString(2)); return result; });
        Map<String,String> planOwners = db.query("select id,owner_id from decision_plans",
                rs -> { Map<String,String> result = new HashMap<>();
                    while (rs.next()) result.put(rs.getString(1),rs.getString(2)); return result; });
        Map<String,Map<String,Source>> sourcesByOwner = new HashMap<>();
        Map<String,Map<String,Save>> current = new HashMap<>();
        db.query(ALL_ROWS + " order by owner_id,claim_id,revision", rs -> {
            Save s = decode(mapper,rs.getString("payload"));
            validate(s);
            String owner = rs.getString("owner_id");
            String id = rs.getString("claim_id");
            Map<String,Save> ownerClaims = current.computeIfAbsent(owner,unused -> new HashMap<>());
            Save prior = ownerClaims.get(id);
            long revision = rs.getLong("revision");
            require(s.id().equals(id) && s.operationId().equals(rs.getString("operation_id"))
                    && s.revision()==revision-1 && s.revision()==(prior==null ? 0 : prior.revision()+1),
                    "Invalid recovered claim revision history");
            verifyExpenseCoverage(s, sourcesByOwner.computeIfAbsent(owner, key -> sources(db, key)), true);
            validateClosure(s,prior);
            for (Ref ref : s.expenses()) validateOwner(evidenceOwners,ref.id(),owner);
            for (Allocation a : s.receipts()) validateOwner(evidenceOwners,a.id(),owner);
            if (s.planId()!=null) validateOwner(planOwners,s.planId(),owner);
            ownerClaims.put(id,s);
        });
        current.forEach((owner, claims) -> {
            Map<String,Source> eligible = sourcesByOwner.get(owner);
            Map<String,Long> used = new HashMap<>();
            for (Save claim : claims.values()) {
                for (Allocation a : claim.receipts()) {
                    if (!matches(eligible,a.id(),a.fingerprint())) continue;
                    Source source = eligible.get(a.id());
                    // An earlier change to the original debit may have made this linked
                    // refund stale. Its allocation still reserves the receipt amount.
                    require(source.originalId()==null || claim.expenses().stream().anyMatch(ref -> ref.id().equals(source.originalId())),
                            "Invalid recovered claim refund relationship");
                    long reserved = used.merge(a.id(),a.amountMinor(), Math::addExact);
                    require(reserved<=source.amountMinor(), "Recovered claims overallocate a current receipt");
                }
            }
        });
    }

    private static void validateOwner(Map<String,String> owners, String id, String owner) {
        // Physically deleted evidence remains a repairable stale reference.
        require(!owners.containsKey(id) || owner.equals(owners.get(id)), "Recovered claim references another owner's records");
    }
}
