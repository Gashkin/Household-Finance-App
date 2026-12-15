package com.householdfinance.ledger;

import com.householdfinance.access.AccessContext;

import com.fasterxml.jackson.databind.*;
import com.householdfinance.service.CashPositionService;
import com.householdfinance.service.LedgerWorkbook;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerService {
  public record AccountInput(
      String name, String kind, LocalDate openingDate, String openingEuro, String source) {}

  public record OpeningCorrection(
      Long revision, LocalDate openingDate, String openingEuro, String source) {}

  public record RemoveUnusedAccount(Long revision, String reason) {}

  public record Row(
      String reference,
      LocalDate date,
      String description,
      String amountEuro,
      String status,
      String kind) {}

  public record PreviewInput(String csv, String source, String filename, String workbook, LedgerWorkbook.Mapping mapping) {
    public PreviewInput(String csv, String source) { this(csv, source, null, null, null); }
  }

  public record Proposal(Row row, String disposition, boolean possibleOverlap, int line,
                         String originalDate, String originalDescription, String balance, List<Row> matches) {}

  public record Preview(
      String id,
      long revision,
      Instant expiresAt,
      List<Proposal> proposals,
      LocalDate statementDate,
      String statementBalanceEuro,
      boolean statementBalanceAmbiguous,
      String format, String profile, String digest, String maskedAccount, LedgerWorkbook.Layout layout,
      List<LedgerCsv.Issue> issues, long totalMinor, boolean seenBefore, boolean canRetain) {}

  public record Approval(Long revision, List<Row> rows, Boolean acknowledgedOverlap,
                         List<String> separateReferences, String retainPassword, Boolean confirmMapping) {
    public Approval(Long revision, List<Row> rows, Boolean acknowledgedOverlap) {
      this(revision,rows,acknowledgedOverlap,List.of(),null,false);
    }
  }

  public record Imported(int added, int duplicates, int settled, long revision) {}

  public record Manual(Long revision, Row row, String source, Boolean acknowledgedOverlap) {}

  public record Correction(Long revision, Row row, String reason) {}

  public record Reconcile(
      Long revision,
      String statementEuro,
      String source,
      Boolean commit,
      Boolean acceptAdjustment) {}

  public record Reconciliation(
      long expectedMinor, long statementMinor, long differenceMinor, boolean applied) {}

  public record AccountView(
      String id,
      String name,
      String kind,
      LocalDate openingDate,
      long openingMinor,
      String source,
      long revision,
      long bookedMinor,
      long pendingMinor,
      long pendingDebitMinor,
      int pendingEntries,
      long incomeMinor,
      long spendingMinor,
      LocalDate reconciledDate,
      String reconciledSource,
      boolean reconciled,
      int entries,
      List<String> warnings,
      boolean shared,
      boolean owned) {}

  public record Position(
      LocalDate asOf,
      List<AccountView> accounts,
      long cashMinor,
      long debtSignedMinor,
      long netMinor,
      long cashPendingDebitMinor,
      long incomeMinor,
      long spendingMinor,
      List<String> warnings) {}

  public record Commitment(String label, String amountEuro) {}

  public record Publish(
      String requestId,
      LocalDate asOf,
      Map<String, Long> revisions,
      String reserveEuro,
      List<Commitment> commitments,
      Boolean acknowledged) {}

  private static final class Draft {
    String account, source;
    long revision;
    Instant expires;
    final Map<String, LedgerCsv.SourceRow> rows = new LinkedHashMap<>();
    final Set<String> blocked = new HashSet<>(), duplicates = new HashSet<>(), overlaps = new HashSet<>();
    ImportJournal.Source origin;
    boolean provider;
    byte[] bytes;
    String approvalHash;
    Imported result;
  }

  private final LedgerAccountRepository accounts;
  private final LedgerEntryRepository entries;
  private final LedgerAuditRepository audits;
  private final CashPositionService cash;
  private final ObjectMapper json;
  @org.springframework.beans.factory.annotation.Autowired private LedgerReviewRepository reviewRecords;
  @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager entityManager;
  @org.springframework.beans.factory.annotation.Autowired private ImportJournal journal;
  @org.springframework.beans.factory.annotation.Autowired private LedgerWorkbook workbooks;
  private final Map<String, Draft> drafts = new HashMap<>();
  @org.springframework.beans.factory.annotation.Autowired(required=false) private com.householdfinance.access.AccessService identityAccess;

  public LedgerService(
      LedgerAccountRepository accounts,
      LedgerEntryRepository entries,
      LedgerAuditRepository audits,
      CashPositionService cash,
      ObjectMapper json) {
    this.accounts = accounts;
    this.entries = entries;
    this.audits = audits;
    this.cash = cash;
    this.json = json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  }

  private LocalDate today() {
    return LocalDate.now(ZoneId.of("Europe/Dublin"));
  }

  private void check(boolean test, String message) {
    if (!test) throw new IllegalArgumentException(message);
  }

  private String text(String value, int max, String name) {
    check(
        value != null && !value.isBlank() && value.strip().length() <= max,
        name + " is required (maximum " + max + " characters)");
    return value.strip();
  }

  static long money(String value) {
    if (value == null || !value.matches("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]{1,2})?"))
      throw new IllegalArgumentException(
          "Use signed EUR amounts with at most two decimal places; no commas, symbols or exponent");
    try {
      long amount =
          new BigDecimal(value)
              .movePointRight(2)
              .setScale(0, RoundingMode.UNNECESSARY)
              .longValueExact();
      if (amount < -1_000_000_000_000L || amount > 1_000_000_000_000L)
        throw new ArithmeticException();
      return amount;
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("Amount exceeds supported range");
    }
  }

  private long sum(long a, long b) {
    long n = Math.addExact(a, b);
    check(
        n >= -9_007_199_254_740_991L && n <= 9_007_199_254_740_991L,
        "Ledger total exceeds supported range");
    return n;
  }

  private LedgerAccount account(String id) {
    return accounts
        .findById(id)
        .filter(a -> AccessContext.reads(a.ownerId,a.shared))
        .orElseThrow(() -> new IllegalArgumentException("Unknown ledger account"));
  }

  /** Lock referenced accounts while a saved plan is written, serialising it with safe account removal. */
  @Transactional
  public void lockAccountReferences(Collection<String> ids) {
    AccessContext.requireEdit();
    if (ids == null) return;
    ids.stream().filter(Objects::nonNull).filter(id -> !id.isBlank()).distinct().sorted().forEach(id -> {
      var locked = accounts.findByIdForUpdate(id)
          .filter(a -> AccessContext.owns(a.ownerId))
          .orElseThrow(() -> new IllegalArgumentException("A saved plan references an unavailable account"));
      entityManager.refresh(locked);
    });
  }

  private boolean containsAccountId(JsonNode value, String id) {
    if (value == null || value.isNull()) return false;
    if (value.isTextual()) return value.textValue().equals(id);
    if (value.isArray()) {
      for (JsonNode child : value) if (containsAccountId(child, id)) return true;
    } else if (value.isObject()) {
      var fields = value.fields();
      while (fields.hasNext()) if (containsAccountId(fields.next().getValue(), id)) return true;
    }
    return false;
  }

  private boolean savedPlansReference(String id) {
    for (var record : reviewRecords.findAll()) {
      if (!AccessContext.owns(record.ownerId) || !Set.of("COMMITMENTS", "DEBTS", "GOALS").contains(record.kind)) continue;
      try {
        if (containsAccountId(json.readTree(record.payload), id)) return true;
      } catch (Exception e) {
        throw new IllegalStateException("Cannot verify saved-plan account references", e);
      }
    }
    for (var event : audits.findAll()) {
      if (!AccessContext.userId().equals(event.actorId)
          || !Set.of("COMMITMENT_CHANGE", "DEBT_CHANGE", "GOAL_CHANGE").contains(event.action)) continue;
      try {
        if (containsAccountId(json.readTree(event.beforeJson), id)
            || containsAccountId(json.readTree(event.afterJson), id)) return true;
      } catch (Exception e) {
        throw new IllegalStateException("Cannot verify saved-plan audit references", e);
      }
    }
    return false;
  }

  private void revision(LedgerAccount a, Long revision) {
    AccessContext.requireEdit();
    var locked = accounts.findByIdForUpdate(a.id)
        .filter(account -> AccessContext.owns(account.ownerId))
        .orElseThrow(() -> new IllegalArgumentException("Only the account owner may change this account"));
    entityManager.refresh(locked);
    check(revision != null && locked.revision == revision, "Account changed; reload and review again");
  }

  private void unprotected(LedgerAccount a, LocalDate date) {
    check(a.reconciledDate == null || date.isAfter(a.reconciledDate),
        "Activity is protected through the statement date; reopen reconciliation with a reason first");
  }

  private Row normalize(Row r, LedgerAccount a) {
    return normalize(r, a, false);
  }

  private Row normalize(Row r, LedgerAccount a, boolean correction) {
    check(r != null, "Complete activity row required");
    String ref = text(r.reference(), 100, "Reference");
    String label = text(r.description(), 160, "Description");
    check(
        r.date() != null && !r.date().isBefore(a.openingDate) && !r.date().isAfter(today()),
        "Activity date must be on/after opening date and no later than today");
    long amount = money(r.amountEuro());
    check(amount != 0, "Activity amount must not be zero");
    check(
        (correction ? Set.of("BOOKED", "PENDING", "VOID") : Set.of("BOOKED", "PENDING"))
            .contains(Objects.toString(r.status(), "")),
        "Status must be BOOKED or PENDING");
    check(
        Set.of("ACTIVITY", "TRANSFER").contains(Objects.toString(r.kind(), "")),
        "Kind must be ACTIVITY or TRANSFER");
    return new Row(
        ref, r.date(), label, BigDecimal.valueOf(amount, 2).toPlainString(), r.status(), r.kind());
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalStateException("Cannot record ledger evidence", e);
    }
  }

  private String hash(Object value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(encode(value).getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private LedgerAudit audit(
      String account, String action, String source, Object before, Object after) {
    var event = new LedgerAudit();
    event.id = UUID.randomUUID().toString();
    event.accountId = account;
    event.action = action;
    event.source = source;
    event.recordedAt = Instant.now();
    event.beforeJson = encode(before);
    event.afterJson = encode(after);
    return audits.save(event);
  }

  @Transactional
  public AccountView create(AccountInput input) {
    AccessContext.requireEdit();
    check(input != null, "Account required");
    check(accounts.findAll().stream().filter(a -> AccessContext.owns(a.ownerId)).count() < com.householdfinance.access.HouseholdLimits.ACCOUNTS_PER_USER, "Use at most 30 owned ledger accounts");
    var a = new LedgerAccount();
    a.id = UUID.randomUUID().toString();
    a.name = text(input.name(), 80, "Account name");
    check(
        Set.of("CASH", "DEBT").contains(Objects.toString(input.kind(), "")),
        "Account kind must be CASH or DEBT");
    a.kind = input.kind();
    check(
        input.openingDate() != null && !input.openingDate().isAfter(today()),
        "Opening date must be today or earlier");
    a.openingDate = input.openingDate();
    a.openingMinor = money(input.openingEuro());
    a.source = text(input.source(), 200, "Opening evidence");
    accounts.saveAndFlush(a);
    audit(a.id, "OPEN", a.source, null, input);
    return view(a, today());
  }

  @Transactional
  public AccountView correctOpening(String id, OpeningCorrection input) {
    var a = account(id);
    check(input != null, "Opening balance correction required");
    revision(a, input.revision());
    check(entries.countByAccountId(id) == 0, "Opening balance is locked after activity; reconcile to a current statement instead");
    check(a.reconciledDate == null && a.reconciledRevision == null && a.reconciledBalance == null,
        "Reopen and resolve reconciliation before changing the opening balance");
    check(!a.shared && a.sandboxIdentity == null, "Unshare and unlink the account before changing its opening balance");
    check(!cash.referencesLedgerAccount(id), "Published positions already reference this account");
    check(input.openingDate() != null && !input.openingDate().isAfter(today()), "Opening date must be today or earlier");
    long amount = money(input.openingEuro());
    String source = text(input.source(), 200, "Correction source");
    var before = Map.of("openingDate", a.openingDate, "openingMinor", a.openingMinor, "source", a.source);
    a.openingDate = input.openingDate();
    a.openingMinor = amount;
    a.source = source;
    a.revision++;
    accounts.saveAndFlush(a);
    audit(id, "OPENING_CORRECTION", source, before,
        Map.of("openingDate", a.openingDate, "openingMinor", a.openingMinor, "source", a.source));
    return view(a, today());
  }

  @Transactional
  public void removeUnusedAccount(String id, RemoveUnusedAccount input) {
    var a = account(id);
    check(input != null, "Removal confirmation required");
    revision(a, input.revision());
    String reason = text(input.reason(), 200, "Removal reason");
    check(!a.shared, "Stop sharing this account before removing it");
    check(a.sandboxIdentity == null, "Unlink this account before removing it");
    check(
        a.reconciledDate == null
            && a.reconciledRevision == null
            && a.reconciledBalance == null
            && a.reconciledSource == null,
        "Accounts with reconciliation history cannot be removed");
    check(entries.countByAccountId(id) == 0, "Accounts with activity history cannot be removed");
    check(!cash.referencesLedgerAccount(id), "Accounts used in a published position cannot be removed");
    check(!savedPlansReference(id), "A saved plan or its history refers to this account");
    var history = audits.findByAccountIdOrderByRecordedAtDesc(id);
    check(
        !history.isEmpty()
            && history.stream().allMatch(e -> Set.of("OPEN", "OPENING_CORRECTION", "RENAME").contains(e.action)),
        "Accounts with other audit history cannot be removed");

    String name = a.name;
    String kind = a.kind;
    accounts.delete(a);
    accounts.flush();
    audit(id, "ACCOUNT_REMOVED", reason, Map.of("name", name, "kind", kind), Map.of("removed", true));
  }

  @Transactional
  public void bindSandboxIdentity(String id, String identity) {
    AccessContext.requireEdit();
    check(identity != null && identity.matches("[0-9a-f]{64}"), "Invalid sandbox account identity");
    var a = account(id);
    check(AccessContext.owns(a.ownerId), "Bank linking requires the account owner");
    check(
        a.sandboxIdentity == null || a.sandboxIdentity.equals(identity),
        "This ledger is already linked to a different sandbox account");
    check(
        accounts.findAll().stream()
            .noneMatch(other -> !other.id.equals(id) && identity.equals(other.sandboxIdentity)),
        "This sandbox account is already mapped to another ledger; reuse that ledger");
    if (a.sandboxIdentity == null) {
      a.sandboxIdentity = identity;
      accounts.saveAndFlush(a);
    }
  }

  @Transactional
  public synchronized Preview sandboxPreview(String id, String identity, PreviewInput input) {
    bindSandboxIdentity(id, identity);
    return prepare(id, input, true);
  }

  private Row row(LedgerEntry e) {
    return new Row(
        e.reference,
        e.date,
        e.description,
        BigDecimal.valueOf(e.amountMinor, 2).toPlainString(),
        e.status,
        e.kind);
  }

  private String disposition(Row row, LedgerEntry old) {
    if (old == null) return "NEW";
    if (row.equals(row(old))) return "DUPLICATE";
    if (old.status.equals("PENDING") && row.status().equals("BOOKED")) return "SETTLE_PENDING";
    return "CONFLICT";
  }

  private boolean overlap(Row row, List<LedgerEntry> existing, List<Row> incoming) {
    long amount = money(row.amountEuro());
    return existing.stream()
            .anyMatch(
                e ->
                    !e.status.equals("VOID")
                        && !e.reference.equals(row.reference())
                        && e.date.equals(row.date())
                        && e.amountMinor == amount)
        || incoming.stream()
            .anyMatch(
                r ->
                    !r.reference().equals(row.reference())
                        && r.date().equals(row.date())
                        && money(r.amountEuro()) == amount);
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
  public synchronized void expirePreviews() {
    purge();
  }

  private void purge() {
    var now = journal.now();
    drafts.values().removeIf(d -> {
      if (d.expires.isAfter(now)) return false;
      Arrays.fill(d.bytes, (byte)0);
      return true;
    });
  }

  public record Recheck(List<Row> rows) {}
  public record Comparison(String reference, boolean possibleOverlap, List<Row> matches) {}
  private record Evidence(Row source, Row current) {}

  /** An edited booking and its original bank facts are evidence for the same payment. */
  private Map<LocalDate,List<Evidence>> evidence(List<LedgerEntry> existing, List<ImportJournal.View> history) {
    var byDate = new HashMap<LocalDate,List<Evidence>>();
    var current = new HashMap<String,Row>();
    for (var entry : existing) {
      if (entry.status.equals("VOID")) continue;
      Row saved = row(entry);
      current.put(entry.id, saved);
      byDate.computeIfAbsent(saved.date(), k -> new ArrayList<>()).add(new Evidence(saved,saved));
    }
    for (var batch : history) {
      if (batch.reversed()) continue;
      for (var line : batch.receipt().rows()) {
        var saved = current.get(line.entryId());
        var original = line.normalized();
        if (saved != null && !original.equals(saved))
          byDate.computeIfAbsent(original.date(), k -> new ArrayList<>()).add(new Evidence(original,saved));
      }
    }
    return byDate;
  }

  private Comparison compare(Row r, Map<LocalDate,List<Evidence>> index, Collection<Row> candidates) {
    var matches = index.getOrDefault(r.date(), List.of()).stream()
        .filter(e -> !e.current.reference().equals(r.reference())
            && (e.source.amountEuro().equals(r.amountEuro())
                || e.source.description().equalsIgnoreCase(r.description())))
        .map(Evidence::current).distinct().limit(3).toList();
    boolean similar = !matches.isEmpty() || candidates.stream().anyMatch(other ->
        !other.reference().equals(r.reference()) && other.date().equals(r.date())
            && other.amountEuro().equals(r.amountEuro()));
    return new Comparison(r.reference(), similar, matches);
  }

  @Transactional(readOnly = true)
  public synchronized List<Comparison> recheck(String id, String key, Recheck input) {
    purge();
    var account = importAccount(id);
    var draft = drafts.get(key);
    check(draft != null && draft.account.equals(id) && draft.result == null && account.revision == draft.revision,
        "Expired or changed source. Preview again.");
    check(input.rows() != null && !input.rows().isEmpty() && input.rows().size() <= 500,
        "Check 1–500 activity rows");
    var rows = input.rows().stream().map(r -> normalize(r,account)).toList();
    var index = evidence(entries.findByAccountIdOrderByDateAscReferenceAsc(id),journal.list(id));
    return rows.stream().map(r -> {
      check(draft.rows.containsKey(r.reference()), "Use only previewed references");
      var result = compare(r,index,rows);
      return new Comparison(r.reference(),result.possibleOverlap() || draft.overlaps.contains(r.reference()),
          result.matches());
    }).toList();
  }

  private LedgerAccount importAccount(String id) {
    AccessContext.requireEdit();
    var a = account(id);
    check(AccessContext.owns(a.ownerId), "Only the account owner can review imports");
    return a;
  }

  @Transactional(readOnly = true)
  public synchronized Preview preview(String id, PreviewInput input) {
    return prepare(id, input, false);
  }

  private Preview prepare(String id, PreviewInput input, boolean provider) {
    var a = importAccount(id);
    check(input != null, "Import required");
    String source = text(input.source(), 200, "Import source");
    boolean workbook = input.mapping() != null;
    String filename = input.filename();
    if (filename != null) {
      filename = text(filename, 200, "Filename");
      check(!filename.matches("(?s).*[\\\\/\\p{Cntrl}].*") && filename.toLowerCase(Locale.ROOT)
          .endsWith(workbook ? ".xlsx" : ".csv"), "Use a simple CSV or XLSX filename");
    }
    purge();
    check(drafts.size() < 32, "Too many active previews. Wait ten minutes for expiry");
    var d = new Draft();
    LedgerCsv.ParsedStatement parsed;
    LedgerWorkbook.Layout layout = null;
    if (workbook) {
      check(input.csv() == null && filename != null, "Choose one XLSX file");
      d.bytes = workbooks.decode(input.workbook());
      var result = workbooks.parse(d.bytes, input.mapping());
      parsed = result.statement();
      layout = result.layout();
    } else {
      check(input.workbook() == null, "Choose a versioned workbook mapping");
      parsed = LedgerCsv.parseStatement(input.csv());
      d.bytes = input.csv().getBytes(StandardCharsets.UTF_8);
    }
    d.provider = provider;
    d.account = id;
    d.source = source;
    d.revision = a.revision;
    d.expires = journal.now().plus(ImportJournal.WINDOW);
    d.origin = new ImportJournal.Source(filename, parsed.profile(), parsed.digest(),
        parsed.accountHash(), input.mapping(), layout);
    journal.checkMapping(id, d.origin);
    var importedLines = new HashSet<Integer>();
    var history = journal.list(id);
    for (var batch : history) {
      var prior = batch.receipt().source();
      if (!batch.reversed() && prior.digest().equals(parsed.digest()) && prior.sheet() == d.origin.sheet())
        batch.receipt().rows().forEach(r -> importedLines.add(r.line()));
    }
    var issues = new ArrayList<>(parsed.issues());
    var counts = new HashMap<String,Integer>();
    for (var record : parsed.records()) counts.merge(record.row().reference().strip(), 1, Integer::sum);
    for (var record : parsed.records()) {
      try {
        var row = normalize(record.row(), a);
        check(counts.get(row.reference()) == 1, "Repeated reference in this source. Give distinct entries unique references.");
        check(record.originalDate().length() <= 80 && record.originalDescription().length() <= 500,
            "Source date or description is too long");
        d.rows.put(row.reference(), new LedgerCsv.SourceRow(record.line(), record.originalDate(),
            record.originalDescription(), record.balance(), row));
      } catch (IllegalArgumentException ex) {
        issues.add(new LedgerCsv.Issue(record.line(), ex.getMessage()));
      }
    }
    if (d.rows.isEmpty())
      throw new IllegalArgumentException(issues.isEmpty() ? "No transaction rows in this selection"
          : "No valid activity. Row " + issues.getFirst().line() + " — " + issues.getFirst().problem());
    check(!provider || issues.isEmpty(), "Bank feed validation failed. No activity imported.");
    var existing = entries.findByAccountIdOrderByDateAscReferenceAsc(id);
    var byReference = new HashMap<String, LedgerEntry>();
    var index = evidence(existing, history);
    for (var e : existing) byReference.put(e.reference,e);
    var candidates = d.rows.values().stream().map(LedgerCsv.SourceRow::row).toList();
    var proposals = new ArrayList<Proposal>();
    long total = 0;
    for (var record : d.rows.values()) {
      Row r = record.row();
      long amount = money(r.amountEuro());
      var old = byReference.get(r.reference());
      String type = disposition(r, old);
      if (importedLines.contains(record.line())) type = "DUPLICATE";
      else if (workbook && old != null && !type.equals("DUPLICATE")) type = "CONFLICT";
      else if (!type.equals("DUPLICATE") && !type.equals("CONFLICT") && a.reconciledDate != null
          && (!r.date().isAfter(a.reconciledDate) || old != null && !old.date.isAfter(a.reconciledDate)))
        type = "PROTECTED";
      var comparison = compare(r,index,candidates);
      boolean similar = comparison.possibleOverlap();
      var matches = old == null ? comparison.matches() : List.of(row(old));
      if ("CONFLICT".equals(type) || "PROTECTED".equals(type)) d.blocked.add(r.reference());
      if ("DUPLICATE".equals(type)) d.duplicates.add(r.reference());
      // Stable source references retain the existing explicit batch acknowledgement.
      // An AIB occurrence is only a file position, so it needs a separate choice.
      if (similar && parsed.format().equals("AIB")) d.overlaps.add(r.reference());
      proposals.add(new Proposal(r, type, similar, record.line(), record.originalDate(),
          record.originalDescription(), record.balance(), matches));
      total = sum(total, amount);
    }
    String key = UUID.randomUUID().toString();
    drafts.put(key, d);
    return new Preview(key, a.revision, d.expires, proposals,
        issues.isEmpty() ? parsed.statementDate() : null,
        issues.isEmpty() ? parsed.statementBalanceEuro() : null,
        parsed.statementBalanceAmbiguous() || !issues.isEmpty() && parsed.format().equals("AIB"),
        parsed.format(), parsed.profile(), parsed.digest(), parsed.maskedAccount(), layout,
        issues, total, !importedLines.isEmpty(), !provider);
  }

  private LedgerEntry put(LedgerAccount a, Row row, String source, LedgerEntry old) {
    LedgerEntry e = old == null ? new LedgerEntry() : old;
    if (old == null) {
      e.id = UUID.randomUUID().toString();
      e.accountId = a.id;
    }
    e.reference = row.reference();
    e.date = row.date();
    e.description = row.description();
    e.amountMinor = money(row.amountEuro());
    e.status = row.status();
    e.kind = row.kind();
    e.source = source;
    e.reviewState = "PROVISIONAL";
    return entries.save(e);
  }

  @Transactional
  public synchronized Imported approve(String id, String key, Approval input) {
    purge();
    Draft d = drafts.get(key);
    check(
        d != null && d.account.equals(id),
        "Preview expired or belongs to another account; preview again");
    check(
        input != null && Boolean.TRUE.equals(input.acknowledgedOverlap()),
        "Review source facts and possible overlaps explicitly");
    var a = importAccount(id);
    if (d.origin.mapping() != null) workbooks.requireEnabled();
    check(d.origin.accountHash() == null || Boolean.TRUE.equals(input.confirmMapping()),
        "Confirm the masked posted account matches the destination");
    check(!d.provider || input.retainPassword() == null, "Bank connections do not supply a source file");
    String fingerprint = hash(input);
    if (d.result != null) {
      check(
          fingerprint.equals(d.approvalHash),
          "This preview was already approved with different facts");
      check(d.origin.mapping() == null || !journal.reversed(id, key), "Workbook load was undone. Preview again.");
      return d.result;
    }
    revision(a, input.revision());
    journal.checkMapping(id, d.origin);
    check(a.revision == d.revision, "Preview is stale; preview again");
    check(
        input.rows() != null && !input.rows().isEmpty() && input.rows().size() <= 500,
        "Select 1–500 reviewed rows");
    Set<String> selected = new HashSet<>();
    int added = 0, duplicates = 0, settled = 0;
    var accepted = new ArrayList<ImportJournal.Accepted>();
    var existing = entries.findByAccountIdOrderByDateAscReferenceAsc(id);
    check(existing.size() + input.rows().size() <= 50_000, "Account activity limit reached");
    var finalRows = input.rows().stream().map(r -> normalize(r,a)).toList();
    boolean bankFile = d.origin.profile().startsWith("AIB_");
    var index = bankFile ? evidence(existing,journal.list(id)) : null;
    for (Row r : finalRows) {
      check(
          selected.add(r.reference())
              && d.rows.containsKey(r.reference()),
          "Keep unique references from this preview");
      var origin = d.rows.get(r.reference());
      check(!d.blocked.contains(r.reference()), "Exclude conflicts and protected rows");
      if (d.duplicates.contains(r.reference())) {
        check(r.equals(origin.row()), "An imported source row cannot be changed here");
        duplicates++;
        continue;
      }
      if (bankFile && (d.overlaps.contains(r.reference()) || compare(r,index,finalRows).possibleOverlap()))
        check(input.separateReferences() != null && input.separateReferences().contains(r.reference()),
            "Check edited activity and confirm each separate payment before including it");
      var old = entries.findByAccountIdAndReference(id, r.reference()).orElse(null);
      String type = disposition(r, old);
      if (d.origin.mapping() != null) {
        check(r.equals(origin.row()), "Correct worksheet facts in the source and preview again");
      }
      check(
          !type.equals("CONFLICT"),
          "A booked reference has different facts; exclude it and use explicit correction");
      if (type.equals("DUPLICATE")) {
        duplicates++;
        continue;
      }
      unprotected(a, r.date());
      if (old != null) unprotected(a, old.date);
      if (type.equals("SETTLE_PENDING")) {
        check(d.origin.mapping() == null && origin.row().status().equals("BOOKED")
                && old.allocations.isEmpty() && old.linkedEntryId == null,
            "Resolve pending activity separately before replacing these facts");
        settled++;
      }
      else added++;
      var before = old == null ? null : Map.of("row", row(old), "review", json.valueToTree(old));
      var saved = put(a, r, d.source, old);
      accepted.add(new ImportJournal.Accepted(origin.line(), origin.originalDate(), origin.originalDescription(),
          origin.balance(), origin.row(), saved.id, r));
      audit(id, old == null ? "IMPORT" : "SETTLE_PENDING", d.source,
          before, Map.of("row", r, "review", json.valueToTree(saved)));
    }
    if (added + settled > 0) {
      a.revision++;
      accounts.saveAndFlush(a);
      view(a, today());
    }
    if (!accepted.isEmpty()) {
      var now = journal.now();
      journal.save(new ImportJournal.Receipt(key, id, d.source, d.origin, now, a.revision, accepted,
          d.origin.mapping() == null ? null : now.plus(ImportJournal.WINDOW)), d.bytes, input.retainPassword());
      audit(id, "REVIEW_IMPORT", d.source, null, Map.of("batch", key, "accepted", accepted.size()));
    } else check(input.retainPassword() == null, "Select new activity to retain the source");
    var result = new Imported(added, duplicates, settled, a.revision);
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                synchronized (LedgerService.this) {
                  Arrays.fill(d.bytes, (byte)0);
                  d.approvalHash = fingerprint;
                  d.result = result;
                }
              }
            });
    return result;
  }

  @Transactional
  public AccountView manual(String id, Manual input) {
    check(
        input != null && Boolean.TRUE.equals(input.acknowledgedOverlap()),
        "Review the manual entry and check existing activity for duplicates");
    var a = account(id);
    revision(a, input.revision());
    Row r = normalize(input.row(), a);
    String source = text(input.source(), 200, "Source");
    var old = entries.findByAccountIdAndReference(id, r.reference()).orElse(null);
    if (old != null) {
      check(row(old).equals(r), "Reference already exists with different facts; use correction");
      return view(a, today());
    }
    check(
        entries.findByAccountIdOrderByDateAscReferenceAsc(id).size() < 50_000,
        "Account activity limit reached");
    unprotected(a, r.date());
    put(a, r, source, null);
    a.revision++;
    accounts.saveAndFlush(a);
    audit(id, "MANUAL", source, null, r);
    return view(a, today());
  }

  @Transactional
  public AccountView correct(String id, String entryId, Correction input) {
    check(input != null, "Correction required");
    var a = account(id);
    revision(a, input.revision());
    var e =
        entries
            .findById(entryId)
            .orElseThrow(() -> new IllegalArgumentException("Unknown activity"));
    check(e.accountId.equals(id), "Activity belongs to another account");
    check(!e.kind.equals("ADJUSTMENT"), "Correct adjustments with a new sourced reconciliation");
    check(e.linkedEntryId == null && entries.findAll().stream().noneMatch(other -> e.id.equals(other.linkedEntryId)),
        "Unlink related activity with a reason before correcting its facts");
    check(e.allocations.isEmpty(), "Clear the category split before changing bank activity");
    unprotected(a, e.date);
    Row r = normalize(input.row(), a, true);
    unprotected(a, r.date());
    check(r.reference().equals(e.reference), "Stable references cannot be changed");
    String reason = text(input.reason(), 200, "Correction reason/source");
    var before = Map.of("row", row(e), "review", json.valueToTree(e));
    put(a, r, reason, e);
    e.reviewState = "PROVISIONAL";
    audit(id, "CORRECTION", reason, before, Map.of("row", r, "review", json.valueToTree(e)));
    a.revision++;
    accounts.saveAndFlush(a);
    return view(a, today());
  }

  public static boolean isTransferRelationship(LedgerEntry e) {
    return Set.of("TRANSFER", "CARD_SETTLEMENT").contains(Objects.toString(e.linkType, ""));
  }

  static boolean needsTransferCounterpart(LedgerEntry entry) {
    return entry.kind.equals("TRANSFER") && entry.linkedEntryId == null;
  }

  static boolean isReversalRelationship(LedgerEntry e) {
    return Set.of("REFUND", "REVERSAL").contains(Objects.toString(e.linkType, ""));
  }

  public static long spendingContribution(LedgerEntry e) {
    if (!e.status.equals("BOOKED") || isTransferRelationship(e)) return 0;
    if (isReversalRelationship(e)) return e.amountMinor > 0 ? -e.amountMinor : 0;
    return e.kind.equals("ACTIVITY") ? Math.max(0, -e.amountMinor) : 0;
  }

  static String reviewedFlowCategory(LedgerEntry entry, Map<String, LedgerEntry> visibleSources) {
    if (!isReversalRelationship(entry)) return entry.categoryId;
    var original = entry.linkedEntryId == null ? null : visibleSources.get(entry.linkedEntryId);
    return original == null || !original.reviewState.equals("CONFIRMED") ? null : original.categoryId;
  }

  public static long incomeContribution(LedgerEntry e) {
    if (!e.status.equals("BOOKED") || isTransferRelationship(e)) return 0;
    if (isReversalRelationship(e)) return Math.min(0, e.amountMinor);
    return e.kind.equals("ACTIVITY") ? Math.max(0, e.amountMinor) : 0;
  }

  private AccountView view(LedgerAccount a, LocalDate asOf) {
    long balance = a.openingMinor, pending = 0, pendingDebit = 0, income = 0, spent = 0;
    int count = 0, pendingCount = 0;
    List<String> warnings = new ArrayList<>();
    for (var e : entries.findByAccountIdOrderByDateAscReferenceAsc(a.id)) {
      if (e.date.isAfter(asOf)) continue;
      count++;
      if (e.status.equals("VOID")) continue;
      if (e.status.equals("PENDING")) {
        pending = sum(pending, e.amountMinor);
        pendingCount++;
        if (e.amountMinor < 0) pendingDebit = sum(pendingDebit, -e.amountMinor);
        continue;
      }
      balance = sum(balance, e.amountMinor);
      income = sum(income, incomeContribution(e));
      spent = sum(spent, spendingContribution(e));
    }
    boolean reconciled =
        asOf.equals(a.reconciledDate)
            && Objects.equals(a.reconciledRevision, a.revision)
            && Objects.equals(a.reconciledBalance, balance);
    if (!reconciled) warnings.add("Not reconciled for this date/revision");
    if (pendingCount != 0) warnings.add("Pending activity is excluded from the booked balance");
    if (asOf.isBefore(today().minusDays(30)))
      warnings.add("Position date is more than 30 days old");
    return new AccountView(
        a.id,
        a.name,
        a.kind,
        a.openingDate,
        a.openingMinor,
        a.source,
        a.revision,
        balance,
        pending,
        pendingDebit,
        pendingCount,
        income,
        spent,
        a.reconciledDate,
        a.reconciledSource,
        reconciled,
        count,
        List.copyOf(warnings),a.shared,AccessContext.owns(a.ownerId));
  }

  @Transactional(readOnly = true)
  public Position position(LocalDate asOf) {
    return position(asOf,false,false);
  }
  @Transactional(readOnly=true)
  public Position sharedPosition(LocalDate asOf){return position(asOf,true,false);}
  @Transactional(readOnly=true)
  public Position ownedPosition(LocalDate asOf){return position(asOf,false,true);}
  private Position position(LocalDate asOf,boolean sharedOnly,boolean ownedOnly){
    AccessContext.requireRead();
    check(asOf != null && !asOf.isAfter(today()), "Position date must be today or earlier");
    List<AccountView> rows = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    long cashTotal = 0, debt = 0, income = 0, spent = 0, pendingDebits = 0;
    if (asOf.isBefore(today().minusDays(30)))
      warnings.add("Historical position: more than 30 days old; not current spending evidence");
    for (var a : accounts.findAll().stream().filter(a -> AccessContext.reads(a.ownerId,a.shared)&&(!sharedOnly||a.shared)&&(!ownedOnly||AccessContext.owns(a.ownerId))).sorted(Comparator.comparing(a -> a.name)).toList()) {
      if (a.openingDate.isAfter(asOf)) {
        warnings.add(a.name + " opened after this date and is excluded");
        continue;
      }
      var v = view(a, asOf);
      rows.add(v);
      if (a.kind.equals("CASH")) {
        cashTotal = sum(cashTotal, v.bookedMinor());
        pendingDebits = sum(pendingDebits, v.pendingDebitMinor());
      } else debt = sum(debt, v.bookedMinor());
      income = sum(income, v.incomeMinor());
      spent = sum(spent, v.spendingMinor());
      if (!v.reconciled()) warnings.add(a.name + ": balance is not reconciled");
    }
    return new Position(
        asOf,
        List.copyOf(rows),
        cashTotal,
        debt,
        sum(cashTotal, debt),
        pendingDebits,
        income,
        spent,
        List.copyOf(warnings));
  }

  @Transactional(readOnly = true)
  public List<LedgerEntry> activity(String id) {
    var a = account(id);
    var list = entries.findByAccountIdOrderByDateAscReferenceAsc(id);
    Collections.reverse(list);
    if (!AccessContext.owns(a.ownerId)) {
      // Relationship identifiers can point to an owner's private counterpart.
      return list.stream().limit(500).map(e -> {
        var safe = new LedgerEntry(); safe.id=e.id; safe.accountId=e.accountId;
        safe.reference=e.reference; safe.date=e.date; safe.description=e.description;
        safe.amountMinor=e.amountMinor; safe.status=e.status;
        safe.kind=e.linkedEntryId==null?e.kind:"TRANSFER"; safe.source=e.source;
        safe.reviewState=e.reviewState; return safe;
      }).toList();
    }
    return list.stream().limit(500).toList();
  }

  @Transactional(readOnly = true)
  public List<LedgerAudit> history(String id) {
    AccessContext.requireRead();
    if(id.equals("HOUSEHOLD"))id=AccessContext.publicationId();else {
      var a=account(id);
      if (!AccessContext.owns(a.ownerId)) return List.of();
    }
    return audits.findByAccountIdOrderByRecordedAtDesc(id).stream()
        .filter(e -> !e.action.startsWith("PUBLISH") || (e.source.startsWith("Snapshot ") && cash.byId(e.source.substring(9)).isPresent()))
        .toList();
  }
  @Transactional(readOnly=true)
  public boolean sourcesVisible(Set<String> ids){AccessContext.requireRead();return ids.stream().allMatch(id -> accounts.findById(id).filter(a -> AccessContext.reads(a.ownerId,a.shared)).isPresent());}

  @Transactional
  public Reconciliation reconcile(String id, LocalDate asOf, Reconcile input) {
    check(
        input != null && input.commit() != null && input.acceptAdjustment() != null,
        "Explicit reconciliation/adjustment choices required");
    var a = account(id);
    revision(a, input.revision());
    check(
        asOf != null && !asOf.isBefore(a.openingDate) && !asOf.isAfter(today()),
        "Reconciliation date must lie between opening date and today");
    String source = text(input.source(), 200, "Statement source");
    check(a.reconciledDate == null || !asOf.isBefore(a.reconciledDate),
        "Reopen the existing reconciliation before moving its protected date backwards");
    long expected = view(a, asOf).bookedMinor(),
        statement = money(input.statementEuro()),
        difference = sum(statement, -expected);
    if (!input.commit()) return new Reconciliation(expected, statement, difference, false);
    var before = json.valueToTree(a);
    check(difference == 0 || a.reconciledDate == null || asOf.isAfter(a.reconciledDate),
        "Reopen reconciliation before adjusting a protected statement date");
    check(
        difference == 0 || input.acceptAdjustment(),
        "Resolve the difference or explicitly record an adjustment");
    if (difference != 0) {
      var e = new LedgerEntry();
      e.id = UUID.randomUUID().toString();
      e.accountId = id;
      e.reference = "adjustment-" + e.id;
      e.date = asOf;
      e.description = "Explicit reconciliation adjustment";
      e.amountMinor = difference;
      e.status = "BOOKED";
      e.kind = "ADJUSTMENT";
      e.reviewState = "CONFIRMED";
      e.source = source;
      entries.saveAndFlush(e);
      a.revision++;
    }
    a.reconciledDate = asOf;
    a.reconciledBalance = statement;
    a.reconciledRevision = a.revision;
    a.reconciledSource = source;
    accounts.saveAndFlush(a);
    audit(
        id,
        "RECONCILE",
        source,
        Map.of("expectedMinor", expected, "account", before),
        Map.of("throughDate", asOf, "result", new Reconciliation(expected, statement, difference, true),
            "account", json.valueToTree(a)));
    return new Reconciliation(expected, statement, difference, true);
  }

  @Transactional
  public CashPositionService.Snapshot publish(Publish input) {
    AccessContext.requireEdit();
    check(
        input != null && Boolean.TRUE.equals(input.acknowledged()),
        "Confirm reconciled cash and check manual commitments against pending debits");
    try {
      UUID.fromString(input.requestId());
    } catch (Exception e) {
      throw new IllegalArgumentException("Publication request ID required");
    }
    String fingerprint = hash(input);
    var previous = audits.findById(input.requestId()).orElse(null);
    if (previous != null) {
      check(
          previous.action.equals("PUBLISH") && AccessContext.owns(previous.actorId) && previous.beforeJson.equals(fingerprint),
          "Publication request already used with other facts");
      return cash.byId(previous.afterJson)
          .orElseThrow(() -> new IllegalArgumentException("Published cash record unavailable"));
    }
    Position p = position(input.asOf());
    lockAccountReferences(p.accounts().stream()
        .filter(a -> a.owned() && a.kind().equals("CASH"))
        .map(AccountView::id).toList());
    p = position(input.asOf());
    check(
        input.revisions() != null && input.revisions().size() == p.accounts().size(),
        "Review all account revisions again");
    List<CashPositionService.Line> balances = new ArrayList<>(), commitments = new ArrayList<>();
    List<Map<String, Object>> provenance = new ArrayList<>();
    for (var a : p.accounts()) {
      check(
          Objects.equals(input.revisions().get(a.id()), a.revision()),
          "Position changed; reload before publishing");
      if (!a.kind().equals("CASH")) continue;
      check(a.reconciled(), "Reconcile every cash account for this date before publishing");
      balances.add(new CashPositionService.Line(a.name(), a.bookedMinor()));
      long pendingDebit = 0;
      for (var e : entries.findByAccountIdOrderByDateAscReferenceAsc(a.id))
        if (!e.date.isAfter(p.asOf()) && e.status.equals("PENDING") && e.amountMinor < 0)
          pendingDebit = sum(pendingDebit, -e.amountMinor);
      if (pendingDebit > 0)
        commitments.add(new CashPositionService.Line("Pending debits: " + a.name(), pendingDebit));
      provenance.add(
          Map.of(
              "account",
              a.id(),
              "name",
              a.name(),
              "revision",
              a.revision(),
              "statement",
              a.reconciledSource(),
              "bookedMinor",
              a.bookedMinor(),
              "pendingDebitMinor",
              pendingDebit));
    }
    check(!balances.isEmpty(), "Add and reconcile a cash account first");
    check(
        input.commitments() != null && input.commitments().size() <= 30,
        "Explicit commitment list required");
    for (var c : input.commitments()) {
      check(c != null, "Commitment required");
      long amount = money(c.amountEuro());
      check(amount >= 0, "Commitments must not be negative");
      commitments.add(
          new CashPositionService.Line(text(c.label(), 100, "Commitment label"), amount));
    }
    long reserve = money(input.reserveEuro());
    check(reserve >= 0, "Reserve must not be negative");
    var snapshot =
        cash.saveLedger(
            new CashPositionService.Input(
                p.asOf(),
                "Reviewed ledger " + p.asOf() + "; evidence " + input.requestId(),
                "REVIEWED",
                balances,
                commitments,
                reserve),p.accounts().stream().filter(a -> a.kind().equals("CASH")).map(AccountView::id).collect(java.util.stream.Collectors.toSet()));
    var event = new LedgerAudit();
    event.id = input.requestId();
    event.accountId = AccessContext.publicationId();
    event.action = "PUBLISH";
    event.source = "Snapshot " + snapshot.id();
    event.recordedAt = Instant.now();
    event.beforeJson = fingerprint;
    event.afterJson = snapshot.id();
    audits.save(event);
    audit(AccessContext.publicationId(), "PUBLISH_EVIDENCE", event.source, null, provenance);
    return snapshot;
  }

  public record Rename(Long revision, String name, String reason) {}
  public record Undo(Long revision, String reason) {}

  @Transactional
  public AccountView rename(String id, Rename input) {
    var a = account(id);
    revision(a, input.revision());
    String name = text(input.name(), 80, "Account name");
    String reason = text(input.reason(), 200, "Reason");
    check(!name.equals(a.name) && accounts.findAll().stream().noneMatch(other ->
        !id.equals(other.id) && AccessContext.owns(other.ownerId) && name.equalsIgnoreCase(other.name)),
        "Choose a different, distinct account name");
    audit(id, "RENAME", reason, a.name, name);
    a.name = name;
    a.revision++;
    accounts.saveAndFlush(a);
    return view(a, today());
  }

  @Transactional(readOnly = true)
  public List<ImportJournal.View> imports(String id) {
    importAccount(id);
    return journal.list(id);
  }

  @Transactional
  public ImportJournal.Download original(String id, String key, ImportJournal.Action action) {
    importAccount(id);
    return journal.manage(id, key, action);
  }

  @Transactional
  public AccountView undo(String id, String key, Undo input) {
    var a = importAccount(id);
    revision(a, input.revision());
    var batch = journal.reversible(id, key);
    String reason = text(input.reason(), 200, "Undo reason");
    check(a.revision == batch.revision() && !Objects.equals(a.reconciledRevision, a.revision)
            && audits.findByAccountIdOrderByRecordedAtDesc(id).stream()
                .noneMatch(e -> e.action.equals("RECONCILE") && !e.recordedAt.isBefore(batch.savedAt())),
        "The account was changed or reconciled after import. Use a sourced correction.");
    var inserted = new ArrayList<LedgerEntry>();
    var ids = new HashSet<String>();
    for (var line : batch.rows()) {
      var e = entries.findById(line.entryId()).orElseThrow(() -> new IllegalArgumentException("Activity changed"));
      unprotected(a, e.date);
      check(e.accountId.equals(id) && row(e).equals(line.approved()) && ids.add(e.id)
              && e.reviewState.equals("PROVISIONAL") && e.linkedEntryId == null && e.categoryId == null
              && e.allocations.isEmpty() && e.source.equals(batch.label()),
          "Imported activity has changed. Use a sourced correction.");
      inserted.add(e);
    }
    check(entries.findAll().stream().noneMatch(e -> ids.contains(e.linkedEntryId)), "Unlink related activity first");
    journal.reverse(id, key, ids);
    entries.deleteAll(inserted);
    entries.flush();
    a.revision++;
    accounts.saveAndFlush(a);
    audit(id, "UNDO_WORKBOOK", reason, Map.of("batch",key,"entries",ids), Map.of("revision",a.revision));
    return view(a,today());
  }

  public record Sharing(Long revision,boolean shared) {}
  @Transactional
  public AccountView share(String id,Sharing input){
    check(input!=null,"Explicit sharing choice required");var a=account(id);revision(a,input.revision());
    boolean before=a.shared;a.shared=input.shared();a.revision++;accounts.saveAndFlush(a);
    audit(a.id,"SHARING","Explicit privacy change",before,a.shared);
    if(identityAccess!=null&&before!=a.shared)identityAccess.scopeChanged();
    return view(a,today());
  }
}
