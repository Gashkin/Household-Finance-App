package com.householdfinance.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only, scope-limited projections from the canonical finance services. */
@Service
public class HouseholdReportService {
  static final String VERSION = "1.0";
  static final int MAX_DAYS = 35;
  private static final int MAX_OUTPUT_ROWS = 2_500;
  private static final ZoneId DUBLIN = ZoneId.of("Europe/Dublin");
  private static final List<String> DEFINITIONS = List.of(
      "Activity uses the booked ledger date. Pending and provisional rows are shown separately.",
      "Reviewed income and net spending use confirmed booked activity. Transfers, card settlements and reconciliation adjustments are outside both flows.",
      "Refunds reduce spending and reversals reduce the original flow on the date recorded. Owned refunds use explicitly saved allocations or the reviewed original category.",
      "An account balance is booked ledger evidence as of the displayed date; a separate reconciliation date indicates what has been reviewed.",
      "Budget variance is original allocation minus categorised actuals. Remaining is revised allocation plus rollover minus categorised actuals.",
      "Commitments are scheduled or matched evidence. Matched payments are already in ledger activity and should not be added again.",
      "The report covers records held by the app. It cannot establish whether all external statements or accounts are present.");

  enum Scope { OWNED, SHARED }
  enum PeriodKind { CALENDAR, CUSTOM, SAVED }
  record Filter(Scope scope, PeriodKind kind, String month, LocalDate from, LocalDate to,
                String budgetId, boolean compare) {}
  record Range(LocalDate from, LocalDate to) {
    long days() { return ChronoUnit.DAYS.between(from, to) + 1; }
  }
  record SavedPeriod(String id, LocalDate from, LocalDate to) {}
  record Options(LocalDate today, Scope suggestedScope, List<SavedPeriod> savedPeriods) {}
  record Account(String id, String name, String kind, LocalDate opened, long balanceMinor,
                 long pendingDebitMinor, LocalDate reconciledThrough, String provenance) {}
  record Activity(String id, String account, LocalDate date, String description, long amountMinor,
                  String state, String source, String categoryKey, String categoryLabel, String issue,
                  Long spendMinor, Long incomeMinor, String reference, String originalActivityId,
                  String originalReference, List<Allocation> allocations) {}
  record Allocation(String categoryKey, String categoryLabel, long spendMinor) {}
  record Group(String key, String name, long spendMinor) {}
  record Category(String key, String groupKey, String group, String category, String subcategory, long spendMinor) {}
  record Observed(Range range, int accountCount, int unresolved, boolean reconciledCoverage,
                  int rows, Long spentMinor, Long incomeMinor) {}
  record Comparison(Observed previous, Long spendingChangeMinor, Long incomeChangeMinor, String note) {}
  record BudgetRow(String categoryId, String name, long originalMinor, long allocatedMinor, long rolloverMinor,
                   Long actualMinor, Long varianceMinor, Long remainingMinor) {}
  record Budget(LocalDate actualsThrough, long revision, long plannedIncomeMinor, long allocatedMinor,
                Long actualMinor, int unresolved, List<BudgetRow> rows, List<String> warnings) {}
  record Commitment(String name, LocalDate dueDate, LocalDate paymentDate, String direction,
                    String state, String certainty, String amountType, long amountMinor,
                    Long matchedMinor, List<String> warnings) {}
  record Goal(String name, LocalDate dueDate, long reservedMinor, long gapMinor) {}
  record Savings(LocalDate asOf, long reservedMinor, List<Goal> goals, List<String> warnings) {}
  record Section<T>(String message, T data) {}
  record Report(String version, String currency, LocalDate asOf, Scope scope, PeriodKind periodKind,
                Range selected, Observed actuals, Comparison comparison, List<Account> accounts,
                List<Activity> activity, List<Category> categories, List<Group> groups, Section<Budget> budget,
                Section<List<Commitment>> commitments, Section<Savings> savings,
                List<String> warnings, List<String> definitions) {}
  record Preview(Report report, String fingerprint) {}

  private final LedgerAccountRepository accounts;
  private final LedgerEntryRepository entries;
  private final LedgerService ledger;
  private final ActivityReviewService review;
  private final BudgetService budgets;
  private final CommitmentService commitments;
  private final GoalService goals;
  private final ObjectMapper json;

  public HouseholdReportService(LedgerAccountRepository accounts, LedgerEntryRepository entries,
      LedgerService ledger, ActivityReviewService review, BudgetService budgets,
      CommitmentService commitments, GoalService goals, ObjectMapper json) {
    this.accounts = accounts;
    this.entries = entries;
    this.ledger = ledger;
    this.review = review;
    this.budgets = budgets;
    this.commitments = commitments;
    this.goals = goals;
    this.json = json;
  }

  private static LocalDate today() { return LocalDate.now(DUBLIN); }

  @Transactional(readOnly = true)
  public Options options() {
    AccessContext.requireRead();
    var all = accounts.findAll();
    var scope = all.stream().noneMatch(a -> AccessContext.owns(a.ownerId))
        && all.stream().anyMatch(a -> a.shared) ? Scope.SHARED : Scope.OWNED;
    return new Options(today(), scope, budgets.periods().stream()
        .map(p -> new SavedPeriod(p.id(), p.start(), p.end().minusDays(1))).toList());
  }

  // WorkspaceFilter holds its read gate throughout this request. Optional domain reads
  // have separate transactions so unavailable sources cannot invalidate the core report.
  public Preview preview(Filter filter) {
    AccessContext.requireRead();
    var today = today();
    boolean owned = filter.scope() == Scope.OWNED;
    var saved = owned ? budgets.periods() : List.<BudgetService.Period>of();
    var selected = range(filter, saved, today);
    var bounded = selected.from().isAfter(today) ? null
        : new Range(selected.from(), selected.to().isAfter(today) ? today : selected.to());
    var sourceAccounts = accounts.findAll().stream()
        .filter(a -> owned ? AccessContext.owns(a.ownerId) : a.shared)
        .sorted(Comparator.comparing(a -> a.id)).toList();
    var categories = owned ? review.categories().stream()
        .collect(Collectors.toMap(ActivityReviewService.Category::id, c -> c)) :
        Map.<String, ActivityReviewService.Category>of();
    var current = observe(bounded, sourceAccounts, categories, owned, true);
    var comparison = filter.compare() ? compare(bounded, current, sourceAccounts, categories, owned) : null;
    var balances = bounded == null ? List.<Account>of() : balances(filter.scope(), bounded.to());
    var warnings = new ArrayList<String>();
    if (bounded == null) warnings.add("The selected period has not started. Actuals and balances are unavailable.");
    else if (!bounded.to().equals(selected.to())) warnings.add("Actuals stop today; allocations and commitments retain the full selected dates.");
    if (current.summary().accountCount() == 0) warnings.add("No accounts cover these dates in this scope. Change scope or choose another period.");
    else if (!current.summary().reconciledCoverage()) warnings.add("Some accounts lack matching-revision reconciliation through these dates. Figures may be incomplete.");
    if (current.summary().unresolved() > 0) warnings.add("Pending activity, provisional reviews, missing categories or unresolved transfers limit confidence. Inspect the source rows.");
    if (!owned) warnings.add("Shared scope includes expressly shared account activity, with private transaction detail and categorisation omitted.");
    warnings.add("Payroll breakdown and net worth are unavailable. Booked balances do not measure net worth.");
    var report = new Report(VERSION, "EUR", today, filter.scope(), filter.kind(), selected,
        current.summary(), comparison, balances, current.rows(), current.categories(), groups(current.categories()),
        budget(owned, saved, selected, current.summary()), recurring(owned, selected),
        savings(owned, bounded, today), List.copyOf(warnings), DEFINITIONS);
    return new Preview(report, fingerprint(report));
  }

  private Range range(Filter f, List<BudgetService.Period> saved, LocalDate today) {
    Range range = switch (f.kind()) {
      case CALENDAR -> {
        var month = f.month() == null ? YearMonth.from(today) : YearMonth.parse(f.month());
        yield new Range(month.atDay(1), month.atEndOfMonth());
      }
      case CUSTOM -> new Range(f.from(), f.to());
      case SAVED -> saved.stream().filter(p -> p.id().equals(f.budgetId()))
          .map(p -> new Range(p.start(), p.end().minusDays(1))).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("Saved period unavailable in this scope."));
    };
    if (range.from() == null || range.to() == null || range.days() < 1 || range.days() > MAX_DAYS
        || range.from().getYear() < 2000 || range.to().getYear() > 2200)
      throw new IllegalArgumentException("Choose 1 to 35 dates from 2000 to 2200.");
    return range;
  }

  private static final class TooMuchActivity extends IllegalArgumentException {
    TooMuchActivity() { super("Too much activity; choose a shorter period."); }
  }

  private record Window(Observed summary, Set<String> accountIds, List<Activity> rows,
                        List<Category> categories) {}

  private Window observe(Range dates, List<LedgerAccount> accounts,
      Map<String, ActivityReviewService.Category> taxonomy, boolean owned, boolean detail) {
    if (dates == null) return new Window(new Observed(null, 0, 0, false, 0, null, null),
        Set.of(), List.of(), List.of());
    var effective = accounts.stream().filter(a -> !a.openingDate.isAfter(dates.to()))
        .collect(Collectors.toMap(a -> a.id, a -> a));
    boolean coverage = !effective.isEmpty() && effective.values().stream().allMatch(a ->
        !a.openingDate.isAfter(dates.from()) && a.reconciledDate != null
            && !a.reconciledDate.isBefore(dates.to()) && Objects.equals(a.reconciledRevision, a.revision));
    var activity = effective.isEmpty() ? List.<LedgerEntry>of()
        : entries.findByAccountIdInAndDateBetweenAndStatusNotOrderByDateAscIdAsc(
            effective.keySet(), dates.from(), dates.to(), "VOID", PageRequest.of(0, MAX_OUTPUT_ROWS + 1));
    if (activity.size() > MAX_OUTPUT_ROWS) throw new TooMuchActivity();
    var originals = owned ? refundSources(activity, effective.keySet()) : Map.<String, LedgerEntry>of();
    var rows = new ArrayList<Activity>();
    var grouped = new LinkedHashMap<String, Category>();
    long spent = 0, earned = 0;
    int unresolved = 0;
    boolean confirmed = false;
    for (var e : activity) {
      boolean reviewed = e.status.equals("BOOKED") && e.reviewState.equals("CONFIRMED");
      confirmed |= reviewed;
      long spend = reviewed ? LedgerService.spendingContribution(e) : 0;
      long income = reviewed ? LedgerService.incomeContribution(e) : 0;
      var category = owned ? category(LedgerService.reviewedFlowCategory(e, originals),taxonomy) : null;
      var flows = owned && spend != 0 ? CategoryAllocations.spending(e,originals) : List.<CategoryAllocations.Flow>of();
      boolean split = !flows.isEmpty() && !e.allocations.isEmpty();
      boolean counterpartMissing = LedgerService.needsTransferCounterpart(e);
      boolean categoryMissing = owned && (spend != 0
          ? flows.isEmpty() || flows.stream().anyMatch(flow -> !taxonomy.containsKey(flow.categoryId()))
          : income != 0 && category == null);
      if (!reviewed || counterpartMissing || categoryMissing) unresolved++;
      String issue = !owned ? null : counterpartMissing ? "Missing transfer counterpart"
          : categoryMissing ? "Category unavailable" : null;
      spent = sum(spent, spend);
      earned = sum(earned, income);
      List<Allocation> allocated = new ArrayList<>();
      if (detail && owned && spend != 0) {
        if (flows.isEmpty()) addSpend(grouped,null,spend);
        for (var flow : flows) {
          var bucket = addSpend(grouped,category(flow.categoryId(),taxonomy),flow.spendMinor());
          if (split) allocated.add(new Allocation(bucket.key(),categoryLabel(bucket),flow.spendMinor()));
        }
      }
      var bucket = category == null && owned && spend != 0 ? unallocated() : category;
      var original = split && e.linkedEntryId != null ? originals.get(e.linkedEntryId) : null;
      if (detail) rows.add(new Activity(owned ? e.id : null, effective.get(e.accountId).name, e.date,
          owned ? e.description : null, e.amountMinor,
          reviewed ? "Confirmed" : e.status.equals("PENDING") ? "Pending" : "Provisional",
          owned ? e.source : null,
          split || bucket == null ? null : bucket.key(),
          split ? "Split" : bucket == null ? null : categoryLabel(bucket), issue,
          owned && reviewed ? spend : null, owned && reviewed ? income : null,
          split ? e.reference : null, original == null ? null : original.id,
          original == null ? null : original.reference, List.copyOf(allocated)));
    }
    boolean evidence = coverage || confirmed;
    var summary = new Observed(dates, effective.size(), unresolved, coverage, activity.size(),
        evidence ? spent : null, evidence ? earned : null);
    return new Window(summary, Set.copyOf(effective.keySet()), List.copyOf(rows), List.copyOf(grouped.values()));
  }

  private Map<String, LedgerEntry> refundSources(List<LedgerEntry> activity, Set<String> accountIds) {
    var ids = activity.stream().filter(LedgerService::isReversalRelationship)
        .map(row -> row.linkedEntryId).filter(Objects::nonNull).distinct().toList();
    if (ids.isEmpty()) return Map.of();
    return entries.findByIdInAndAccountIdIn(ids, accountIds).stream()
        .collect(Collectors.toMap(row -> row.id, row -> row));
  }

  private String categoryLabel(Category category) {
    return category.group() + (category.subcategory().isBlank() ? "" : " / " + category.subcategory());
  }

  private Category unallocated() {
    return new Category("unallocated","unallocated","Unallocated spending","","",0);
  }

  private Category addSpend(Map<String,Category> grouped, Category category, long spend) {
    var bucket = category == null ? unallocated() : category;
    grouped.compute(bucket.key(), (key, previous) ->
        new Category(key,bucket.groupKey(),bucket.group(),bucket.category(),bucket.subcategory(),
            sum(previous == null ? 0 : previous.spendMinor(),spend)));
    return bucket;
  }

  private Category category(String categoryId, Map<String, ActivityReviewService.Category> taxonomy) {
    var leaf = categoryId == null ? null : taxonomy.get(categoryId);
    if (leaf == null) return null;
    var parent = leaf.parentId() == null ? null : taxonomy.get(leaf.parentId());
    if (parent != null) return new Category(leaf.id(), parent.id(), parent.name(), parent.name(), leaf.name(), 0);
    return new Category(leaf.id(), leaf.id(), leaf.name(), leaf.name(), "", 0);
  }

  private List<Group> groups(List<Category> categories) {
    var totals = new LinkedHashMap<String, Group>();
    categories.forEach(c -> totals.compute(c.groupKey(), (key, previous) ->
        new Group(key, c.group(), sum(previous == null ? 0 : previous.spendMinor(), c.spendMinor()))));
    return List.copyOf(totals.values());
  }

  private Comparison compare(Range dates, Window current, List<LedgerAccount> sourceAccounts,
      Map<String, ActivityReviewService.Category> taxonomy, boolean owned) {
    if (dates == null || dates.from().minusDays(dates.days()).getYear() < 2000)
      return new Comparison(null, null, null, "An equal-length earlier window is unavailable.");
    var prior = new Range(dates.from().minusDays(dates.days()), dates.from().minusDays(1));
    Window previous;
    try {
      previous = observe(prior, sourceAccounts, taxonomy, owned, false);
    } catch (TooMuchActivity limit) {
      return new Comparison(null, null, null, "Comparison withheld because the earlier period exceeds the activity limit.");
    }
    var a = current.summary();
    var b = previous.summary();
    if (a.reconciledCoverage() && b.reconciledCoverage() && a.unresolved() == 0 && b.unresolved() == 0
        && current.accountIds().equals(previous.accountIds()))
      return new Comparison(b, sum(a.spentMinor(), -b.spentMinor()), sum(a.incomeMinor(), -b.incomeMinor()),
          "Change in recorded reviewed activity across equal-length windows with matching reconciled accounts.");
    return new Comparison(b, null, null,
        "Comparison withheld because the windows lack matching reconciled accounts or resolved evidence.");
  }

  private List<Account> balances(Scope scope, LocalDate through) {
    var position = scope == Scope.OWNED ? ledger.ownedPosition(through) : ledger.sharedPosition(through);
    return position.accounts().stream().map(a -> new Account(a.id(), a.name(), a.kind(),
        a.openingDate(), a.bookedMinor(), a.pendingDebitMinor(),
        a.reconciledDate() != null && !a.reconciledDate().isAfter(through) ? a.reconciledDate() : null,
        scope == Scope.OWNED ? a.source() : "Shared ledger account")).toList();
  }

  private Section<Budget> budget(boolean owned, List<BudgetService.Period> saved, Range selected, Observed actuals) {
    if (!owned) return new Section<>("Budgets are unavailable in Shared accounts.", null);
    var match = saved.stream().filter(p -> p.start().equals(selected.from())
        && p.end().minusDays(1).equals(selected.to())).findFirst();
    if (match.isEmpty()) return new Section<>("No saved budget matches these exact dates.", null);
    var p = match.get();
    LocalDate through = actuals.range() == null ? null : actuals.range().to();
    var b = budgets.reportThrough(p.id(), through);
    boolean observed = actuals.spentMinor() != null;
    var rows = b.rows().stream().sorted(Comparator.comparing(BudgetService.Row::categoryId))
        .map(row -> new BudgetRow(row.categoryId(), row.name(), row.originalMinor(), row.allocatedMinor(),
            row.rolloverMinor(), observed ? row.actualMinor() : null, observed ? row.varianceMinor() : null,
            observed ? row.remainingMinor() : null)).toList();
    var warnings = new ArrayList<>(b.warnings());
    if (!observed) warnings.add("Variance is unavailable until there is reviewed activity or reconciled coverage.");
    return new Section<>(null, new Budget(through, p.revision(), p.incomeMinor(),
        b.allocatedMinor(), observed ? b.actualMinor() : null, b.unresolved(), rows, List.copyOf(warnings)));
  }

  private Section<List<Commitment>> recurring(boolean owned, Range selected) {
    if (!owned) return new Section<>("Recurring commitments are unavailable in Shared accounts.", null);
    try {
      var rows = commitments.financialPeriod(selected.from(), selected.to().plusDays(1));
      if (rows.size() > MAX_OUTPUT_ROWS) return new Section<>("Too many commitments; choose a shorter period.", null);
      return new Section<>(null, rows.stream().map(row -> {
        var o = row.occurrence();
        return new Commitment(o.name(), row.dueDate(), row.paymentDate(), o.direction(),
            o.state(), o.certainty(), o.amountType(), o.amountMinor(), o.actualMinor(), o.warnings());
      }).toList());
    } catch (IllegalArgumentException unavailable) {
      return new Section<>("Recurring commitment source evidence is unavailable for this period.", null);
    }
  }

  private Section<Savings> savings(boolean owned, Range actuals, LocalDate today) {
    if (!owned) return new Section<>("Savings reservations are unavailable in Shared accounts.", null);
    if (actuals == null || !today.equals(actuals.to()))
      return new Section<>("Savings reservations are available for the current date only.", null);
    try {
      var workspace = goals.get();
      var rows = workspace.rows().stream().filter(row -> !row.goal().cancelled()).map(row ->
          new Goal(row.goal().name(), row.goal().dueDate(), row.remainingReservedMinor(), row.gapMinor())).toList();
      if (rows.isEmpty()) return new Section<>("No active savings or irregular-cost goals are recorded.", null);
      return new Section<>(null, new Savings(today, workspace.reservedMinor(), rows, workspace.warnings()));
    } catch (IllegalArgumentException unavailable) {
      return new Section<>("Savings reservation source evidence is unavailable.", null);
    }
  }

  private String fingerprint(Report report) {
    try {
      var bytes = json.writeValueAsBytes(List.of(AccessContext.userId(), AccessContext.actor().revision(), report));
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (IOException | NoSuchAlgorithmException failure) {
      throw new IllegalStateException("Could not verify report evidence.", failure);
    }
  }

  private static long sum(long left, long right) {
    long value = Math.addExact(left, right);
    if (value < -9_007_199_254_740_991L || value > 9_007_199_254_740_991L)
      throw new IllegalArgumentException("The selected period exceeds the supported financial range.");
    return value;
  }
}
