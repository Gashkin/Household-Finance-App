package com.householdfinance.ledger;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;

/** Deliberately explicit EUR interchange schema; never guesses a bank's column meaning. */
public final class LedgerCsv {
  private LedgerCsv() {}

  public static List<List<String>> parse(String csv) {
    return parse(csv,List.of("reference", "date", "description", "amount", "status", "kind"));
  }

  public static List<List<String>> parse(String csv, List<String> header) {
    List<List<String>> rows = parseTable(csv);
    if (rows.isEmpty() || !rows.remove(0).equals(header))
      throw new IllegalArgumentException("CSV header must be "+String.join(",",header));
    if (rows.isEmpty() || rows.size() > 500 || rows.stream().anyMatch(r -> r.size() != header.size()))
      throw new IllegalArgumentException("Provide 1–500 complete activity rows");
    return rows;
  }

  private static List<List<String>> parseTable(String csv) {
    return parseTable(csv, new ArrayList<>(), false);
  }

  private static List<List<String>> parseTable(String csv, List<Integer> lines, boolean allowTabs) {
    if (csv == null || csv.length() > 100_000)
      throw new IllegalArgumentException("CSV must contain at most 100,000 characters");
    if (csv.startsWith("\uFEFF")) csv = csv.substring(1);
    char delimiter = allowTabs && csv.lines().findFirst().orElse("").contains("\t")
        ? '\t' : detectDelimiter(csv);
    int line = 1, start = 1;
    List<List<String>> rows = new ArrayList<>();
    List<String> row = new ArrayList<>();
    StringBuilder cell = new StringBuilder();
    boolean quoted = false, closed = false;
    for (int i = 0; i < csv.length(); i++) {
      char c = csv.charAt(i);
      if (c == '\r' || (c == '\n' && (i == 0 || csv.charAt(i-1) != '\r'))) line++;
      if (quoted) {
        if (c == '"') {
          if (i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
            cell.append('"');
            i++;
          } else {
            quoted = false;
            closed = true;
          }
        } else cell.append(c);
      } else if (c == delimiter || c == '\n' || c == '\r') {
        row.add(cell.toString());
        cell.setLength(0);
        closed = false;
        if (c == '\n' || c == '\r') {
          if (c == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') i++;
          if (row.stream().anyMatch(s -> !s.isBlank())) {
            rows.add(row);
            lines.add(start);
          }
          start = line;
          row = new ArrayList<>();
        }
      } else if (c == '"') {
        if (cell.length() != 0 || closed) throw new IllegalArgumentException("Invalid CSV quoting");
        quoted = true;
      } else {
        if (closed)
          throw new IllegalArgumentException("Unexpected characters after quoted CSV cell");
        cell.append(c);
      }
      if (rows.size() > 501)
        throw new IllegalArgumentException("Import at most 500 activity rows at once");
    }
    if (quoted) throw new IllegalArgumentException("Unclosed CSV quote");
    if (cell.length() != 0 || closed || !row.isEmpty()) {
      row.add(cell.toString());
      rows.add(row);
      lines.add(start);
    }
    if (rows.isEmpty()) throw new IllegalArgumentException("CSV header and activity rows required");
    return rows;
  }

  private static char detectDelimiter(String csv) {
    int commas = 0, semicolons = 0;
    boolean quoted = false;
    for (int i = 0; i < csv.length(); i++) {
      char c = csv.charAt(i);
      if (c == '"') {
        if (quoted && i + 1 < csv.length() && csv.charAt(i + 1) == '"') i++;
        else quoted = !quoted;
      } else if (!quoted && (c == '\n' || c == '\r')) break;
      else if (!quoted && c == ',') commas++;
      else if (!quoted && c == ';') semicolons++;
    }
    return semicolons > commas ? ';' : ',';
  }

  private static LocalDate parseDate(String value, DateTimeFormatter twoDigitYear) {
    String clean = value.strip();
    try { return LocalDate.parse(clean); } catch (Exception ignored) { }
    try { return LocalDate.parse(clean, twoDigitYear); } catch (Exception ignored) { }
    return LocalDate.parse(clean, DateTimeFormatter.ofPattern("d/M/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
  }

  private static String cleanAmount(String value) {
    String clean = value.strip().replaceFirst("^(€|EUR) *", "").replaceFirst(" *EUR$", "");
    boolean negative = clean.startsWith("(") && clean.endsWith(")");
    if (negative) clean = "-" + clean.substring(1, clean.length() - 1);
    if (clean.matches("-?[0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]{1,2})?")) clean = clean.replace(",", "");
    if (!clean.matches("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]{1,2})?"))
      throw new IllegalArgumentException("Invalid euro amount");
    return clean;
  }

  private static long money(String value) {
    long minor = new java.math.BigDecimal(value).movePointRight(2).longValueExact();
    if (minor < -1_000_000_000_000L || minor > 1_000_000_000_000L)
      throw new IllegalArgumentException("Amount exceeds supported range");
    return minor;
  }

  public record Issue(int line, String problem) {}
  public record SourceRow(int line, String originalDate, String originalDescription,
                          String balance, LedgerService.Row row) {}
  public record ParsedStatement(String format, String profile, String digest, String accountHash,
                                String maskedAccount, List<SourceRow> records, List<Issue> issues,
                                LocalDate statementDate, String statementBalanceEuro,
                                boolean statementBalanceAmbiguous) {
    // Compatibility for non-ledger callers of the statement parser.
    public List<List<String>> rows() {
      return records.stream().map(SourceRow::row).map(r -> List.of(r.reference(), r.date().toString(),
          r.description(), r.amountEuro(), r.status(), r.kind())).toList();
    }
  }

  private static final DateTimeFormatter SHORT_DATE = new DateTimeFormatterBuilder()
      .appendPattern("d/M/").appendValueReduced(ChronoField.YEAR, 2, 2, 2000)
      .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

  private enum Profile {
    LEDGER("reference,date,description,amount,status,kind"),
    SHEET("reference,date,description,amount"),
    AIB_CURRENT("Posted Account,Posted Transactions Date,Description,Debit Amount,Credit Amount,Balance,Transaction Type"),
    AIB_DEBIT("Posted Date,Description,Debit Amount,Credit Amount,Balance,Transaction Type"),
    AIB_SIMPLE("Posted Date,Description,Debit Amount,Credit Amount,Balance"),
    AIB_CARD("Posted Date,Description,Amount,Transaction Type,Balance"),
    AIB_GROUPED("Posted,Account,Posted,Transactions,Date,Description,Debit,Amount,Credit,Amount,Balance,Transaction,Type");
    final List<String> headers;
    Profile(String header) { headers = List.of(header.split(",")); }
    static Profile match(List<String> header) {
      var names = header.stream().map(String::strip).toList();
      for (var profile : values()) if (profile.headers.equals(names)) return profile;
      throw new IllegalArgumentException("Unsupported statement CSV. Ambiguous AIB or unknown headers. Use the supported export or reference,date,description,amount.");
    }
  }

  public static ParsedStatement parseStatement(String csv) {
    var lines = new ArrayList<Integer>();
    var table = parseTable(csv, lines, true);
    Profile profile = Profile.match(table.getFirst());
    if (table.size() < 2 || table.size() > 501)
      throw new IllegalArgumentException("Provide 1–500 activity rows with a supported header");
    var records = new ArrayList<SourceRow>();
    var issues = new ArrayList<Issue>();
    String digest = digest(csv.getBytes(StandardCharsets.UTF_8));
    boolean bank = profile.name().startsWith("AIB_");
    String account = null;
    for (int i = 1; i < table.size(); i++) {
      var cells = table.get(i);
      int line = lines.get(i);
      if (cells.size() != profile.headers.size()) {
        issues.add(new Issue(line, "Wrong column count"));
        continue;
      }
      if (profile == Profile.AIB_CURRENT || profile == Profile.AIB_GROUPED) {
        String posted = cells.get(profile == Profile.AIB_CURRENT ? 0 : 1).strip();
        if (posted.isEmpty() || posted.length() > 100) {
          issues.add(new Issue(line, "Missing or invalid posted account"));
          continue;
        }
        if (account != null && !account.equals(posted))
          throw new IllegalArgumentException("Mixed posted accounts. Export one account at a time.");
        account = posted;
      }
      try {
        if (bank) records.add(bankRow(profile, cells, line, digest));
        else {
          var row = new LedgerService.Row(cells.get(0), LocalDate.parse(cells.get(1).strip()),
              cells.get(2), cells.get(3).strip(), profile == Profile.SHEET ? "BOOKED" : cells.get(4),
              profile == Profile.SHEET ? "ACTIVITY" : cells.get(5));
          records.add(new SourceRow(line, cells.get(1), cells.get(2), null, row));
        }
      } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException e) {
        issues.add(new Issue(line, bank ? "Check date, direction, amount and optional balance" : "Check ISO date"));
      }
    }
    LocalDate latest = bank ? records.stream().map(r -> r.row.date()).max(LocalDate::compareTo).orElse(null) : null;
    var last = records.stream().filter(r -> r.row.date().equals(latest)).toList();
    String balance = last.size() == 1 && issues.isEmpty() ? last.getFirst().balance : null;
    return new ParsedStatement(bank ? "AIB" : "canonical", profile.name() + "_V1", digest,
        account == null ? null : digest(account.getBytes(StandardCharsets.UTF_8)),
        account == null ? null : "••••" + (account.length() > 4 ? account.substring(account.length()-4) : ""),
        records, issues, latest, balance, bank && balance == null);
  }

  private static SourceRow bankRow(Profile p, List<String> cells, int line, String digest) {
    boolean grouped = p == Profile.AIB_GROUPED;
    int date = grouped ? 4 : p == Profile.AIB_CURRENT ? 1 : 0;
    var booked = parseDate(cells.get(date), SHORT_DATE);
    String description = cells.get(date + 1);
    long amount;
    if (p == Profile.AIB_CARD) {
      long value = money(cleanAmount(cells.get(2)));
      amount = switch (cells.get(3).strip().toLowerCase(Locale.ROOT)) {
        case "debit", "payment", "withdrawal", "paid out" -> -Math.abs(value);
        case "credit", "deposit", "paid in" -> {
          if (value < 0) throw new IllegalArgumentException();
          yield value;
        }
        default -> throw new IllegalArgumentException();
      };
    } else {
      String debit = cells.get(grouped ? 7 : date + 2);
      String credit = cells.get(grouped ? 9 : date + 3);
      if (debit.isBlank() == credit.isBlank()) throw new IllegalArgumentException();
      long value = money(cleanAmount(debit.isBlank() ? credit : debit));
      if (value <= 0) throw new IllegalArgumentException();
      amount = debit.isBlank() ? value : -value;
      if (p != Profile.AIB_SIMPLE) {
        String direction = cells.getLast().strip();
        if ((direction.equalsIgnoreCase("Debit") && amount > 0)
            || (direction.equalsIgnoreCase("Credit") && amount < 0)) throw new IllegalArgumentException();
      }
    }
    String rawBalance = cells.get(grouped ? 10 : date + 4);
    String balance = rawBalance.isBlank() ? null : cleanAmount(rawBalance);
    if (balance != null) money(balance);
    // No reliable transaction ID. Distinguish physical occurrences and review across files.
    // Shared readers see the entry reference, so keep the full-file digest in the private receipt.
    String ref = "AIB-" + digest((digest + "/" + line).getBytes(StandardCharsets.UTF_8));
    var row = new LedgerService.Row(ref, booked, description,
        java.math.BigDecimal.valueOf(amount, 2).toPlainString(), "BOOKED", "ACTIVITY");
    return new SourceRow(line, cells.get(date), description, balance, row);
  }

  public static String digest(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (Exception e) { throw new IllegalStateException(e); }
  }
}
