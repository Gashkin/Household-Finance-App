package com.householdfinance.ledger;

import static com.householdfinance.ledger.HouseholdReportService.*;

import java.math.BigDecimal;
import java.util.Objects;

final class HouseholdReportFiles {
  enum Dataset { REPORT, ACCOUNTS, ACTIVITY, ALLOCATIONS, BUDGETS, RECURRING }

  private HouseholdReportFiles() {}

  static String csv(Report r, Dataset kind) {
    var out = new StringBuilder();
    row(out, "report_version", "currency", "scope", "period_kind", "selected_from", "selected_to",
        "as_of", "actual_from", "actual_through", "source", "coverage", "note");
    var observed = r.actuals();
    row(out, r.version(), r.currency(), r.scope(), r.periodKind(), r.selected().from(), r.selected().to(),
        r.asOf(), observed.range() == null ? null : observed.range().from(),
        observed.range() == null ? null : observed.range().to(), source(kind),
        observed.reconciledCoverage() ? "RECONCILED_THROUGH_PERIOD" : "PARTIAL_OR_UNAVAILABLE",
        note(r, kind));
    out.append("\r\n");
    switch (kind) {
      case ACCOUNTS -> {
        row(out, "account", "kind", "opened", "balance_minor", "pending_debits_minor", "reconciled_through", "provenance");
        r.accounts().forEach(a -> row(out, a.name(), a.kind(), a.opened(), a.balanceMinor(),
            a.pendingDebitMinor(), a.reconciledThrough(), a.provenance()));
      }
      case ACTIVITY -> {
        row(out, "activity_id", "account", "date", "description", "amount_minor", "state",
            "source", "category", "spending_minor", "income_minor", "review_issue");
        r.activity().forEach(a -> row(out, a.id(), a.account(), a.date(), a.description(), a.amountMinor(),
            a.state(), a.source(), a.categoryLabel(), a.spendMinor(), a.incomeMinor(), a.issue()));
      }
      case ALLOCATIONS -> {
        row(out,"activity_id","source_reference","original_activity_id","original_source_reference",
            "date","category_id","category","spending_minor");
        r.activity().forEach(a -> a.allocations().forEach(line -> row(out,a.id(),a.reference(),
            a.originalActivityId(),a.originalReference(),a.date(),line.categoryKey(),line.categoryLabel(),line.spendMinor())));
      }
      case BUDGETS -> {
        row(out, "category", "revision", "original_minor", "revised_minor", "rollover_minor",
            "categorised_actual_minor", "variance_vs_original_minor", "remaining_minor");
        var budget = r.budget().data();
        if (budget != null) budget.rows().forEach(b -> row(out, b.name(), budget.revision(), b.originalMinor(),
            b.allocatedMinor(), b.rolloverMinor(), b.actualMinor(), b.varianceMinor(), b.remainingMinor()));
      }
      case RECURRING -> {
        row(out, "name", "due_date", "payment_date", "direction", "state", "certainty", "amount_type",
            "amount_minor", "matched_minor", "warnings");
        var commitments = r.commitments().data();
        if (commitments != null) commitments.forEach(c -> row(out, c.name(), c.dueDate(), c.paymentDate(),
            c.direction(), c.state(), c.certainty(), c.amountType(), c.amountMinor(), c.matchedMinor(),
            String.join(" ", c.warnings())));
      }
      case REPORT -> throw new IllegalArgumentException("Choose a CSV dataset.");
    }
    return out.toString();
  }

  private static String source(Dataset kind) {
    return switch (kind) {
      case ACCOUNTS, ACTIVITY, ALLOCATIONS -> "CANONICAL_LEDGER";
      case BUDGETS -> "SAVED_BUDGET_AND_CANONICAL_LEDGER";
      case RECURRING -> "SAVED_RECURRING_COMMITMENTS";
      case REPORT -> throw new IllegalArgumentException("Choose a CSV dataset.");
    };
  }

  private static String note(Report r, Dataset kind) {
    String section = switch (kind) {
      case BUDGETS -> r.budget().data() != null
          ? String.join(" ", r.budget().data().warnings()) : r.budget().message();
      case RECURRING -> r.commitments().message();
      default -> null;
    };
    return String.join(" ", r.warnings()) + (section == null ? "" : " " + section);
  }

  static String readable(Report r) {
    var out = new StringBuilder("Household finance report\n");
    line(out, "Version " + r.version(), r.currency(), r.scope(),
        r.selected().from() + " to " + r.selected().to(), "As of " + r.asOf());
    out.append("\nReviewed activity\n");
    observed(out, r.actuals());
    if (r.comparison() != null) {
      out.append("\nPrevious period\n");
      if (r.comparison().previous() != null) observed(out, r.comparison().previous());
      line(out, r.comparison().note());
      if (r.comparison().spendingChangeMinor() != null)
        line(out, "Spending change " + money(r.comparison().spendingChangeMinor()),
            "Income change " + money(r.comparison().incomeChangeMinor()));
    }
    if (!r.categories().isEmpty()) {
      out.append("\nSpending groups\n");
      r.groups().forEach(g -> line(out, g.name(), money(g.spendMinor())));
      out.append("\nSpending by category\n");
      r.categories().forEach(c -> line(out, c.group(), c.subcategory(), money(c.spendMinor())));
    }
    out.append("\nBooked balances (pending debits are separate)\n");
    if (r.accounts().isEmpty()) line(out, "No account balances in this scope and period.");
    r.accounts().forEach(a -> line(out, a.name(), a.kind(), money(a.balanceMinor()),
        "Pending debits " + money(a.pendingDebitMinor()),
        "Reconciled through " + Objects.toString(a.reconciledThrough(), "unavailable"), a.provenance()));
    out.append("\nBudget variance\n");
    if (r.budget().data() == null) line(out, r.budget().message());
    else {
      var b = r.budget().data();
      line(out, "Actuals through " + Objects.toString(b.actualsThrough(), "unavailable"), "Budget revision " + b.revision(),
          "Planned income " + money(b.plannedIncomeMinor()), "Allocated " + money(b.allocatedMinor()),
          "Categorised actuals " + money(b.actualMinor()), "Unresolved " + b.unresolved());
      b.rows().forEach(row -> line(out, row.name(), "Original " + money(row.originalMinor()),
          "Revised " + money(row.allocatedMinor()), "Rollover " + money(row.rolloverMinor()),
          "Actual " + money(row.actualMinor()), "Variance vs original " + money(row.varianceMinor()),
          "Remaining " + money(row.remainingMinor())));
      b.warnings().forEach(w -> line(out, w));
    }
    out.append("\nRecurring commitments\n");
    if (r.commitments().data() == null) line(out, r.commitments().message());
    else {
      if (r.commitments().data().isEmpty()) line(out, "No recurring occurrences are recorded for these dates.");
      r.commitments().data().forEach(c -> line(out, c.name(), "Due " + c.dueDate(),
          c.paymentDate() == null ? null : "Paid " + c.paymentDate(), c.direction(), c.state(), c.certainty(),
          c.amountType(), money(c.amountMinor()), c.matchedMinor() == null ? null : "Matched " + money(c.matchedMinor()),
          String.join(" ", c.warnings())));
    }
    out.append("\nSavings reservations\n");
    if (r.savings().data() == null) line(out, r.savings().message());
    else {
      var s = r.savings().data();
      line(out, "As of " + s.asOf(), "Reserved " + money(s.reservedMinor()));
      s.goals().forEach(g -> line(out, g.name(), g.dueDate(), "Reserved " + money(g.reservedMinor()),
          "Funding gap " + money(g.gapMinor())));
      s.warnings().forEach(w -> line(out, w));
    }
    out.append("\nSource activity\n");
    if (r.activity().isEmpty()) line(out, "No source rows in these dates.");
    r.activity().forEach(a -> {
      line(out, a.date(), a.account(), a.description(), money(a.amountMinor()),
          a.state(), a.categoryLabel(), a.source(), a.id(), a.issue(),
          a.originalReference() == null ? null : "Original reference " + a.originalReference());
      a.allocations().forEach(allocation -> line(out,"Allocation",a.reference(),allocation.categoryLabel(),
          money(allocation.spendMinor())));
    });
    out.append("\nCoverage and calculation definitions\n");
    r.warnings().forEach(w -> line(out, w));
    r.definitions().forEach(d -> line(out, d));
    return out.toString();
  }

  private static void observed(StringBuilder out, Observed o) {
    if (o.range() == null) line(out, "Actuals unavailable.");
    else line(out, o.range().from() + " to " + o.range().to(), "Accounts " + o.accountCount(),
        "Net spending " + money(o.spentMinor()), "Income " + money(o.incomeMinor()),
        "Unresolved rows " + o.unresolved(), "Source rows " + o.rows(),
        o.reconciledCoverage() ? "Reconciled account coverage" : "Incomplete or unavailable coverage");
  }

  private static String money(Long amount) {
    return amount == null ? "Unavailable" : "EUR " + BigDecimal.valueOf(amount, 2).toPlainString();
  }

  private static void line(StringBuilder out, Object... values) {
    boolean first = true;
    for (Object value : values) {
      if (value == null || value.toString().isBlank()) continue;
      if (!first) out.append(" | ");
      first = false;
      out.append(value.toString().replaceAll("[\\r\\n\\t]", " "));
    }
    out.append('\n');
  }

  private static void row(StringBuilder out, Object... values) {
    for (int i = 0; i < values.length; i++) {
      if (i > 0) out.append(',');
      Object value = values[i];
      if (value instanceof Number) {
        out.append(value);
      } else {
        String cell = Objects.toString(value, "");
        String trimmed = cell.stripLeading();
        if ((!trimmed.isEmpty() && "=+-@＝＋－＠".indexOf(trimmed.charAt(0)) >= 0)
            || (!cell.isEmpty() && "\t\r\n".indexOf(cell.charAt(0)) >= 0))
          cell = "'" + cell;
        out.append('"').append(cell.replace("\"", "\"\"")).append('"');
      }
    }
    out.append("\r\n");
  }
}
