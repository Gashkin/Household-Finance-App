package com.householdfinance.payroll;

import com.householdfinance.access.AccessContext;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayrollExtraction {
  public record Candidate(String label, Long minor, boolean ambiguous) {}
  public record Preview(List<String> lines, Map<String, Candidate> fields, String notice) {}
  public record Layout(String layout, Map<String,String> labels) {}

  // A total gross or total deductions line can include bonuses, BIK or pension:
  // suggest only labels whose meaning matches the reviewed cash inputs.
  private static final Map<String,List<String>> LABELS = Map.of(
      "regularMinor", List.of("regular gross pay","basic pay","base pay","regular pay","basic salary"),
      "bonusMinor", List.of("bonus","cash bonus"),
      "reimbursementMinor", List.of("reimbursement","expense reimbursement"),
      "deductionsMinor", List.of("other deductions","deductions excluding pension"),
      "employeeMinor", List.of("employee pension","employee pension contribution"),
      "employerMinor", List.of("employer pension","employer pension contribution"),
      "netMinor", List.of("net pay","net payable","take home pay"),
      "bikMinor", List.of("bik","benefit in kind"));
  private static final Pattern LABEL = Pattern.compile("[\\p{L}][\\p{L} &/'()\\-]{0,63}");
  private static final Pattern AMOUNT = Pattern.compile(
      "(?i)(?:EUR\\s*|€\\s*)?((?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,10})\\.[0-9]{2})(?:\\s*EUR)?");
  private static final Pattern YTD = Pattern.compile("(?i)\\b(y[\\s.]*t[\\s.]*d|(?:year[\\s-]+)?to[\\s-]+date|cumulative)\\b");
  private static final Candidate MISSING = new Candidate(null,null,false);
  private final JdbcTemplate db;
  private final PayrollExtractionTools local;

  public PayrollExtraction(JdbcTemplate db, PayrollExtractionTools local) {
    this.db = db;
    this.local = local;
  }

  private static String layoutName(String value) {
    if (value == null || value.isBlank() || value.strip().length() > 80 ||
        value.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("Use a layout name of 1 to 80 characters.");
    return value.strip();
  }

  private static String normalize(String label) {
    return label.strip().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT);
  }

  private static Map<String,String> validated(Layout input) {
    if (input == null || input.labels() == null || !LABELS.keySet().containsAll(input.labels().keySet()))
      throw new IllegalArgumentException("Choose a payslip field for each label.");
    layoutName(input.layout());
    var used = new HashMap<String,String>();
    LABELS.forEach((field, aliases) -> aliases.forEach(alias -> used.put(alias,field)));
    var selected = new LinkedHashMap<String,String>();
    input.labels().forEach((field, label) -> {
      if (label == null || !LABEL.matcher(label.strip()).matches() || YTD.matcher(label).find())
        throw new IllegalArgumentException("Remember a current-period field label without amounts or year-to-date text.");
      String alias = normalize(label);
      String previous = used.put(alias,field);
      if (previous != null && !previous.equals(field))
        throw new IllegalArgumentException("Use a different label for each field.");
      selected.put(field,alias);
    });
    return selected;
  }

  /** Verify both canonical-label collisions and collisions between remembered fields. */
  public static void validateRestored(JdbcTemplate db) {
    record Key(String owner,String layout) {}
    var layouts = new HashMap<Key,Map<String,String>>();
    db.query("select owner_id,layout_name,field_name,label from payroll_layouts",
        (org.springframework.jdbc.core.RowCallbackHandler) row -> {
          var key = new Key(row.getString("owner_id"),row.getString("layout_name"));
          layouts.computeIfAbsent(key,unused -> new HashMap<>()).put(row.getString("field_name"),row.getString("label"));
        });
    layouts.forEach((key,labels) -> {
      if (!layoutName(key.layout()).equals(key.layout()) || !validated(new Layout(key.layout(),labels)).equals(labels))
        throw new IllegalArgumentException("Invalid remembered payslip layout.");
    });
  }

  @Transactional
  public void remember(Layout input) {
    AccessContext.requireEdit();
    var selected = validated(input);
    String layout = layoutName(input.layout());
    String owner = AccessContext.userId();
    db.update("delete from payroll_layouts where owner_id=? and layout_name=?",owner,layout);
    selected.forEach((field,alias) -> db.update(
        "insert into payroll_layouts(owner_id,layout_name,field_name,label) values(?,?,?,?)",
        owner,layout,field,alias));
  }

  @Transactional(readOnly=true)
  public Layout layout(String name) {
    AccessContext.requireEdit();
    String layout = layoutName(name);
    var labels = new TreeMap<String,String>();
    db.query("select field_name,label from payroll_layouts where owner_id=? and layout_name=?",
        (org.springframework.jdbc.core.RowCallbackHandler) row -> labels.put(row.getString("field_name"),row.getString("label")),
        AccessContext.userId(),layout);
    return new Layout(layout,labels);
  }

  public Preview extract(byte[] doc, String type, String layout) {
    AccessContext.requireEdit();
    var aliases = new HashMap<String,String>();
    LABELS.forEach((field, names) -> names.forEach(name -> aliases.put(name,field)));
    if (layout != null && !layout.isBlank()) {
      layout(layout).labels().forEach((field, label) -> aliases.put(label,field));
    }
    var result = local.read(doc,type);
    Preview first = parse(result.text(),aliases,result.notice());
    if (!"application/pdf".equals(type)) return first;
    // A scanner may leave only a footer or one digital summary line above
    // a raster pay table. Inspect the visible page when the text layer is thin.
    long recognised = first.fields().values().stream().filter(field -> field.minor() != null).count();
    if (recognised >= 2 || Thread.currentThread().isInterrupted()) return first;
    var scan = local.scanFirstPage(doc);
    if (scan.text().isBlank()) return new Preview(first.lines(),first.fields(),first.notice() + " " + scan.notice());
    return parse(mergeLayers(result.text(),scan.text()),aliases,scan.notice());
  }

  // Keep the larger occurrence count for each identical line across the two
  // layers. Distinct representations of the same field remain for manual review.
  static String mergeLayers(String text,String scan) {
    var counts = new HashMap<String,Integer>();
    text.lines().forEach(line -> counts.merge(normalize(line),1,Integer::sum));
    var all = new StringBuilder(text);
    scan.lines().forEach(line -> {
      String key = normalize(line);
      int copies = counts.getOrDefault(key,0);
      if (copies == 0) all.append('\n').append(line);
      else counts.put(key,copies - 1);
    });
    return all.toString();
  }

  static Preview parse(String text, Map<String,String> aliases, String notice) {
    var values = new TreeMap<String,Candidate>();
    LABELS.keySet().forEach(field -> values.put(field,MISSING));
    var lines = text.lines().map(String::strip).filter(s -> !s.isBlank()).toList();
    if (lines.size() > 250 || lines.stream().anyMatch(s -> s.length() > 600))
      return new Preview(List.of(),values,"Page exceeds the local review limit. Enter reviewed amounts manually.");
    // Plain text has no reliable column geometry. A YTD heading anywhere on
    // this page makes period attribution unsafe, even for an apparently single value.
    boolean hasYtd = YTD.matcher(text).find();
    for (String line : lines) {
      // Split at the end of the longest known label; labels can include spaces.
      String cleaned = normalize(line);
      String label = aliases.keySet().stream().filter(key -> cleaned.startsWith(key)
          && cleaned.length() > key.length()
          && " :=\t".indexOf(cleaned.charAt(key.length())) >= 0)
          .max(Comparator.comparingInt(String::length)).orElse(null);
      if (label == null) continue;
      String field = aliases.get(label);
      var amount = AMOUNT.matcher(cleaned.substring(label.length()).strip().replaceFirst("^[:=]\\s*", ""));
      boolean confident = !hasYtd && values.get(field).label() == null && amount.matches();
      Long minor = confident ? new BigDecimal(amount.group(1).replace(",","")).movePointRight(2).longValueExact() : null;
      values.put(field,new Candidate(label,minor,!confident));
    }
    return new Preview(lines,values,hasYtd ? notice + " Year-to-date columns detected. Identify current-period amounts manually." : notice);
  }
}
