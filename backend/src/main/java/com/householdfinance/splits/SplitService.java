package com.householdfinance.splits;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.claims.ClaimService;
import com.householdfinance.workspace.WorkspaceBackupService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static com.householdfinance.splits.SplitRules.*;

@Service
@Transactional(readOnly = true)
public class SplitService {
    record Member(String id, String label) {}
    record ShareView(String key, String memberId, String label, long amountMinor, Response response,
                     Long outstandingMinor, boolean stale) {}
    record SettlementView(String id, String shareKey, long amountMinor, LocalDate date, String note,
                          Evidence evidence, SplitEvidence.Source source, boolean reversed, boolean stale) {}
    record History(long revision, Instant at, String action, String reason, String title,
                   List<ShareView> shares, SettlementView settlement) {}
    record View(String id, long revision, String payerName, boolean payer, String title, long totalMinor, Division division,
                boolean cancelled, boolean purchaseStale, SplitEvidence.Source purchase, List<ShareView> shares,
                List<SettlementView> settlements, List<History> history) {}
    record Workspace(boolean canPropose, List<Member> members, List<SplitEvidence.Source> purchases,
                     List<SplitEvidence.Source> payments, List<View> expenses) {}
    record Row(String id, String payer, String actor, String operation, long revision, Instant at, Snapshot snapshot) {}

    private static final String COLUMNS = "select split_id,payer_id,actor_id,operation_id,revision,recorded_at,payload from split_revisions";
    private static final String LATEST = COLUMNS + """
             s where revision=(select max(r.revision) from split_revisions r where r.split_id=s.split_id)
            """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final WorkspaceBackupService backup;
    private final SplitEvidence evidence;

    SplitService(JdbcTemplate db, ObjectMapper json, WorkspaceBackupService backup) {
        this.db = db;
        this.json = json;
        this.backup = backup;
        this.evidence = new SplitEvidence(db);
    }

    private static RuntimeException rejected(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    static List<Row> rows(JdbcTemplate db, ObjectMapper mapper, String query, Object... args) {
        return db.query(query, (rs, i) -> new Row(rs.getString("split_id"), rs.getString("payer_id"),
                rs.getString("actor_id"), rs.getString("operation_id"), rs.getLong("revision"),
                rs.getTimestamp("recorded_at").toInstant(), decode(mapper, rs.getString("payload"))), args);
    }

    private static Snapshot decode(ObjectMapper mapper, String data) {
        try {
            return mapper.readerFor(Snapshot.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(data);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid stored shared-expense revision");
        }
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid shared-expense fields"); }
    }

    private Map<String,String> members(boolean activeOnly) {
        Map<String,String> result = new LinkedHashMap<>();
        db.query("select id,username from household_users" +
                        (activeOnly ? " where state='ACTIVE' and credential is not null and (roles like '%EDITOR%' or roles like '%READER%')" : "") + " order by username,id",
                rs -> { result.put(rs.getString("id"), rs.getString("username")); });
        return result;
    }

    private static boolean visible(Row row, String actor) {
        return row.payer().equals(actor) || row.snapshot().state().shares().stream().anyMatch(s -> actor.equals(s.memberId()));
    }

    private static boolean reserved(State state, String id) {
        return !state.cancelled() && state.settlements().stream()
                .anyMatch(p -> !p.reversed() && p.receipt() != null && id.equals(p.receipt().id()));
    }

    /** Active explicit matches reserve a receipt even after its source changes. */
    public static boolean receiptReserved(JdbcTemplate db, ObjectMapper mapper, String payer, String id) {
        return rows(db, mapper, LATEST + " and payer_id=?", payer).stream()
                .anyMatch(row -> reserved(row.snapshot().state(), id));
    }

    Workspace workspace() {
        AccessContext.requireRead();
        String actor = AccessContext.userId();
        boolean editor = AccessContext.actor().edits();
        var ownEvidence = evidence.forOwner(actor);
        var names = members(false);
        var latest = rows(db, json, LATEST);
        var activePurchases = new HashSet<String>();
        var reservations = new HashSet<String>();
        var views = new ArrayList<View>();
        var evidenceByOwner = new HashMap<String,Map<String,SplitEvidence.Source>>();
        evidenceByOwner.put(actor, ownEvidence);
        for (Row row : latest) {
            State state = row.snapshot().state();
            if (row.payer().equals(actor) && !state.cancelled()) {
                activePurchases.add(state.purchase().id());
                state.settlements().stream().filter(p -> !p.reversed() && p.receipt()!=null)
                        .forEach(p -> reservations.add(p.receipt().id()));
            }
            if (!visible(row, actor)) continue;
            var current = evidenceByOwner.computeIfAbsent(row.payer(), evidence::forOwner);
            views.add(view(row, actor, names.get(row.payer()), current));
        }
        views.sort(Comparator.comparing((View v) -> v.history().getLast().at()).reversed());
        if (!editor) return new Workspace(false, List.of(), List.of(), List.of(), views);
        reservations.addAll(ClaimService.activeReceiptIds(db, json, actor));
        var purchases = ownEvidence.values().stream().filter(source -> source.kind() == SplitEvidence.Kind.PURCHASE
                && !activePurchases.contains(source.ref().id())).toList();
        var payments = ownEvidence.values().stream().filter(source -> source.kind() != SplitEvidence.Kind.PURCHASE
                && !reservations.contains(source.ref().id())).toList();
        return new Workspace(true, members(true).entrySet().stream().map(m -> new Member(m.getKey(),m.getValue())).toList(),
                purchases, payments, views);
    }

    private View view(Row row, String viewer, String payerName, Map<String,SplitEvidence.Source> sources) {
        State state = row.snapshot().state();
        boolean payer = viewer.equals(row.payer());
        // A downgraded payer retains their own records while the directory and
        // controls that require ledger editing are withheld.
        var purchase = SplitEvidence.current(sources, state.purchase());
        var shares = state.shares().stream().filter(s -> payer || viewer.equals(s.memberId())).toList();
        Set<String> keys = new HashSet<>();
        shares.forEach(share -> keys.add(share.key()));
        var payments = state.settlements().stream().filter(p -> payer || keys.contains(p.shareKey()))
                .map(p -> settlementView(p, payer, sources)).toList();
        var history = new ArrayList<History>();
        for (Row old : rows(db, json, COLUMNS + " where split_id=? and revision<=? order by revision", row.id(), row.revision())) {
            Snapshot snapshot = old.snapshot();
            State past = snapshot.state();
            var allowedShares = past.shares().stream().filter(s -> payer || viewer.equals(s.memberId())).toList();
            if (allowedShares.isEmpty()) continue;
            var affected = past.settlements().stream().filter(p -> p.id().equals(snapshot.target())).findFirst().orElse(null);
            if (!payer && (snapshot.action() == Action.ACCEPT || snapshot.action() == Action.DISPUTE)
                    && allowedShares.stream().noneMatch(s -> s.key().equals(snapshot.target()))) continue;
            if (!payer && affected != null && allowedShares.stream().noneMatch(s -> s.key().equals(affected.shareKey())))
                continue;
            var pastShares = allowedShares.stream().map(s -> new ShareView(s.key(), s.memberId(), s.label(),
                    s.amountMinor(), s.response(), null, false)).toList();
            history.add(new History(old.revision(), old.at(), snapshot.action().name(), payer ? snapshot.reason() : null,
                    past.title(), pastShares, affected == null ? null : settlementView(affected, payer, sources)));
        }
        var currentShares = shares.stream().map(share -> {
            boolean stale = !state.cancelled() && (purchase == null || state.settlements().stream()
                    .anyMatch(p -> p.shareKey().equals(share.key()) && !p.reversed() && stale(p, sources)));
            Long outstanding = stale ? null : state.cancelled() || share.response() == Response.PAYER
                    ? 0L : share.amountMinor() - paid(state, share.key());
            return new ShareView(share.key(), share.memberId(), share.label(), share.amountMinor(),
                    share.response(), outstanding, stale);
        }).toList();
        return new View(row.id(), row.revision(), payerName, payer, state.title(), state.totalMinor(),
                state.division(), state.cancelled(), !state.cancelled() && purchase == null, payer ? purchase : null,
                currentShares, payments, history);
    }

    private static boolean stale(Settlement payment, Map<String,SplitEvidence.Source> sources) {
        return payment.receipt() != null && SplitEvidence.current(sources, payment.receipt()) == null;
    }

    private static SettlementView settlementView(Settlement p, boolean payer, Map<String,SplitEvidence.Source> sources) {
        return new SettlementView(p.id(), p.shareKey(), p.amountMinor(), p.date(), payer ? p.note() : null,
                payer ? p.evidence() : null, payer ? SplitEvidence.current(sources, p.receipt()) : null,
                p.reversed(), !p.reversed() && stale(p, sources));
    }

    @Transactional
    void save(Command request) {
        AccessContext.requireRead();
        require(request != null && request.action() != null && uuid(request.id()) && uuid(request.operationId())
                && request.revision() != null && request.revision() >= 0 && request.revision() < Long.MAX_VALUE,
                "A valid shared expense, action, operation and revision are required");
        String actor = AccessContext.userId();
        String hash = SplitEvidence.hash(encode(request));
        backup.guardPlanMutation();
        var replay = rows(db, json, COLUMNS + " where actor_id=? and operation_id=?", actor, request.operationId());
        if (!replay.isEmpty()) {
            if (!replay.getFirst().snapshot().requestHash().equals(hash))
                throw rejected(HttpStatus.CONFLICT, "Operation already used with different details");
            return;
        }
        var history = rows(db, json, COLUMNS + " where split_id=? order by revision desc fetch first 1 row only", request.id());
        Row last = history.isEmpty() ? null : history.getFirst();
        if (last == null && request.action() != Action.PROPOSE || last != null && !visible(last, actor))
            throw rejected(HttpStatus.NOT_FOUND, "Shared expense unavailable");
        boolean response = request.action() == Action.ACCEPT || request.action() == Action.DISPUTE;
        if (!response) {
            AccessContext.requireEdit();
            if (last != null && !last.payer().equals(actor))
                throw rejected(HttpStatus.NOT_FOUND, "Shared expense unavailable");
        }
        if (request.revision() != (last == null ? 0 : last.revision()))
            throw rejected(HttpStatus.CONFLICT, "Shared expense changed. Reload before saving");
        String payer = last == null ? actor : last.payer();
        State prior = last == null ? null : last.snapshot().state();
        Snapshot next = change(request, prior, payer, actor, hash);
        db.update("""
                insert into split_revisions(split_id,revision,payer_id,actor_id,operation_id,recorded_at,payload)
                values(?,?,?,?,?,CURRENT_TIMESTAMP,?)
                """, request.id(), request.revision()+1, payer, actor, request.operationId(), encode(next));
        backup.assertMutationRecoverable();
    }

    private Snapshot change(Command cmd, State prior, String payer, String actor, String hash) {
        require(prior == null || !prior.cancelled(), "This shared expense was cancelled");
        Map<String,SplitEvidence.Source> sources = evidence.forOwner(payer);
        var purchase = SplitEvidence.current(sources, prior == null ? cmd.purchase() : prior.purchase());
        if (cmd.action() != Action.CANCEL && cmd.action() != Action.REVERSE &&
                (purchase == null || purchase.kind() != SplitEvidence.Kind.PURCHASE))
            throw rejected(HttpStatus.CONFLICT, "Purchase evidence changed or is unavailable");
        State next;
        String target = null;
        String reason = null;
        switch (cmd.action()) {
            case PROPOSE, REVISE -> {
                require(cmd.action() == Action.PROPOSE ? prior == null && validRef(cmd.purchase()) : prior != null,
                        "Choose a reviewed purchase for a new expense");
                require(label(cmd.title(), 120), "Enter a short title that participants may see");
                if (prior != null) {
                    require(label(cmd.note(), 160), "Enter a short revision reason");
                    reason = cmd.note().strip();
                }
                if (prior == null && rows(db, json, LATEST).stream().anyMatch(row -> row.payer().equals(payer)
                        && !row.snapshot().state().cancelled()
                        && row.snapshot().state().purchase().id().equals(purchase.ref().id())))
                    throw rejected(HttpStatus.CONFLICT, "This purchase already has an active shared expense");
                var shares = divide(payer, prior, cmd.division(), cmd.shares(), -purchase.amountMinor(), members(true));
                if (prior != null) {
                    var existingKeys = prior.shares().stream().map(Share::key).collect(java.util.stream.Collectors.toSet());
                    var oldKeys = new HashSet<String>();
                    for (var revision : rows(db, json, COLUMNS + " where split_id=?", cmd.id()))
                        revision.snapshot().state().shares().forEach(share -> oldKeys.add(share.key()));
                    require(shares.stream().noneMatch(share -> oldKeys.contains(share.key()) && !existingKeys.contains(share.key())),
                            "Add a new row when reintroducing a removed participant");
                }
                next = new State(cmd.title().strip(), purchase.ref(), -purchase.amountMinor(), cmd.division(), shares,
                        prior == null ? List.of() : prior.settlements(), false);
            }
            case ACCEPT, DISPUTE -> {
                Share responding = prior.shares().stream().filter(s -> actor.equals(s.memberId()) && !payer.equals(actor))
                        .findFirst().orElseThrow(() -> rejected(HttpStatus.NOT_FOUND, "Share unavailable"));
                require(cmd.shareKey() == null || responding.key().equals(cmd.shareKey()), "Choose your own share");
                Response status = cmd.action() == Action.ACCEPT ? Response.ACCEPTED : Response.DISPUTED;
                require(responding.response() != status, "Your share already has this response");
                target = responding.key();
                next = withShares(prior, prior.shares().stream().map(s -> s.equals(responding)
                        ? new Share(s.key(), s.memberId(), s.label(), s.amountMinor(), status) : s).toList());
            }
            case SETTLE -> {
                next = settle(cmd, prior, payer, sources, purchase.date());
                target = cmd.operationId();
            }
            case REVERSE -> {
                require(label(cmd.note(), 160), "Enter a short reversal reason");
                var payments = new ArrayList<>(prior.settlements());
                int index = -1;
                for (int i=0; i<payments.size(); i++)
                    if (payments.get(i).id().equals(cmd.settlementId())) index=i;
                require(index >= 0 && !payments.get(index).reversed(), "Choose an active settlement to reverse");
                var p = payments.get(index);
                payments.set(index, new Settlement(p.id(), p.shareKey(), p.amountMinor(), p.date(), p.note(),
                        p.evidence(), p.receipt(), true));
                target = p.id();
                reason = cmd.note().strip();
                next = withSettlements(prior, payments);
            }
            case CANCEL -> {
                require(label(cmd.note(), 160), "Enter a short cancellation reason");
                require(prior.settlements().stream().allMatch(Settlement::reversed),
                        "Reverse existing settlements before cancelling this expense");
                reason = cmd.note().strip();
                next = new State(prior.title(), prior.purchase(), prior.totalMinor(), prior.division(),
                        prior.shares(), prior.settlements(), true);
            }
            default -> throw new IllegalStateException("Unhandled shared-expense action");
        }
        return new Snapshot(next, cmd.action(), target, reason, hash);
    }

    private State settle(Command cmd, State prior, String payer, Map<String,SplitEvidence.Source> sources,
                         LocalDate purchaseDate) {
        Share share = prior.shares().stream().filter(s -> s.key().equals(cmd.shareKey()) && !payer.equals(s.memberId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Choose a participant who owes a share"));
        require(prior.settlements().size() < MAX_SETTLEMENTS, "This shared expense has reached its settlement history limit");
        if (prior.settlements().stream().anyMatch(p -> p.shareKey().equals(share.key()) && !p.reversed() && stale(p, sources)))
            throw rejected(HttpStatus.CONFLICT, "Reverse the settlement with unavailable evidence first");
        require(cmd.amountMinor() != null && validAmount(cmd.amountMinor())
                && cmd.amountMinor() <= share.amountMinor() - paid(prior, share.key()),
                "Settlement must be positive and within the outstanding share");
        LocalDate date;
        String note;
        Evidence kind;
        if (cmd.receipt() == null) {
            require(cmd.date() != null && label(cmd.note(), 160), "Enter the payment date and a short evidence note");
            date = cmd.date();
            note = cmd.note().strip();
            kind = Evidence.MANUAL;
        } else {
            var receipt = SplitEvidence.current(sources, cmd.receipt());
            if (receipt == null || receipt.kind() == SplitEvidence.Kind.PURCHASE)
                throw rejected(HttpStatus.CONFLICT, "Select a current reviewed receipt or transfer credit");
            if (receiptReserved(db, json, payer, receipt.ref().id())
                    || ClaimService.activeReceiptIds(db, json, payer).contains(receipt.ref().id()))
                throw rejected(HttpStatus.CONFLICT, "This receipt is already reserved by a shared expense or reimbursement claim");
            require(cmd.amountMinor() <= receipt.amountMinor(), "Settlement exceeds the receipt amount");
            date = receipt.date();
            note = receipt.description().replaceAll("\\p{Cc}", " ").strip();
            if (note.isBlank()) note = "Reviewed credit";
            kind = receipt.kind() == SplitEvidence.Kind.TRANSFER ? Evidence.TRANSFER : Evidence.RECEIPT;
        }
        require(date != null && !date.isBefore(purchaseDate), "Settlement date precedes the purchase");
        var payments = new ArrayList<>(prior.settlements());
        payments.add(new Settlement(cmd.operationId(), share.key(), cmd.amountMinor(), date, note, kind, cmd.receipt(), false));
        return withSettlements(prior, payments);
    }

    static List<Row> recoveryRows(JdbcTemplate db, ObjectMapper mapper) {
        return rows(db, mapper, COLUMNS + " order by split_id,revision");
    }
}
