package com.householdfinance.ledger;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Category evidence attached to a bank line, stored in positive cents. */
public final class CategoryAllocations {
  private static final JsonMapper JSON = JsonMapper.builder()
      .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
      .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
      .build();
  public static final int MAX_CATEGORIES = 200;

  private CategoryAllocations() {}

  public record Line(String categoryId, long amountMinor) {}

  record Flow(String categoryId, long spendMinor) {}

  /** Signed category spending. The underlying ledger row still owns the aggregate flow. */
  static List<Flow> spending(LedgerEntry entry, Map<String, LedgerEntry> sources) {
    long spend = LedgerService.spendingContribution(entry);
    if (spend == 0) return List.of();
    var original = entry;
    if (LedgerService.isReversalRelationship(entry)) {
      if (entry.linkedEntryId == null) return List.of();
      original = sources.get(entry.linkedEntryId);
    }
    if (original == null || !"CONFIRMED".equals(original.reviewState)) return List.of();
    if (!entry.allocations.isEmpty()) {
      var result = new ArrayList<Flow>(entry.allocations.size());
      for (var line : entry.allocations) {
        result.add(new Flow(line.categoryId(), spend < 0 ? -line.amountMinor() : line.amountMinor()));
      }
      return List.copyOf(result);
    }
    return original.categoryId == null ? List.of() : List.of(new Flow(original.categoryId, spend));
  }

  public static void validateBackup(String stored, String revision, String amount, String state,
      String status, String kind, String relationship) {
    long version = Long.parseLong(revision);
    if (version < 0) throw new IllegalArgumentException("Invalid allocation revision in backup");
    if (stored == null) return;
    var lines = new Storage().convertToEntityAttribute(stored);
    long signed = Long.parseLong(amount);
    boolean purchase = signed < 0 && relationship == null;
    boolean credit = signed > 0 && ("REFUND".equals(relationship) || "REVERSAL".equals(relationship));
    if (!"BOOKED".equals(status) || !"CONFIRMED".equals(state) || version == 0
        || !(purchase && "ACTIVITY".equals(kind) || credit && !"ADJUSTMENT".equals(kind))
        || lines.size() < (purchase ? 2 : 1) || lines.size() > MAX_CATEGORIES) {
      throw new IllegalArgumentException("Invalid category allocations in backup");
    }
    long total = 0;
    var ids = new HashSet<String>();
    for (var line : lines) {
      if (line == null || line.categoryId() == null || line.categoryId().isBlank()
          || line.categoryId().length() > 36 || !ids.add(line.categoryId()) || line.amountMinor() <= 0) {
        throw new IllegalArgumentException("Invalid category allocation in backup");
      }
      total = Math.addExact(total, line.amountMinor());
    }
    if (total != Math.abs(signed)) throw new IllegalArgumentException("Allocation total differs from source in backup");
  }

  public record Recovered(String id, String accountId, String ownerId, String originalId, String linkType,
      LocalDate date, String stored) {}

  /** Verifies relationships and ownership across rows after they have been restored in one transaction. */
  public static void validateRecovered(List<Recovered> rows, Map<String,String> categoryOwners) {
    var purchases = new HashMap<String,Recovered>();
    var remaining = new HashMap<String,Map<String,Long>>();
    var storage = new Storage();
    for (var row : rows) {
      if (row.accountId() == null) throw new IllegalArgumentException("Allocated activity has no account in backup");
      var lines = storage.convertToEntityAttribute(row.stored());
      if (lines.isEmpty()) throw new IllegalArgumentException("Linked credit is missing its allocations in backup");
      for (var line : lines) {
        if (!Objects.equals(row.ownerId(),categoryOwners.get(line.categoryId()))) {
          throw new IllegalArgumentException("Allocated category has different ownership or is missing in backup");
        }
      }
      if ((row.originalId() == null) != (row.linkType() == null)) {
        throw new IllegalArgumentException("Allocated activity has an invalid source relationship in backup");
      }
      if (row.originalId() == null) {
        purchases.put(row.id(),row);
        var available = new HashMap<String,Long>();
        lines.forEach(line -> available.put(line.categoryId(),line.amountMinor()));
        remaining.put(row.id(),available);
      }
    }
    for (var credit : rows) {
      if (credit.originalId() == null) continue;
      var purchase = purchases.get(credit.originalId());
      if (purchase == null || !credit.accountId().equals(purchase.accountId()) || credit.date().isBefore(purchase.date())) {
        throw new IllegalArgumentException("Allocated credit is missing its original purchase in backup");
      }
      var available = remaining.get(purchase.id());
      for (var line : storage.convertToEntityAttribute(credit.stored())) {
        long left = available.getOrDefault(line.categoryId(),0L);
        if (line.amountMinor() > left) throw new IllegalArgumentException("Refund allocations exceed original in backup");
        available.put(line.categoryId(),left-line.amountMinor());
      }
    }
  }

  @Converter
  public static class Storage implements AttributeConverter<List<Line>, String> {
    @Override public String convertToDatabaseColumn(List<Line> lines) {
      if (lines == null || lines.isEmpty()) return null;
      try {
        return JSON.writeValueAsString(lines);
      } catch (Exception e) {
        throw new IllegalStateException("Cannot store category allocations", e);
      }
    }

    @Override public List<Line> convertToEntityAttribute(String stored) {
      if (stored == null) return List.of();
      try {
        return List.copyOf(JSON.readValue(stored, new TypeReference<List<Line>>() {}));
      } catch (Exception e) {
        throw new IllegalArgumentException("Invalid stored category allocations", e);
      }
    }
  }
}
