package com.householdfinance.splits;

import java.time.LocalDate;
import java.util.*;

final class SplitRules {
    static final long MAX_MINOR = 100_000_000_000L;
    static final int MAX_SHARES = 20;
    static final int MAX_SETTLEMENTS = 100;

    enum Action { PROPOSE, REVISE, ACCEPT, DISPUTE, SETTLE, REVERSE, CANCEL }
    enum Division { EQUAL, CUSTOM }
    enum Response { PAYER, PENDING, ACCEPTED, DISPUTED, EXTERNAL }
    enum Evidence { MANUAL, TRANSFER, RECEIPT }

    record Ref(String id, String fingerprint) {}
    record Pick(String key, String memberId, String label, Long amountMinor) {}
    record Share(String key, String memberId, String label, long amountMinor, Response response) {}
    record Settlement(String id, String shareKey, long amountMinor, LocalDate date, String note,
                      Evidence evidence, Ref receipt, boolean reversed) {}
    record State(String title, Ref purchase, long totalMinor, Division division,
                 List<Share> shares, List<Settlement> settlements, boolean cancelled) {}
    record Command(String id, Long revision, String operationId, Action action,
                   String title, Ref purchase, Division division, List<Pick> shares,
                   String shareKey, Long amountMinor, LocalDate date, String note,
                   Ref receipt, String settlementId) {}
    record Snapshot(State state, Action action, String target, String reason, String requestHash) {}

    private SplitRules() {}

    static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }

    static boolean uuid(String value) {
        if (value == null || value.length() != 36) return false;
        try { return value.equals(UUID.fromString(value).toString()); }
        catch (IllegalArgumentException ex) { return false; }
    }

    static boolean label(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max &&
                value.chars().noneMatch(Character::isISOControl);
    }

    static boolean validRef(Ref ref) {
        return ref != null && uuid(ref.id()) && ref.fingerprint() != null &&
                ref.fingerprint().matches("[0-9a-f]{64}");
    }

    static boolean validAmount(long amount) {
        return amount > 0 && amount <= MAX_MINOR;
    }

    static List<Share> divide(String payer, State prior, Division division, List<Pick> picks, long total,
                             Map<String,String> activeMembers) {
        require(division != null && picks != null && picks.size() >= 2 && picks.size() <= MAX_SHARES,
                "Choose between 2 and 20 participants");
        require(picks.stream().allMatch(Objects::nonNull), "Invalid participant");
        Map<String,Share> old = new HashMap<>();
        if (prior != null) prior.shares().forEach(share -> old.put(share.key(), share));
        Set<String> keys = new HashSet<>();
        Set<String> members = new HashSet<>();
        List<Share> shares = new ArrayList<>();
        long base = total / picks.size();
        long remainder = total % picks.size();
        long allocated = 0;
        for (Pick pick : picks) {
            require(uuid(pick.key()) && keys.add(pick.key()), "Participant keys must be distinct");
            Share previous = old.get(pick.key());
            require(previous == null || Objects.equals(previous.memberId(), pick.memberId()),
                    "Replace a participant with a new row");
            String member = pick.memberId();
            String name;
            if (member == null) {
                require(label(pick.label(), 80), "Enter an external participant label");
                name = pick.label().strip();
            } else {
                require(members.add(member), "A household member can appear only once");
                name = activeMembers.get(member);
                if (name == null && previous != null) name = previous.label();
                require(name != null, "Choose an active household member");
            }
            long amount;
            if (division == Division.EQUAL) {
                amount = base + (shares.size() < remainder ? 1 : 0);
            } else {
                require(pick.amountMinor() != null && validAmount(pick.amountMinor()),
                        "Enter positive custom shares in whole cents");
                amount = pick.amountMinor();
            }
            require(validAmount(amount), "The expense is too small to give each participant a positive share");
            allocated += amount;
            Response response = member == null ? Response.EXTERNAL : payer.equals(member) ? Response.PAYER : Response.PENDING;
            if (response == Response.PENDING && previous != null && previous.amountMinor() == amount)
                response = previous.response();
            shares.add(new Share(pick.key(), member, name, amount, response));
        }
        require(allocated == total, "Custom shares must total the expense exactly");
        require(shares.stream().anyMatch(share -> !payer.equals(share.memberId())),
                "Choose at least one participant other than the payer");
        if (prior != null) {
            for (Share previous : prior.shares()) {
                long paid = paid(prior, previous.key());
                Share revised = shares.stream().filter(s -> s.key().equals(previous.key())).findFirst().orElse(null);
                require(paid == 0 || (revised != null && revised.amountMinor() >= paid && revised.label().equals(previous.label())),
                        "Reverse existing payments before removing, renaming or reducing this share below the amount settled");
            }
        }
        return List.copyOf(shares);
    }

    static long paid(State state, String shareKey) {
        return state.settlements().stream().filter(p -> shareKey.equals(p.shareKey()) && !p.reversed())
                .mapToLong(Settlement::amountMinor).sum();
    }

    static State withShares(State state, List<Share> shares) {
        return new State(state.title(), state.purchase(), state.totalMinor(), state.division(),
                List.copyOf(shares), state.settlements(), state.cancelled());
    }

    static State withSettlements(State state, List<Settlement> settlements) {
        return new State(state.title(), state.purchase(), state.totalMinor(), state.division(),
                state.shares(), List.copyOf(settlements), state.cancelled());
    }
}
