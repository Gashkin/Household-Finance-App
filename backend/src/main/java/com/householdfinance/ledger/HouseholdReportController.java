package com.householdfinance.ledger;

import static com.householdfinance.ledger.HouseholdReportFiles.*;
import static com.householdfinance.ledger.HouseholdReportService.*;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reports")
public class HouseholdReportController {
  private final HouseholdReportService reports;

  public HouseholdReportController(HouseholdReportService reports) {
    this.reports = reports;
  }

  @GetMapping("/options")
  ResponseEntity<Options> options() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reports.options());
  }

  @GetMapping
  ResponseEntity<Preview> preview(@RequestParam Map<String, String> filters) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reports.preview(filter(filters)));
  }

  @GetMapping("/download")
  ResponseEntity<?> download(@RequestParam Map<String, String> filters,
      @RequestParam("dataset") Dataset dataset, @RequestParam("fingerprint") String fingerprint) {
    if (!fingerprint.matches("[0-9a-f]{64}"))
      return error(HttpStatus.BAD_REQUEST, "Preview this report before downloading.");
    var snapshot = reports.preview(filter(filters));
    if (!snapshot.fingerprint().equals(fingerprint))
      return error(HttpStatus.CONFLICT, "Report evidence changed. Run the report again before downloading.");
    var r = snapshot.report();
    if (dataset == Dataset.BUDGETS && r.budget().data() == null)
      return error(HttpStatus.UNPROCESSABLE_CONTENT, r.budget().message());
    if (dataset == Dataset.RECURRING && r.commitments().data() == null)
      return error(HttpStatus.UNPROCESSABLE_CONTENT, r.commitments().message());
    if (dataset == Dataset.ALLOCATIONS && r.scope() != Scope.OWNED)
      return error(HttpStatus.UNPROCESSABLE_CONTENT, "Allocation downloads are available for your owned records.");
    boolean readable = dataset == Dataset.REPORT;
    String extension = readable ? "txt" : "csv";
    String name = "household-" + dataset.name().toLowerCase(Locale.ROOT) + "-" + r.selected().from() + "." + extension;
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
        .header("X-Content-Type-Options", "nosniff")
        .contentType(MediaType.parseMediaType(readable ? "text/plain;charset=UTF-8" : "text/csv;charset=UTF-8"))
        .body(readable ? readable(r) : csv(r, dataset));
  }

  private static Filter filter(Map<String, String> values) {
    boolean compare = switch (values.getOrDefault("compare", "false")) {
      case "true" -> true;
      case "false" -> false;
      default -> throw new IllegalArgumentException("Choose whether to compare periods.");
    };
    Scope scope;
    PeriodKind kind;
    try {
      scope = Scope.valueOf(values.getOrDefault("scope", "OWNED"));
      kind = PeriodKind.valueOf(values.getOrDefault("kind", "CALENDAR"));
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Choose a supported report scope and period type.");
    }
    return new Filter(scope, kind, values.get("month"), date(values.get("from")), date(values.get("to")),
        values.get("budgetId"), compare);
  }

  private static LocalDate date(String value) { return value == null ? null : LocalDate.parse(value); }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> invalid(IllegalArgumentException failure) {
    return error(HttpStatus.BAD_REQUEST, failure.getMessage());
  }

  @ExceptionHandler({DateTimeException.class, ArithmeticException.class})
  ResponseEntity<Map<String, String>> invalidRange() {
    return error(HttpStatus.BAD_REQUEST, "The selected report range is invalid or exceeds supported limits.");
  }

  private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
        .body(Map.of("error", message == null ? "The report could not be generated." : message));
  }
}
