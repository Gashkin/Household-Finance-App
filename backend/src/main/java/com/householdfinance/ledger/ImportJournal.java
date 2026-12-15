package com.householdfinance.ledger;

import com.fasterxml.jackson.databind.*;
import com.householdfinance.access.AccessContext;
import com.householdfinance.service.LedgerWorkbook;
import com.householdfinance.workspace.BackupCrypto;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Private receipts are part of normal workspace recovery. The encrypted attachment never enters history DTOs. */
@Service
public class ImportJournal {
  static final String KIND = "IMPORT_BATCH";
  static final Duration WINDOW = Duration.ofMinutes(10);
  private static final Duration RETENTION = Duration.ofDays(30);

  public record Source(String filename, String profile, String digest, String accountHash,
                       LedgerWorkbook.Mapping mapping, LedgerWorkbook.Layout layout) {
    int sheet() { return mapping == null ? 0 : mapping.sheet(); }
  }
  public record Accepted(int line, String originalDate, String originalDescription,
                         String balance, LedgerService.Row normalized, String entryId, LedgerService.Row approved) {}
  public record Receipt(String id, String accountId, String label, Source source, Instant savedAt,
                        long revision, List<Accepted> rows, Instant undoUntil) {}
  public record View(Receipt receipt, boolean reversed, long version, boolean retained, boolean pinned,
                     Instant expiresAt, Instant lastBackup, long backupCount) {}
  public record Action(Long version, String action, String password) {}
  public record Download(String data) {}
  private static final class Stored {
    public Receipt receipt;
    public boolean reversed, pinned;
    public byte[] encrypted;
    public Instant expiresAt, lastBackup;
    public long backupCount;
    boolean expired(Instant now) {
      return encrypted != null && !pinned && !expiresAt.isAfter(now);
    }
    View view(long version, Instant now) {
      return new View(receipt, reversed, version, encrypted != null && !expired(now), pinned,
          expiresAt, lastBackup, backupCount);
    }
  }

  private final LedgerReviewRepository records;
  private final LedgerAuditRepository audit;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final Clock clock;

  public ImportJournal(LedgerReviewRepository records, LedgerAuditRepository audit, JdbcTemplate jdbc,
                       ObjectMapper json, ObjectProvider<Clock> clock) {
    this.records = records;
    this.audit = audit;
    this.jdbc = jdbc;
    this.json = json;
    this.clock = clock.getIfAvailable(Clock::systemUTC);
  }

  Instant now() { return clock.instant(); }

  private Stored read(LedgerReviewRecord record) {
    try {
      var stored = json.readValue(record.payload, Stored.class);
      if (!record.id.equals(stored.receipt.id)) throw new IllegalArgumentException();
      return stored;
    } catch (Exception e) { throw new IllegalArgumentException("Invalid import receipt"); }
  }

  private void write(LedgerReviewRecord record, Stored value) {
    try { record.payload = json.writeValueAsString(value); }
    catch (Exception e) { throw new IllegalStateException("Cannot save import evidence"); }
    record.revision++;
    records.save(record);
  }

  private void log(Stored value, String action) {
    var event = new LedgerAudit();
    event.id = UUID.randomUUID().toString();
    event.accountId = value.receipt.accountId;
    event.source = "Import " + value.receipt.id;
    event.recordedAt = now();
    event.action = action;
    event.actorId = "ORIGINAL_EXPIRED".equals(action) ? "SYSTEM" : AccessContext.userId();
    event.afterJson = "{}";
    audit.save(event);
  }

  private LedgerReviewRecord owned(String accountId, String id) {
    return records.findById(id).filter(r -> KIND.equals(r.kind) && AccessContext.owns(r.ownerId)
        && accountId.equals(read(r).receipt.accountId))
        .orElseThrow(() -> new IllegalArgumentException("Unknown import"));
  }

  List<View> list(String accountId) {
    return records.findByKind(KIND).stream().filter(r -> AccessContext.owns(r.ownerId))
        .map(r -> read(r).view(r.revision, now())).filter(v -> accountId.equals(v.receipt.accountId))
        .sorted(Comparator.comparing((View v) -> v.receipt.savedAt).reversed()).toList();
  }

  void checkMapping(String accountId, Source source) {
    if (source.accountHash == null) return;
    for (var r : records.findByKind(KIND)) {
      if (!AccessContext.owns(r.ownerId)) continue;
      var existing = read(r).receipt;
      String linked = existing.source.accountHash;
      if (linked != null && accountId.equals(existing.accountId) != linked.equals(source.accountHash))
        throw new IllegalArgumentException("Posted account does not match your saved mapping. Check the destination.");
    }
  }

  void save(Receipt receipt, byte[] bytes, String password) {
    var record = new LedgerReviewRecord();
    record.id = receipt.id;
    record.kind = KIND;
    record.ownerId = AccessContext.userId();
    var value = new Stored();
    value.receipt = receipt;
    if (password != null) {
      if (password.isBlank()) throw new IllegalArgumentException("Use a separate 16–256 character passphrase");
      value.encrypted = BackupCrypto.encrypt(bytes, password);
      value.expiresAt = now().plus(RETENTION);
      log(value, "ORIGINAL_RETAINED");
    }
    write(record, value);
  }

  Download manage(String accountId, String id, Action action) {
    var record = owned(accountId, id);
    var value = read(record);
    if (action.version == null || action.version != record.revision || value.encrypted == null || value.expired(now()))
      throw new IllegalArgumentException("Original changed, expired or deleted. Refresh import history.");
    switch (Objects.toString(action.action, "")) {
      case "DOWNLOAD" -> {
        byte[] bytes = BackupCrypto.decrypt(value.encrypted, action.password);
        try {
          if (!LedgerCsv.digest(bytes).equals(value.receipt.source.digest))
            throw new IllegalArgumentException("Original fingerprint mismatch");
          log(value, "ORIGINAL_ACCESSED");
          return new Download(Base64.getEncoder().encodeToString(bytes));
        } finally { Arrays.fill(bytes, (byte)0); }
      }
      case "PIN" -> {
        if (value.pinned) throw new IllegalArgumentException("Already pinned");
        value.pinned = true;
        log(value, "ORIGINAL_PINNED");
      }
      case "UNPIN" -> {
        if (!value.pinned) throw new IllegalArgumentException("Already unpinned");
        value.pinned = false;
        value.expiresAt = now().plus(RETENTION);
        log(value, "ORIGINAL_UNPINNED");
      }
      case "DELETE" -> {
        value.encrypted = null;
        value.pinned = false;
        log(value, "ORIGINAL_DELETED");
      }
      default -> throw new IllegalArgumentException("Choose a supported original action");
    }
    write(record, value);
    return new Download(null);
  }

  @Scheduled(initialDelay = 60000, fixedDelay = 3600000)
  @Transactional
  public void expire() { maintain(false); }

  /** Charge the largest metadata representation at admission, even before the first export.
   * Also reserve an expiry audit (three UUIDs, timestamp, action and source) without relying
   * on how much space deleting a small attachment might free. Units are snapshot characters.
   */
  public static int reserveCharacters(String payload, String revision, ObjectMapper json) {
    try {
      var node = json.readTree(payload);
      if (!node.hasNonNull("encrypted")) return 0;
      int current = node.path("lastBackup").toString().length()
          + node.path("backupCount").toString().length() + revision.length();
      // 40 covers a quoted ISO instant including extended years and nanos. Longs take up to 19 digits.
      return 256 + Math.max(0, 40 + 19 + 19 - current);
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException("Invalid import receipt");
    }
  }

  /** Record inclusion in an encrypted export, never in the admission guard's capacity probes. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void preparingBackup() {
    AccessContext.requireCustodian();
    maintain(true);
  }

  private void maintain(boolean backup) {
    for (var r : records.findByKind(KIND)) {
      var value = read(r);
      if (value.encrypted == null) continue;
      if (value.expired(now())) {
        value.encrypted = null;
        log(value, "ORIGINAL_EXPIRED");
      } else if (backup) {
        value.lastBackup = now();
        value.backupCount++;
      } else continue;
      write(r, value);
    }
  }

  /** A restored receipt must never grant access to another owner's activity or a fresh undo window. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void validateRestored() {
    var owners = new HashMap<String,String>();
    var entries = new HashMap<String,String>();
    jdbc.query("SELECT id, owner_id FROM ledger_accounts", rs -> {
      owners.put(rs.getString(1), rs.getString(2));
    });
    jdbc.query("SELECT id, account_id FROM ledger_entries", rs -> {
      entries.put(rs.getString(1), rs.getString(2));
    });
    Set<String> seen = new HashSet<>();
    for (var record : records.findByKind(KIND)) {
      var value = read(record);
      var batch = value.receipt;
      try {
        if (record.revision < 1 || !record.ownerId.equals(owners.get(batch.accountId))
            || batch.rows.isEmpty() || batch.rows.size() > 500 || batch.savedAt == null
            || !batch.source.digest.matches("[0-9a-f]{64}")
            || (batch.source.mapping == null) != (batch.undoUntil == null)
            || batch.undoUntil != null && !batch.savedAt.plus(WINDOW).equals(batch.undoUntil)
            || value.encrypted != null && (value.encrypted.length < 53 || value.expiresAt == null)
            || value.pinned && value.encrypted == null)
          throw new IllegalArgumentException();
        for (Accepted line : batch.rows) {
          if (line.line < 2 || line.approved == null || line.normalized == null
              || !line.approved.reference().equals(line.normalized.reference()))
            throw new IllegalArgumentException();
          if (!value.reversed && (!batch.accountId.equals(entries.get(line.entryId))
              || !seen.add(batch.accountId + "/" + batch.source.digest + "/" + batch.source.sheet() + "/" + line.line)))
            throw new IllegalArgumentException();
        }
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("Invalid recovered import ownership or source rows");
      }
    }
  }

  Receipt reversible(String accountId, String id) {
    var value = read(owned(accountId, id));
    if (value.reversed || value.receipt.undoUntil == null || !value.receipt.undoUntil.isAfter(now())
        || value.receipt.source.mapping == null)
      throw new IllegalArgumentException("This workbook load cannot be undone. Use a sourced correction.");
    return value.receipt;
  }

  boolean reversed(String accountId, String id) { return read(owned(accountId, id)).reversed; }

  void reverse(String accountId, String id, Set<String> entries) {
    // These references can change without incrementing the account revision.
    var payloads = jdbc.queryForList("""
        SELECT payload FROM member_records WHERE kind='PURCHASE'
        UNION ALL SELECT payload FROM ledger_review_records WHERE kind <> 'IMPORT_BATCH'
        UNION ALL SELECT payload FROM household_contracts
        """, String.class);
    for (var payload : payloads) {
      try {
        if (references(json.readTree(payload), entries))
          throw new IllegalArgumentException("A saved record uses imported activity. Resolve that link first.");
      } catch (java.io.IOException e) { throw new IllegalArgumentException("Cannot verify linked records"); }
    }
    var record = owned(accountId, id);
    var value = read(record);
    value.reversed = true;
    write(record, value);
  }

  private boolean references(JsonNode node, Set<String> ids) {
    if (node.isTextual()) return ids.contains(node.textValue());
    for (var child : node) if (references(child, ids)) return true;
    return false;
  }
}
