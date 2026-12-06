package com.householdfinance.splits;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.claims.ClaimService;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.householdfinance.splits.SplitRules.*;

public final class SplitRecovery {
    private SplitRecovery() {}

    public static void validate(JdbcTemplate db, ObjectMapper mapper) {
        Map<String,String> evidenceOwners = db.query(
                "select e.id,a.owner_id from ledger_entries e join ledger_accounts a on a.id=e.account_id",
                rs -> {
                    Map<String,String> owners = new HashMap<>();
                    while (rs.next()) owners.put(rs.getString(1), rs.getString(2));
                    return owners;
                });
        Map<String,String> users = db.query("select id,username from household_users", rs -> {
            Map<String,String> names = new HashMap<>();
            while (rs.next()) names.put(rs.getString(1), rs.getString(2));
            return names;
        });
        var byPayer = new HashMap<String,Map<String,SplitEvidence.Source>>();
        var evidence = new SplitEvidence(db);
        var latest = new HashMap<String,SplitService.Row>();
        var usedShareKeys = new HashMap<String,Set<String>>();
        for (var row : SplitService.recoveryRows(db, mapper)) {
            var previous = latest.get(row.id());
            require(uuid(row.id()) && uuid(row.operation()) && row.snapshot() != null
                    && row.snapshot().action() != null && label(row.snapshot().requestHash(),64)
                    && row.snapshot().requestHash().matches("[0-9a-f]{64}")
                    && row.revision() == (previous == null ? 1 : previous.revision()+1)
                    && (previous == null || previous.payer().equals(row.payer())),
                    "Invalid recovered shared-expense revision");
            var sources = byPayer.computeIfAbsent(row.payer(), evidence::forOwner);
            checkState(row.payer(), row.snapshot().state(), users, evidenceOwners, sources);
            verifyTransition(row, previous);
            var oldKeys = usedShareKeys.computeIfAbsent(row.id(), id -> new HashSet<>());
            var priorKeys = previous == null ? Set.<String>of() : previous.snapshot().state().shares().stream()
                    .map(Share::key).collect(java.util.stream.Collectors.toSet());
            for (var share : row.snapshot().state().shares()) {
                require(oldKeys.add(share.key()) || priorKeys.contains(share.key()), "Recovered split reused a removed share key");
            }
            latest.put(row.id(),row);
        }
        var purchases = new HashSet<String>();
        var reservations = new HashSet<String>();
        var claims = new HashMap<String,Set<String>>();
        for (var row : latest.values()) {
            var state = row.snapshot().state();
            if (state.cancelled()) continue;
            require(purchases.add(state.purchase().id()), "Recovered splits duplicate an active purchase");
            var claimed = claims.computeIfAbsent(row.payer(), owner -> ClaimService.activeReceiptIds(db, mapper, owner));
            for (var payment : state.settlements()) {
                if (payment.reversed() || payment.receipt() == null) continue;
                String id = payment.receipt().id();
                require(reservations.add(id) && !claimed.contains(id), "Recovered splits duplicate an active receipt");
            }
        }
    }

    private static void checkState(String payer, State state, Map<String,String> users, Map<String,String> evidenceOwners,
                                   Map<String,SplitEvidence.Source> sources) {
        require(state != null && label(state.title(),120) && validRef(state.purchase()) && validAmount(state.totalMinor())
                && state.division() != null && state.shares() != null && state.settlements() != null
                && state.shares().size() >= 2 && state.shares().size() <= MAX_SHARES
                && state.settlements().size() <= MAX_SETTLEMENTS, "Invalid recovered shared expense");
        checkOwner(evidenceOwners, payer, state.purchase());
        var purchase = SplitEvidence.current(sources, state.purchase());
        if (purchase != null)
            require(purchase.kind() == SplitEvidence.Kind.PURCHASE && -purchase.amountMinor() == state.totalMinor(),
                    "Recovered split does not match the reviewed purchase");
        Set<String> keys = new HashSet<>();
        Set<String> members = new HashSet<>();
        long allocated = 0;
        for (Share share : state.shares()) {
            require(share != null && uuid(share.key()) && keys.add(share.key()) && label(share.label(),80)
                    && validAmount(share.amountMinor()) && share.response() != null, "Invalid recovered share");
            if (share.memberId() == null) {
                require(share.response() == Response.EXTERNAL, "Invalid external share response");
            } else {
                require(users.containsKey(share.memberId()) && members.add(share.memberId()),
                        "Unknown or duplicate recovered household member");
                require(payer.equals(share.memberId()) ? share.response() == Response.PAYER
                        : Set.of(Response.PENDING,Response.ACCEPTED,Response.DISPUTED).contains(share.response()),
                        "Invalid household share response");
            }
            if (state.division() == Division.EQUAL) {
                long each = state.totalMinor() / state.shares().size();
                require(share.amountMinor() == each + (keys.size() <= state.totalMinor() % state.shares().size() ? 1 : 0),
                        "Recovered equal split has invalid rounding");
            }
            allocated += share.amountMinor();
        }
        require(allocated == state.totalMinor() && state.shares().stream().anyMatch(s -> !payer.equals(s.memberId())),
                "Recovered shares do not total the expense");
        Set<String> paymentIds = new HashSet<>();
        for (Settlement payment : state.settlements()) {
            require(payment != null && uuid(payment.id()) && paymentIds.add(payment.id()) && uuid(payment.shareKey())
                    && validAmount(payment.amountMinor()) && payment.date() != null
                    && label(payment.note(),160) && payment.evidence() != null, "Invalid recovered settlement");
            require(!state.cancelled() || payment.reversed(), "Cancelled expense has an active settlement");
            if (!payment.reversed()) {
                require(state.shares().stream().anyMatch(s -> s.key().equals(payment.shareKey()) && !payer.equals(s.memberId())
                        && paid(state,s.key()) <= s.amountMinor()), "Recovered settlement exceeds its share");
            }
            if (purchase != null)
                require(!payment.date().isBefore(purchase.date()), "Recovered settlement predates the purchase");
            if (payment.evidence() == Evidence.MANUAL) {
                require(payment.receipt() == null, "Manual settlement has a receipt reference");
                continue;
            }
            require(validRef(payment.receipt()), "Malformed recovered receipt reference");
            checkOwner(evidenceOwners, payer, payment.receipt());
            var receipt = SplitEvidence.current(sources, payment.receipt());
            if (receipt != null) {
                var kind = payment.evidence() == Evidence.TRANSFER ? SplitEvidence.Kind.TRANSFER : SplitEvidence.Kind.RECEIPT;
                require(receipt.kind() == kind && payment.amountMinor() <= receipt.amountMinor()
                        && payment.date().equals(receipt.date()), "Recovered settlement does not match its receipt");
            }
        }
    }

    private static void checkOwner(Map<String,String> owners, String owner, Ref reference) {
        require(!owners.containsKey(reference.id()) || owner.equals(owners.get(reference.id())),
                "Recovered shared expense references someone else's ledger");
    }

    private static void verifyTransition(SplitService.Row row, SplitService.Row previous) {
        Snapshot snapshot = row.snapshot();
        State now = snapshot.state();
        Action action = snapshot.action();
        boolean payer = row.payer().equals(row.actor());
        if (previous == null) {
            require(payer && action == Action.PROPOSE && !now.cancelled() && now.settlements().isEmpty()
                    && now.shares().stream().noneMatch(s -> s.response() == Response.ACCEPTED || s.response() == Response.DISPUTED),
                    "Recovered expense must begin with the payer's proposal");
            return;
        }
        State before = previous.snapshot().state();
        require(!before.cancelled() && now.purchase().equals(before.purchase()) && now.totalMinor() == before.totalMinor(),
                "Recovered split changed its purchase");
        if (action == Action.REVISE) {
            require(payer && !now.cancelled() && label(snapshot.reason(),160)
                    && now.settlements().equals(before.settlements()),
                    "Invalid recovered revision reason or settlement history");
            for (Share share : now.shares()) {
                var old = before.shares().stream().filter(s -> s.key().equals(share.key())).findFirst().orElse(null);
                require(old == null || Objects.equals(old.memberId(),share.memberId()), "Recovered revision reassigned a share");
                if (share.response() == Response.ACCEPTED || share.response() == Response.DISPUTED)
                    require(old != null && share.amountMinor() == old.amountMinor() && share.response() == old.response(),
                            "Recovered revision changed participant consent");
            }
            return;
        }
        require(now.title().equals(before.title()) && now.division() == before.division(), "Unexpected change to recovered split");
        if (action == Action.ACCEPT || action == Action.DISPUTE) {
            Response response = action == Action.ACCEPT ? Response.ACCEPTED : Response.DISPUTED;
            require(!payer && !now.cancelled() && now.settlements().equals(before.settlements())
                    && Objects.equals(snapshot.target(), before.shares().stream()
                        .filter(s -> row.actor().equals(s.memberId())).map(Share::key).findFirst().orElse(null))
                    && before.shares().stream().anyMatch(s -> row.actor().equals(s.memberId()) && s.response()!=response),
                    "Recovered response was not made by its participant");
            var expected = before.shares().stream().map(s -> row.actor().equals(s.memberId())
                    ? new Share(s.key(),s.memberId(),s.label(),s.amountMinor(),response) : s).toList();
            require(now.shares().equals(expected), "Recovered response changed another share");
            return;
        }
        require(payer && now.shares().equals(before.shares()), "Recovered action changed a participant share");
        switch (action) {
            case SETTLE -> {
                require(!now.cancelled() && now.settlements().size() == before.settlements().size()+1
                        && now.settlements().subList(0,before.settlements().size()).equals(before.settlements()),
                        "Invalid recovered settlement history");
                var added = now.settlements().getLast();
                require(added.id().equals(row.operation()) && added.id().equals(snapshot.target()) && !added.reversed(),
                        "Invalid recovered settlement event");
            }
            case REVERSE -> {
                require(!now.cancelled() && label(snapshot.reason(),160), "Invalid recovered reversal reason");
                var expected = new ArrayList<>(before.settlements());
                int index = -1;
                for (int i=0; i<expected.size(); i++)
                    if (expected.get(i).id().equals(snapshot.target())) index=i;
                require(index >= 0 && !expected.get(index).reversed(), "Invalid recovered reversal target");
                var p = expected.get(index);
                expected.set(index,new Settlement(p.id(),p.shareKey(),p.amountMinor(),p.date(),p.note(),p.evidence(),p.receipt(),true));
                require(now.settlements().equals(expected), "Recovered reversal changed settlement evidence");
            }
            case CANCEL -> require(now.cancelled() && label(snapshot.reason(),160)
                    && now.settlements().equals(before.settlements()), "Invalid recovered cancellation");
            default -> throw new IllegalArgumentException("Invalid recovered shared-expense action");
        }
    }
}
