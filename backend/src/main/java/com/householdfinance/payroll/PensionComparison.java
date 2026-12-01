package com.householdfinance.payroll;

import com.householdfinance.plans.DecisionPlanService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;

/** Illustrative 2026 Irish employee pension relief, in integer EUR cents. */
public final class PensionComparison {
  private PensionComparison() {}

  static final String LIMITS = "https://www.revenue.ie/en/jobs-and-pensions/pension/relief/tax-relief-limits.aspx";
  static final String RELIEF = "https://www.revenue.ie/en/jobs-and-pensions/pension/relief/index.aspx";
  static final String RATES = "https://www.revenue.ie/en/personal-tax-credits-reliefs-and-exemptions/tax-relief-charts/index.aspx?year=2026";
  static final LocalDate RULES_PUBLISHED = LocalDate.of(2026, 10, 15);
  static final long EARNINGS_LIMIT = 11_500_000;
  // Bound accepted values below JavaScript's exact integer range and keep percent products safe.
  private static final long MAX_INPUT = 100_000_000_000L;

  public record Input(String slipId, Long revision, LocalDate asOf, String certainty, Integer age,
      Long earningsMinor, Long priorMinor, Long extraMinor, Integer rate, String source) {}
  public record Result(long capMinor, long eligibleMinor, long reliefMinor, long immediateCostMinor,
      long estimatedCostMinor, String formula, String limitations) {}

  static Result estimate(Input input) {
    require(input != null && input.slipId() != null && !input.slipId().isBlank()
        && input.slipId().length() <= 36 && input.revision() != null && input.revision() >= 1,
        "Choose a saved payslip and reload its latest revision.");
    require(input.asOf() != null && input.asOf().getYear() == 2026
        && !input.asOf().isAfter(DecisionPlanService.today()), "Choose an observation date in 2026, today or earlier.");
    require(input.certainty() != null && Set.of("ESTIMATED", "CONFIRMED").contains(input.certainty()),
        "Mark your assumptions as estimated or confirmed.");
    require(input.source() != null && !input.source().isBlank() && input.source().length() <= 240,
        "Describe the source of the assumptions in 1–240 characters.");
    require(input.age() != null && input.age() >= 0 && input.age() <= 120, "Enter age during the tax year.");
    require(validMoney(input.earningsMinor()) && validMoney(input.priorMinor()) && validMoney(input.extraMinor())
        && input.extraMinor() > 0, "Enter non-negative whole cents and a positive extra contribution.");
    require(input.rate() != null && Set.of(0, 20, 40).contains(input.rate()),
        "Choose an assumed income-tax rate of 0%, 20% or 40%.");

    int ageLimit = agePercentage(input.age());
    long cap = Math.min(input.earningsMinor(), EARNINGS_LIMIT) * ageLimit / 100;
    long remaining = Math.max(0, cap - input.priorMinor());
    long eligible = Math.min(input.extraMinor(), remaining);
    long relief = (eligible * input.rate() + 50) / 100;
    String formula = "Annual cap = " + ageLimit + "% × min(" + euro(input.earningsMinor())
        + ", €115,000) = " + euro(cap) + ". After " + euro(input.priorMinor())
        + " prior employee contributions, " + euro(remaining) + " remains. "
        + "Eligible extra = min(" + euro(input.extraMinor()) + ", " + euro(remaining) + ") = "
        + euro(eligible) + ". Estimated Income Tax relief = " + euro(eligible) + " × "
        + input.rate() + "% = " + euro(relief) + ".";
    String limitations = "Ireland, tax year 2026. Qualifying employee contributions for one employment only. "
        + "Prior contributions must include this slip where applicable. Employer contributions are excluded. "
        + "One assumed rate applies throughout. Crossing tax bands or insufficient tax liability can reduce relief. "
        + "No USC or PRSI relief is included. The full extra contribution is the cost before any relief is realised.";
    return new Result(cap, eligible, relief, input.extraMinor(), input.extraMinor() - relief, formula, limitations);
  }

  private static int agePercentage(int age) {
    if (age < 30) return 15;
    if (age < 40) return 20;
    if (age < 50) return 25;
    if (age < 55) return 30;
    if (age < 60) return 35;
    return 40;
  }

  static String euro(long minor) { return "€" + BigDecimal.valueOf(minor, 2).toPlainString(); }
  static String observed(Long minor) { return minor == null ? "unknown" : euro(minor); }

  private static boolean validMoney(Long amount) { return amount != null && amount >= 0 && amount <= MAX_INPUT; }

  static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(message);
  }
}
