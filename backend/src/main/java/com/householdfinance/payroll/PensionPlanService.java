package com.householdfinance.payroll;

import com.householdfinance.access.AccessContext;
import com.householdfinance.plans.DecisionPlanService;
import com.householdfinance.plans.DecisionPlanService.Content;
import com.householdfinance.plans.DecisionPlanService.Evidence;
import com.householdfinance.plans.DecisionPlanService.Option;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.householdfinance.payroll.PensionComparison.*;

@Service
public class PensionPlanService {
  private final PayrollService payroll;
  private final DecisionPlanService plans;

  public PensionPlanService(PayrollService payroll, DecisionPlanService plans) {
    this.payroll = payroll;
    this.plans = plans;
  }

  private PayrollService.Slip reviewed(Input input) {
    var slip = payroll.slip(input.slipId());
    require(slip.revision() == input.revision().longValue(), "Payslip changed. Reload and compare again.");
    require(!slip.date().isAfter(input.asOf()), "Use an assumptions date on or after the selected payslip.");
    return slip;
  }

  @Transactional(readOnly = true)
  public Result compare(Input input) {
    AccessContext.requireEdit();
    var result = estimate(input);
    reviewed(input);
    return result;
  }

  public record SavedPlan(String id) {}

  @Transactional
  public SavedPlan save(Input input) {
    AccessContext.requireEdit();
    var result = estimate(input);
    var slip = reviewed(input);
    var amounts = slip.amounts();
    var payEvidence = new Evidence("reviewed-slip", "Payslip " + slip.id() + ", revision " + slip.revision(),
        slip.date(), slip.job() + " · " + slip.reference() + " · " + slip.frequency()
            + ". Regular gross cash " + observed(amounts.regularMinor()) + ", net " + observed(amounts.netMinor())
            + ", employee pension " + observed(amounts.employeeMinor()) + ", employer pension "
            + observed(amounts.employerMinor()) + ".",
        "Frozen reviewed pay-period figures. Annual earnings and prior contributions were entered separately.");
    var assumptions = new Evidence("assumptions", input.source().strip(), input.asOf(),
        "Ireland 2026, " + input.certainty() + ". Age " + input.age() + ". Earnings from this employment "
            + euro(input.earningsMinor()) + ". Prior employee contributions " + euro(input.priorMinor())
            + ". Extra contribution " + euro(input.extraMinor()) + ". Assumed rate " + input.rate() + "%.",
        result.limitations());
    var rules = new Evidence("revenue-limits", LIMITS, RULES_PUBLISHED, result.formula(),
        "Revenue guidance published 15 October 2026. Pension relief guidance: " + RELIEF
            + " · 2026 income-tax rates: " + RATES);
    var before = new Option("current", "Keep current contributions", "Existing employee contributions "
        + euro(input.priorMinor()) + ". Additional cost and additional relief €0.00.", "No extra contribution assumed.");
    var after = new Option("extra", "Make the extra pension contribution", "Employee contributions would total "
        + euro(input.priorMinor() + input.extraMinor()) + ". Additional pension contribution "
        + euro(input.extraMinor()) + ". Cost before relief " + euro(result.immediateCostMinor())
        + ". Estimated relief " + euro(result.reliefMinor()) + ". Cost if realised " + euro(result.estimatedCostMinor()) + ".",
        result.limitations());
    var content = new Content("Pension contribution comparison · " + input.asOf(),
        "Compare an additional employee contribution for the 2026 Irish tax year.", List.of(payEvidence, assumptions, rules),
        List.of(before, after));
    // A retry of the same frozen comparison should reopen its existing personal plan.
    // The creation history still holds the original after subsequent edits to the plan.
    for (var existing : plans.list()) {
      var history = existing.data().history();
      if (!history.isEmpty() && content.equals(history.getFirst().content())) return new SavedPlan(existing.id());
    }
    return new SavedPlan(plans.create(content).id());
  }
}
