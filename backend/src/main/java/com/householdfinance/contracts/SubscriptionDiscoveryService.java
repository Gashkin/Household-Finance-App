package com.householdfinance.contracts;

import com.householdfinance.access.AccessContext;
import com.householdfinance.ledger.LedgerAccountRepository;
import com.householdfinance.ledger.LedgerEntry;
import com.householdfinance.ledger.LedgerEntryRepository;
import com.householdfinance.ledger.CommitmentService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;


/** Deterministic, owner-scoped hints from confirmed ledger activity. Suggestions never mutate finance data. */
@Service
class SubscriptionDiscoveryService {
  record Charge(LocalDate date, long amountMinor, String transactionId) {}
  record Candidate(String id, String accountId, String accountName, String merchant, String currency,
      String frequency, long typicalAmountMinor, int amountSpreadPercent, List<Charge> charges,
      String explanation) {}

  private final LedgerAccountRepository accounts;
  private final LedgerEntryRepository entries;
  private final ContractStore contracts;
  private final CommitmentService commitments;

  SubscriptionDiscoveryService(LedgerAccountRepository accounts, LedgerEntryRepository entries, ContractStore contracts,
      CommitmentService commitments) {
    this.accounts = accounts; this.entries = entries; this.contracts = contracts; this.commitments = commitments;
  }

  @Transactional(readOnly = true)
  List<Candidate> candidates() {
    AccessContext.requireRead();
    var today = LocalDate.now(ZoneId.of("Europe/Dublin"));
    var since = today.minusMonths(14);
    var existing = contracts.visible(AccessContext.userId());
    var scheduled = commitments.get().state().schedules().stream().map(schedule -> schedule.versions().stream()
        .filter(version -> !version.from().isAfter(today)).reduce((first, second) -> second)
        .filter(version -> activeRecurring(version, today))
        .map(version -> version.rule().accountId() + "|" + normalize(version.rule().name())).orElse(null))
        .filter(Objects::nonNull).toList();
    var groups = new LinkedHashMap<String, List<LedgerEntry>>();
    for (var account : accounts.findAll()) {
      if (!AccessContext.owns(account.ownerId) || !account.kind.equals("CASH")) continue;
      for (var entry : entries.findByAccountIdOrderByDateAscReferenceAsc(account.id)) {
        if (entry.date == null || entry.date.isBefore(since) || entry.date.isAfter(today)
            || !"BOOKED".equals(entry.status) || !"CONFIRMED".equals(entry.reviewState)
            || entry.amountMinor >= 0 || entry.linkType != null
            || !"ACTIVITY".equals(entry.kind) || entry.description == null
            || entry.amountMinor == Long.MIN_VALUE || entry.amountMinor < -1_000_000_000_000L) continue;
        var merchant = normalize(entry.description);
        if (merchant.length() < 3 || merchant.matches(".*\\b(refund|reversal|chargeback|cash withdrawal)\\b.*")) continue;
        groups.computeIfAbsent(account.id + "|" + merchant, ignored -> new ArrayList<>()).add(entry);
      }
    }
    var result = new ArrayList<Candidate>();
    for (var group : groups.entrySet()) {
      var values = group.getValue().stream().sorted(Comparator.comparing(e -> e.date)).toList();
      if (values.size() < 3) continue;
      var merchant = normalize(values.getLast().description);
      var accountId = group.getKey().substring(0, group.getKey().indexOf('|'));
      if (existing.stream().anyMatch(saved -> {
        var terms = saved.record().latest().terms();
        var refs = terms.references();
        return (refs == null || refs.accountId() == null || accountId.equals(refs.accountId()))
            && (sameMerchant(saved.record().name(), merchant) || sameMerchant(terms.provider(), merchant));
      })) continue;
      if (scheduled.stream().anyMatch(value -> value.startsWith(accountId + "|")
          && sameMerchant(value.substring(accountId.length() + 1), merchant))) continue;
      var account = accounts.findById(accountId).orElse(null);
      if (account == null || !AccessContext.owns(account.ownerId)) continue;
      var sequence = cadence(values);
      if (sequence == null) continue;
      long[] amounts = values.stream().mapToLong(e -> Math.abs(e.amountMinor)).sorted().toArray();
      long median = amounts[amounts.length / 2];
      long spreadLong = Math.min(100, java.math.BigInteger.valueOf(amounts[amounts.length - 1] - amounts[0])
          .multiply(java.math.BigInteger.valueOf(100)).divide(java.math.BigInteger.valueOf(Math.max(1, median))).longValue());
      if (median < 50 || spreadLong > 30) continue;
      int spread = (int) spreadLong;
      var charges = values.stream().map(e -> new Charge(e.date, Math.abs(e.amountMinor), e.id)).toList();
      var id = digest(accountId + "|" + merchant + "|" + charges.stream().map(Charge::transactionId).toList());
      result.add(new Candidate(id, accountId, account.name, merchant, "EUR", sequence, median, spread,
          charges, values.size() + " confirmed charges with a " + sequence.toLowerCase(Locale.ROOT) + " pattern"));
    }
    return result.stream().sorted(Comparator.comparing(Candidate::merchant, String.CASE_INSENSITIVE_ORDER)
        .thenComparing(Candidate::accountName)).limit(100).toList();
  }

  // Whole normalized token sequences only: Netflix matches Netflix.com, but Net does not match Netflix.
  static boolean sameMerchant(String left, String right) {
    if (left == null || right == null) return false;
    var a = normalize(left);
    var b = normalize(right);
    return a.length() >= 3 && b.length() >= 3
        && ((" " + a + " ").contains(" " + b + " ") || (" " + b + " ").contains(" " + a + " "));
  }

  // Future schedules do not cover historical charges until their anchor/effective date arrives.
  static boolean activeRecurring(CommitmentService.Version version, LocalDate today) {
    var rule = version.rule();
    return !version.cancelled() && !version.from().isAfter(today) && "EXPENSE".equals(rule.direction())
        && !"ONCE".equals(rule.frequency()) && rule.frequency() != null
        && rule.anchor() != null && !rule.anchor().isAfter(today)
        && (rule.end() == null || !rule.end().isBefore(today));
  }

  static String cadence(List<LedgerEntry> rows) {
    var gaps = new ArrayList<Long>();
    for (int i=1;i<rows.size();i++) gaps.add(ChronoUnit.DAYS.between(rows.get(i-1).date, rows.get(i).date));
    if (gaps.size() < 2) return null;
    var monthly = gaps.stream().filter(d -> d >= 25 && d <= 35).count();
    var weekly = gaps.stream().filter(d -> d >= 6 && d <= 8).count();
    if (monthly >= Math.max(2, Math.ceil(gaps.size() * .65))) return "MONTHLY";
    if (weekly >= Math.max(2, Math.ceil(gaps.size() * .65))) return "WEEKLY";
    return null;
  }

  static String normalize(String value) {
    var text = value.toLowerCase(Locale.ROOT).replaceAll("\\b(visa|debit|card|pos|purchase|payment|direct debit)\\b", " ")
        .replaceAll("\\b[0-9]{4,}\\b", " ").replaceAll("[^a-z0-9]+", " ").strip().replaceAll("\\s+", " ");
    return text.length() > 80 ? text.substring(0, 80).strip() : text;
  }

  private static String digest(String value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    catch (Exception e) { throw new IllegalStateException(e); }
  }
}
