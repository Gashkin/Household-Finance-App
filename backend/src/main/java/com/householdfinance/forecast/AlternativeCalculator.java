package com.householdfinance.forecast;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.ledger.CommitmentService;
import com.householdfinance.ledger.CommitmentService.CashLine;
import com.householdfinance.ledger.CommitmentService.Occurrence;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Rebuild both sides of each comparison from a single permission-checked source read. */
@Service
@Transactional(readOnly = true)
public class AlternativeCalculator {
  public record Assumption(String action, String target, Long amountMinor, LocalDate date,
                           String label, String direction) {}
  public record Target(String id, String kind, String label) {}
  public record Sources(LocalDate start, LocalDate end, List<Target> targets, List<String> warnings) {}
  public record Summary(long closingMinor, long lowestMinor, LocalDate shortfallDate) {}
  public record AccountComparison(String id, String name, Summary baseline, Summary scenario) {}
  public record Comparison(Summary baseline, Summary scenario, List<AccountComparison> accounts) {}
  public record Result(Comparison comparison, String fingerprint, List<String> warnings) {}

  private static final String LOST = "A source is unavailable or no longer editable. Remove the affected assumption.";
  private static final long LIMIT = 1_000_000_000_000L;
  private final ForecastService forecasts;
  private final CommitmentService commitments;
  private final ObjectMapper json;

  public AlternativeCalculator(ForecastService forecasts, CommitmentService commitments, ObjectMapper json) {
    this.forecasts = forecasts;
    this.commitments = commitments;
    this.json = json;
  }

  private static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(message);
  }

  public static void validate(String basis, List<Assumption> assumptions) {
    require("FORECAST".equals(basis) || "OUTLOOK".equals(basis), "Choose a scenario basis.");
    require(assumptions != null && assumptions.size() <= 50, "Use up to 50 assumptions.");
    Set<String> edited = new HashSet<>();
    for (Assumption a : assumptions) {
      require(a != null && a.action() != null, "Choose an assumption action.");
      boolean add = a.action().equals("ADD");
      boolean account = a.action().equals("FIXED") || a.action().equals("RELATIVE");
      boolean needsAmount = add || account || a.action().equals("REPLACE");
      boolean needsTarget = !add || basis.equals("OUTLOOK");
      require(add || account || Set.of("REPLACE","MOVE","CANCEL").contains(a.action()), "Unknown assumption action.");
      require(!account || basis.equals("OUTLOOK"), "Choose account outlook for an opening adjustment.");
      if (needsTarget) {
        require(a.target() != null && !a.target().isBlank() && a.target().length() <= 160, "Choose a current target.");
        require(add || edited.add(a.target()), "Competing changes target the same source. Keep one.");
      } else require(a.target() == null, "A new forecast event has no existing target.");
      require(needsAmount == (a.amountMinor() != null), "Enter an amount only for an amount adjustment.");
      if (needsAmount) require(a.amountMinor() >= -LIMIT && a.amountMinor() <= LIMIT
          && (account || a.amountMinor() > 0), "Amount is outside the planning range.");
      require((add || a.action().equals("MOVE")) == (a.date() != null), "Choose a date for new or moved events.");
      if (add) {
        require(a.label() != null && !a.label().isBlank() && a.label().length() <= 100, "Enter an event name of up to 100 characters.");
        require("EXPENSE".equals(a.direction()) || "INCOME".equals(a.direction()), "Choose income or expense.");
      } else require(a.label() == null && a.direction() == null, "Existing events retain their name and direction.");
    }
  }

  private record Evidence(Sources sources, ForecastService.View plan, CommitmentService.Outlook outlook) {}

  private Evidence evidence(String basis) {
    if ("FORECAST".equals(basis)) {
      var workspace = forecasts.get();
      var plan = workspace.plan();
      require(plan != null, "A permitted saved forecast is required.");
      var inputs = plan.inputs();
      List<Target> targets = inputs.events().stream().filter(e -> !e.date().isBefore(workspace.today()))
          .map(e -> new Target(e.id(), "EVENT", e.label() + " · " + e.date())).toList();
      List<String> warnings = new ArrayList<>(plan.warnings());
      if (inputs.baseline().mode().equals("MANUAL"))
        warnings.add("Manual starting estimate dated " + inputs.baseline().date() + ".");
      return new Evidence(new Sources(inputs.baseline().date(), inputs.endDate(), targets, warnings), plan, null);
    }
    require("OUTLOOK".equals(basis), "Choose a scenario basis.");
    LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
    var outlook = commitments.outlook(today, today.plusMonths(6), false, false);
    List<Target> targets = new ArrayList<>();
    for (var account : outlook.accounts()) targets.add(new Target(account.id(), "ACCOUNT", account.name()));
    for (var o : outlook.occurrences()) {
      if (!o.scheduleId().startsWith("debt:") && !o.suppressed() && o.entryId() == null
          && o.state().equals("UPCOMING") && !o.date().isBefore(today))
        targets.add(new Target(o.id(), "EVENT", o.name() + " · " + o.date()));
    }
    return new Evidence(new Sources(today, outlook.end(), targets, outlook.warnings()), null, outlook);
  }

  public Sources sources(String basis) { return evidence(basis).sources(); }

  public Result evaluate(String basis, List<Assumption> assumptions) {
    validate(basis, assumptions);
    Evidence evidence = evidence(basis);
    Sources sources = evidence.sources();
    LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
    Map<String,String> kinds = new HashMap<>();
    sources.targets().forEach(t -> kinds.put(t.id(), t.kind()));
    for (var a : assumptions) {
      if (a.date() != null) require(a.date().isAfter(sources.start()) && !a.date().isAfter(sources.end())
          && !a.date().isBefore(today), "Choose a current date inside the projection period.");
      if (a.target() != null) {
        String kind = switch (a.action()) {
          case "ADD", "RELATIVE", "FIXED" -> "ACCOUNT";
          default -> "EVENT";
        };
        require(kind.equals(kinds.get(a.target())), LOST);
      }
    }
    return evidence.plan() == null ? outlook(evidence.outlook(), assumptions) : forecast(evidence, assumptions, today);
  }

  private Result forecast(Evidence evidence, List<Assumption> assumptions, LocalDate today) {
    var plan = evidence.plan();
    var inputs = plan.inputs();
    require((inputs.baseline().mode().equals("MANUAL") || plan.currentDecisionReady()) && !inputs.endDate().isBefore(today),
        "The forecast starting evidence or horizon needs refreshing. Reopen after updating the saved forecast.");
    Map<String,ForecastService.Event> events = new LinkedHashMap<>();
    inputs.events().forEach(e -> events.put(e.id(), e));
    int added = 0;
    for (var a : assumptions) {
      if (a.action().equals("ADD")) {
        String id = "alternative:" + added++;
        events.put(id, new ForecastService.Event(id, a.date(), a.label(), a.direction(), "EXPECTED", a.amountMinor(), "Scenario assumption"));
      } else {
        var old = events.remove(a.target());
        if (!a.action().equals("CANCEL")) events.put(old.id(), new ForecastService.Event(old.id(),
            a.date() == null ? old.date() : a.date(), old.label(), old.direction(), old.certainty(),
            a.amountMinor() == null ? old.amountMinor() : a.amountMinor(), old.source()));
      }
    }
    var changed = forecasts.projection(inputs, List.copyOf(events.values()), false);
    var comparison = new Comparison(summary(plan.projection()), summary(changed), List.of());
    return new Result(comparison, fingerprint(List.of(plan.revision(), plan.updatedAt(), today)), evidence.sources().warnings());
  }

  private Result outlook(CommitmentService.Outlook base, List<Assumption> assumptions) {
    require(!base.accounts().isEmpty(), "A permitted cash account is required.");
    Map<String,Occurrence> rows = new LinkedHashMap<>();
    base.occurrences().forEach(o -> rows.put(o.id(), o));
    Map<String,Long> openings = new TreeMap<>();
    base.accounts().forEach(a -> openings.put(a.id(), a.startingMinor()));
    Map<String,Long> deltas = new LinkedHashMap<>();
    int added = 0;
    for (var a : assumptions) {
      switch (a.action()) {
        case "FIXED", "RELATIVE" -> {
          long opening = openings.get(a.target());
          long delta = a.action().equals("FIXED") ? a.amountMinor() - opening : a.amountMinor();
          long result = opening + delta;
          require(result >= -9_007_199_254_740_991L && result <= 9_007_199_254_740_991L, "Amount exceeds the planning range.");
          deltas.put(a.target(), delta);
        }
        case "ADD" -> {
          String id = "alternative:" + added++;
          rows.put(id, new Occurrence(id, id, a.date(), a.date(), a.label(), a.target(), null, a.direction(),
              "EXPECTED", "FIXED", a.amountMinor(), null, "UPCOMING", null, null, false, List.of()));
        }
        case "CANCEL" -> rows.remove(a.target());
        default -> {
          var o = rows.get(a.target());
          rows.put(o.id(), new Occurrence(o.id(), o.scheduleId(), o.nominalDate(), a.date() == null ? o.date() : a.date(),
              o.name(), o.accountId(), o.categoryId(), o.direction(), o.certainty(), o.amountType(),
              a.amountMinor() == null ? o.amountMinor() : a.amountMinor(), o.counterpartId(), o.state(),
              o.entryId(), o.actualMinor(), o.suppressed(), o.warnings()));
        }
      }
    }
    var changed = commitments.alternativeOutlook(base, deltas, List.copyOf(rows.values()));
    Map<String,Summary> changedAccounts = new HashMap<>();
    changed.accounts().forEach(account -> changedAccounts.put(account.id(), summary(account)));
    var accounts = base.accounts().stream().map(account -> new AccountComparison(account.id(), account.name(),
        summary(account), changedAccounts.get(account.id()))).toList();
    var comparison = new Comparison(summary(base.household()), summary(changed.household()), accounts);
    var ordered = base.occurrences().stream().sorted(Comparator.comparing(Occurrence::id)).toList();
    String hash = fingerprint(List.of(base.baseline(), base.end(), openings, ordered, base.currentEvidence()));
    return new Result(comparison, hash, base.warnings());
  }

  private static Summary summary(ForecastService.Projection p) {
    return new Summary(p.closingMinor(), p.lowestMinor(), p.shortfallDate());
  }

  private static Summary summary(CashLine p) {
    return new Summary(p.closingMinor(), p.lowestMinor(), p.shortfallDate());
  }

  private String fingerprint(Object value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
    } catch (java.security.NoSuchAlgorithmException | com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException("Cannot fingerprint scenario sources", e);
    }
  }
}
