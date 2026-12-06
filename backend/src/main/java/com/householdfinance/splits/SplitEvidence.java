package com.householdfinance.splits;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.householdfinance.splits.SplitRules.*;

final class SplitEvidence {
    enum Kind { PURCHASE, RECEIPT, TRANSFER }
    record Source(Ref ref, String account, LocalDate date, String description, long amountMinor, Kind kind) {}
    private final JdbcTemplate db;

    SplitEvidence(JdbcTemplate db) { this.db = db; }

    static String hash(String... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                if (field == null) {
                    digest.update(ByteBuffer.allocate(4).putInt(-1).array());
                } else {
                    byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    Map<String,Source> forOwner(String owner) {
        // Canonical transfer legs are already classified in Review & reconcile.
        // Match the credit to a split without changing either leg.
        String sql = """
            select e.*, a.name as account_name, t.reference as other_reference,
                   t.activity_date as other_date, t.description as other_description
            from ledger_entries e join ledger_accounts a on a.id=e.account_id
            left join ledger_entries t on t.id=e.linked_entry_id
            left join ledger_accounts b on b.id=t.account_id
            where a.owner_id=? and e.status='BOOKED' and e.review_state='CONFIRMED'
              and abs(e.amount_minor) between 1 and ?
              and not exists (select 1 from ledger_entries r where r.linked_entry_id=e.id
                       and ((r.link_type='REVERSAL' and r.status<>'VOID')
                            or (r.link_type='REFUND' and r.status='BOOKED')))
              and (
                (e.kind='ACTIVITY' and e.link_type is null and e.linked_entry_id is null
                   and (e.amount_minor<0 or a.kind='CASH'))
                or (e.amount_minor>0 and a.kind='CASH' and e.link_type='TRANSFER'
                    and b.owner_id=a.owner_id and t.account_id<>e.account_id
                    and t.status='BOOKED' and t.review_state='CONFIRMED' and t.link_type='TRANSFER'
                    and t.linked_entry_id=e.id and t.amount_minor=-e.amount_minor))
            order by e.activity_date desc, e.id
            """;
        Map<String,Source> result = new LinkedHashMap<>();
        db.query(sql, rs -> {
            String id = rs.getString("id");
            String fingerprint = hash(id, rs.getString("account_id"), rs.getString("reference"),
                    rs.getString("activity_date"), rs.getString("description"), rs.getString("amount_minor"),
                    rs.getString("source"), rs.getString("link_type"), rs.getString("linked_entry_id"),
                    rs.getString("other_reference"), rs.getString("other_date"), rs.getString("other_description"));
            long amount = rs.getLong("amount_minor");
            Kind kind = amount < 0 ? Kind.PURCHASE : rs.getString("link_type") == null ? Kind.RECEIPT : Kind.TRANSFER;
            result.put(id, new Source(new Ref(id, fingerprint), rs.getString("account_name"),
                    rs.getObject("activity_date", LocalDate.class), rs.getString("description"), amount, kind));
        }, owner, MAX_MINOR);
        return result;
    }

    static Source current(Map<String,Source> sources, Ref ref) {
        if (ref == null) return null;
        Source source = sources.get(ref.id());
        return source != null && source.ref().equals(ref) ? source : null;
    }
}
