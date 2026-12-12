package com.householdfinance.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.ledger.CommitmentService.CashLine;
import com.householdfinance.ledger.CommitmentService.Occurrence;
import com.householdfinance.ledger.CommitmentService.Point;
import com.householdfinance.ledger.DebtService.StatementEvidence;
import com.householdfinance.ledger.LedgerService.AccountView;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Read-only calculations on the current actor's accounts, inside the inbox transaction. */
@Service
public class MoneyRiskProjection {
  public record Result(boolean hasAccounts, String problem, List<Finding> findings) {}

  public record Finding(String key, String fingerprint, Risk risk) {}

  public record Risk(String kind, String title, String account, LocalDate date, Long lowMinor,
      Long gapMinor, List<String> details, List<String> links) {}

  private final LedgerService ledger;
  private final ActivityReviewService review;
  private final DebtService debts;
  private final CommitmentService commitments;
  private final ObjectMapper json;

  public MoneyRiskProjection(LedgerService ledger, ActivityReviewService review, DebtService debts,
      CommitmentService commitments, ObjectMapper json) {
    this.ledger = ledger;
    this.review = review;
    this.debts = debts;
    this.commitments = commitments;
    this.json = json;
  }

  public Result calculate(LocalDate today, int horizonDays, long bufferMinor) {
    AccessContext.requireRead();
    if (horizonDays < 1 || horizonDays > 90 || bufferMinor < 0)
      throw new IllegalArgumentException("Choose a horizon of 1 to 90 days and a nonnegative buffer");
    var owned = new LinkedHashMap<String, AccountView>();
    ledger.ownedPosition(today).accounts().forEach(a -> owned.put(a.id(), a));
    if (owned.isEmpty()) return new Result(false, null, List.of());

    var findings = new ArrayList<Finding>();
    var activity = review.queue(null, LocalDate.of(1900, 1, 1), today, null, null).stream()
        .filter(i -> !i.issues().isEmpty())
        .collect(Collectors.groupingBy(ActivityReviewService.Item::accountId));
    var statements = new LinkedHashMap<String, StatementEvidence>();
    var byAccount = new HashMap<String, StatementEvidence>();
    for (var s : debts.riskStatements(today, owned)) {
      statements.put("debt:" + s.debtId(), s);
      byAccount.put(s.terms().accountId(), s);
    }
    var sources = new HashMap<String, String>();
    for (var a : owned.values()) {
      var items = activity.getOrDefault(a.id(), List.of());
      sources.put(a.id(), evidence(findings, a, items, byAccount.get(a.id()), today));
    }

    boolean missingClose = statements.values().stream().anyMatch(s -> s.differenceMinor() == null);
    var checked = missingClose ? new CommitmentService.CheckedOutlook(null, List.of(), List.of())
        : commitments.riskOutlook(today, today.plusDays(horizonDays));
    checked.overdueIncome().stream()
        .collect(Collectors.groupingBy(Occurrence::accountId, LinkedHashMap::new, Collectors.toList()))
        .forEach((id, missed) -> {
          var details = missed.stream().map(o -> o.name() + " expected on " + o.date() + " for "
              + euro(o.amountMinor()) + " is excluded. Match it or update the expected date.").toList();
          var amounts = missed.stream().map(o -> List.of(o.id(), o.date(), o.amountMinor())).toList();
          findings.add(finding(id, "income", hash(amounts), new Risk("EVIDENCE",
              "Expected income is overdue", owned.get(id).name(), missed.getFirst().date(), null,
              null, details, List.of("forecast", "review"))));
        });
    var included = new HashSet<String>();
    var firstDays = new HashMap<String, Point>();
    var events = new HashMap<String, Occurrence>();
    var forecast = new Forecast(today, bufferMinor, events, statements, sources);
    String problem = null;
    if (missingClose) {
      problem = "A debt statement predates its account opening. Check the opening date in Money position.";
    } else if (!checked.broken().isEmpty()) {
      problem = "Cash projections are unavailable. Review changed activity matches in Plan ahead.";
      for (var o : checked.broken()) {
        var a = owned.get(o.accountId());
        findings.add(finding(a.id(), "match/" + o.id(), hash(o, sources.get(a.id())),
            new Risk("EVIDENCE", "Review a changed match", a.name(), o.date(), null, null,
                List.of(o.name() + " due " + o.date() + " for " + euro(o.amountMinor())
                    + " no longer matches the linked activity. Check the link in Plan ahead."),
                List.of("forecast", "review"))));
      }
    } else {
      var outlook = checked.outlook();
      outlook.occurrences().forEach(o -> events.put(o.id(), o));
      for (var line : outlook.accounts()) {
        firstDays.put(line.id(), line.days().getFirst());
        episodes(findings, included, owned.get(line.id()), line, forecast);
      }
    }

    // An overdue minimum needs attention even if cash is sufficient or projection failed.
    for (var s : statements.values()) {
      if (included.contains(s.debtId()) || !overdue(s, today)) continue;
      var payer = owned.get(s.terms().paymentAccountId());
      var details = new ArrayList<String>();
      details.add(cardDetail(s, today));
      var first = firstDays.get(payer.id());
      if (first == null) {
        details.add("Cash coverage is unknown until the projection is repaired.");
      } else {
        details.add(opening(payer) + " " + freshness(payer));
        var due = forecast.causes(first).stream().filter(o -> !o.date().isAfter(today)).toList();
        coverage(details, payer.id(), first, due, forecast);
      }
      details.add("Check the payment and link both booked entries in Review & reconcile.");
      findings.add(finding(payer.id(), "card/" + s.debtId() + "/" + s.statement().end(),
          hash(sources.get(payer.id()), sources.get(s.terms().accountId()), details),
          new Risk("CARD", "Card minimum overdue or payment unlinked", payer.name(),
              s.statement().due(), null, null, List.copyOf(details), List.of("debts", "review"))));
    }
    return new Result(true, problem, List.copyOf(findings));
  }

  /** One evidence item per account. A quiet decision must not hide a different unresolved row. */
  private String evidence(List<Finding> findings, AccountView a, List<ActivityReviewService.Item> items,
      StatementEvidence s, LocalDate today) {
    boolean cash = a.kind().equals("CASH");
    LocalDate date = a.reconciledDate() == null ? a.openingDate() : a.reconciledDate();
    boolean old = cash ? date.isBefore(today.minusDays(30))
        : s != null && s.statement().end().isBefore(today.minusDays(45));
    var rows = items.stream().map(i -> {
      var e = i.entry();
      return List.of(e.id, e.date, e.amountMinor, e.status, i.issues());
    }).toList();
    // Sharing increments the ledger revision even when none of the evidence changes.
    String material = hash(a.openingDate(), a.bookedMinor(), a.pendingDebitMinor(), a.reconciledDate(),
        cash && a.reconciled(), rows, old, s == null ? null : s.statement(), s == null ? null :
            Arrays.asList(s.terms().paymentAccountId(), s.differenceMinor(), s.reconciled(), s.pending(),
                s.paidMinor(), Objects.toString(s.minimumMinor(), "unknown")));

    var details = new ArrayList<String>();
    var links = new LinkedHashSet<String>();
    if (cash && !a.reconciled()) {
      details.add(freshness(a) + " Compare the booked balance with a current statement.");
      if (old) details.add("The last opening or reconciled balance is more than 30 days old.");
      links.add("money");
    } else if (!cash) {
      if (s == null) {
        details.add("No debt statement is available. Repayment dates and amounts are unknown.");
      } else {
        date = s.statement().end();
        if (old) details.add("The latest statement is more than 45 days old.");
        if (!s.statement().complete()) details.add("Statement components are incomplete.");
        if (s.terms().kind().equals("CARD") && s.minimumMinor() == null)
          details.add("The minimum is unknown. Check the card statement.");
        if (s.differenceMinor() == null)
          details.add("Statement close " + date + " precedes the account opening on " + a.openingDate()
              + ". Check both dates in Money position.");
        else if (s.differenceMinor() != 0)
          details.add("The statement and ledger differ by " + euro(Math.abs(s.differenceMinor())) + ".");
        if (!s.reconciled() || s.pending())
          details.add("Check the closing balance and any pending activity for " + date + ".");
      }
      if (!details.isEmpty()) links.addAll(List.of("debts", "money"));
    }
    if (!items.isEmpty()) {
      var first = items.stream().map(i -> i.entry().date).min(LocalDate::compareTo).orElseThrow();
      if (details.isEmpty()) date = first;
      details.add(items.size() + (items.size() == 1 ? " item needs" : " items need")
          + " review. Earliest activity " + first + ". Pending items " + a.pendingEntries() + ".");
      links.add("review");
    }
    if (!details.isEmpty()) {
      if (cash) details.add(opening(a));
      String title = links.contains("debts") ? "Check debt statement evidence"
          : links.contains("money") ? "Check the cash balance" : "Review unresolved activity";
      findings.add(finding(a.id(), "evidence", material, new Risk("EVIDENCE", title, a.name(),
          date, null, null, List.copyOf(details), List.copyOf(links))));
    }
    return material;
  }

  private static String opening(AccountView a) {
    return "Booked " + euro(a.bookedMinor()) + " − pending debits " + euro(a.pendingDebitMinor())
        + " = opening cash " + euro(a.bookedMinor() - a.pendingDebitMinor()) + ".";
  }

  private static String freshness(AccountView a) {
    if (a.reconciled()) return "Reconciled on " + a.reconciledDate() + ".";
    if (a.reconciledDate() == null)
      return "No reconciliation since the opening balance on " + a.openingDate() + ".";
    return "Last reconciled on " + a.reconciledDate() + ". Current balance unverified.";
  }

  private static boolean overdue(StatementEvidence s, LocalDate today) {
    return s.minimumMinor() != null && s.minimumMinor() > 0 && s.statement().due().isBefore(today);
  }

  private static String cardDetail(StatementEvidence s, LocalDate today) {
    var statement = s.statement();
    String minimum = s.minimumMinor() == null ? "Minimum unknown. Check the statement."
        : "Minimum " + euro(LedgerService.money(statement.minimumEuro())) + ", remaining "
            + euro(s.minimumMinor()) + (overdue(s, today) ? " overdue or unlinked" : "")
            + ". The remaining minimum is included in the statement amount.";
    return s.terms().name() + " statement on " + statement.end() + " for "
        + euro(LedgerService.money(statement.balanceEuro())) + ", due " + statement.due()
        + ". Confirmed linked payments " + euro(s.paidMinor()) + ". " + minimum
        + (statement.end().isBefore(today.minusDays(45)) ? " Statement over 45 days old." : "")
        + (s.reconciled() && !s.pending() && statement.complete() && s.differenceMinor() == 0
            ? " Statement reconciled." : " Statement needs review.");
  }

  private record Forecast(LocalDate today, long buffer, Map<String, Occurrence> events,
      Map<String, StatementEvidence> statements, Map<String, String> sources) {
    List<Occurrence> causes(Point p) {
      return p.occurrences().stream().map(events::get)
          .sorted(Comparator.comparing(Occurrence::date).thenComparing(Occurrence::id)).toList();
    }
    StatementEvidence card(Occurrence o) {
      var s = statements.get(o.scheduleId());
      return s != null && s.terms().kind().equals("CARD") ? s : null;
    }
  }

  // Opening cash and each day's pre-income low form one episode until the account recovers.
  // Use actual occurrence identities and dates in the hash, never rolling projection dates.
  private void episodes(List<Finding> out, Set<String> included, AccountView a, CashLine line,
      Forecast forecast) {
    int first = -1;
    String trail = forecast.sources().get(a.id());
    for (int i = 0; i < line.days().size(); i++) {
      var p = line.days().get(i);
      for (var o : forecast.causes(p)) {
        var s = forecast.statements().get(o.scheduleId());
        trail = hash(trail, o.id(), o.date(), o.name(), o.amountMinor(), o.direction(), o.certainty(),
            o.amountType(), o.counterpartId(), o.entryId(),
            excluded(o, forecast.today()), s != null && overdue(s, forecast.today()),
            s == null ? null : forecast.sources().get(s.terms().accountId()));
      }
      if (first < 0 && p.lowMinor() < forecast.buffer()) first = i;
      if (first >= 0 && (p.closingMinor() >= forecast.buffer() || i == line.days().size() - 1)) {
        var days = line.days().subList(first, i + 1);
        var low = days.stream().min(Comparator.comparingLong(Point::lowMinor)).orElseThrow();
        boolean opening = first == 0 && line.startingMinor() < forecast.buffer();
        String cause = opening ? "opening" : trigger(a.id(), days.getFirst(), forecast);
        LocalDate breach = opening || !forecast.events().get(cause).date().isAfter(forecast.today())
            ? forecast.today() : days.getFirst().date();
        var risk = explain(a, line, days, low, breach, forecast, included);
        out.add(finding(a.id(), "cash/" + cause, hash(trail, low.lowMinor(), forecast.buffer()), risk));
        first = -1;
      }
    }
  }

  private static String trigger(String account, Point p, Forecast forecast) {
    long balance = p.openingMinor();
    for (var o : forecast.causes(p)) {
      if (!debit(account, o)) continue;
      balance -= o.amountMinor();
      if (balance < forecast.buffer()) return o.id();
    }
    throw new IllegalStateException("Forecast causes do not explain the cash shortfall");
  }

  private static boolean debit(String account, Occurrence o) {
    return account.equals(o.accountId()) && !o.direction().equals("INCOME");
  }

  private static boolean excluded(Occurrence o, LocalDate today) {
    return o.direction().equals("INCOME") && !o.state().equals("MATCHED")
        && (!o.certainty().equals("EXPECTED") || o.date().isBefore(today));
  }

  private static Risk explain(AccountView a, CashLine line, List<Point> days, Point low,
      LocalDate breach, Forecast f, Set<String> included) {
    var details = new ArrayList<String>();
    var links = new LinkedHashSet<>(List.of("forecast", "money"));
    details.add(opening(a) + " " + freshness(a));
    var first = days.getFirst();
    if (first.date().equals(f.today().plusDays(1))) {
      details.add("The first forecast day combines overdue items, today and tomorrow. "
          + "All outgoings precede income.");
    } else {
      var prior = line.days().stream().takeWhile(d -> d.date().isBefore(first.date())).toList();
      long expenses = prior.stream().mapToLong(Point::expensesMinor).sum();
      long income = prior.stream().mapToLong(Point::incomeMinor).sum();
      details.add("Before " + first.date() + ", " + euro(line.startingMinor()) + " − "
          + euro(expenses) + " out + " + euro(income) + " in = " + euro(first.openingMinor()) + ".");
    }
    LocalDate oldestOverdue = null;
    boolean minimumRisk = false;
    for (var p : days) {
      if (p.occurrences().isEmpty()) continue;
      var causes = f.causes(p);
      for (var o : causes) {
        String role = excluded(o, f.today()) ? "Excluded income" : debit(a.id(), o) ? "Out" : "In";
        details.add(role + " on " + o.date() + " · " + o.name() + " " + euro(o.amountMinor())
            + (o.amountType().equals("ESTIMATED") ? " (estimate)" : "")
            + (o.date().isBefore(f.today()) ? " (past due)" : ""));
        if (f.statements().containsKey(o.scheduleId())) links.add("debts");
        var s = f.card(o);
        if (s != null) {
          included.add(s.debtId());
          details.add(cardDetail(s, f.today()));
          if (overdue(s, f.today()) && oldestOverdue == null) oldestOverdue = s.statement().due();
        }
      }
      minimumRisk |= coverage(details, a.id(), p, causes, f);
      details.add(p.date() + " · " + euro(p.openingMinor()) + " − " + euro(p.expensesMinor())
          + " out = " + euro(p.lowMinor()) + " before income. Adding " + euro(p.incomeMinor())
          + " leaves " + euro(p.closingMinor()) + ".");
    }
    LocalDate lowDate = low.lowMinor() == line.startingMinor() && breach.equals(f.today())
        ? f.today() : low.date();
    long gap = Math.subtractExact(f.buffer(), low.lowMinor());
    if (gap > 9_007_199_254_740_991L)
      throw new IllegalArgumentException("Cash gap exceeds the supported planning range");
    details.add("First below buffer on " + breach + ". Lowest cash " + euro(low.lowMinor()) + " on "
        + lowDate + ". Gap to " + euro(f.buffer()) + " buffer is " + euro(gap) + ".");
    boolean negative = low.lowMinor() < 0;
    String title = negative ? "Cash falls below zero" : "Cash falls below your buffer";
    if (oldestOverdue != null || minimumRisk) {
      title += oldestOverdue != null ? " · Overdue card minimum" : " · Card minimums at risk";
      links.add("review");
    }
    return new Risk(negative ? "CASH" : "BUFFER", title, a.name(), oldestOverdue == null ? breach : oldestOverdue,
        low.lowMinor(), gap, List.copyOf(details), List.copyOf(links));
  }

  /** Compare pooled minima with cash before income, without adding minima to the forecast. */
  private static boolean coverage(List<String> details, String account, Point p,
      List<Occurrence> causes, Forecast f) {
    var debits = causes.stream().filter(o -> debit(account, o)).toList();
    if (debits.stream().noneMatch(o -> f.card(o) != null)) return false;
    boolean uncovered = false;
    long available = p.openingMinor();
    // The first bucket mixes dates. Assess cards due through today before reserving tomorrow.
    for (boolean future : List.of(false, true)) {
      long other = 0, statements = 0, minimum = 0;
      boolean unknown = false;
      for (var o : debits) {
        if (o.date().isAfter(f.today()) != future) continue;
        var card = f.card(o);
        if (card == null) other += o.amountMinor();
        else {
          statements += o.amountMinor();
          if (card.minimumMinor() == null) unknown = true;
          else minimum += card.minimumMinor();
        }
      }
      if (statements > 0) {
        long cash = Math.max(0, available - other);
        long gap = Math.max(0, minimum - cash);
        String when = future ? "Conservative forecast for " + p.date() : "Due through today";
        details.add(when + " · " + euro(available) + " before income − " + euro(other)
            + " other outgoings = " + euro(available - other) + ". " + euro(cash)
            + " available for card minimums. "
            + "Known minimums total " + euro(minimum) + ". "
            + (gap > 0 ? "Uncovered minimums total " + euro(gap) + "."
                : unknown ? "" : "No gap on known minimums.")
            + (unknown ? " At least one minimum is unknown. Coverage is uncertain." : ""));
        uncovered |= gap > 0;
      }
      available -= other + statements;
    }
    return uncovered;
  }

  private String hash(Object... inputs) {
    try {
      return HexFormat.of().formatHex(
          MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(inputs)));
    } catch (NoSuchAlgorithmException | JsonProcessingException ex) {
      throw new IllegalStateException("Cannot identify a risk occurrence", ex);
    }
  }

  private Finding finding(String accountId, String cause, String material, Risk risk) {
    String key = hash(AccessContext.userId(), accountId, cause);
    return new Finding(key, hash(key, material), risk);
  }

  private static String euro(long minor) {
    return (minor < 0 ? "-€" : "€") + BigDecimal.valueOf(minor, 2).abs().toPlainString();
  }
}
