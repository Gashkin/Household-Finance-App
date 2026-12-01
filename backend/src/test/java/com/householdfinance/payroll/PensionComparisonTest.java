package com.householdfinance.payroll;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class PensionComparisonTest {
  private PensionComparison.Input input(int age, long income, long prior, long extra, int rate) {
    return new PensionComparison.Input("synthetic-pay",1L,LocalDate.of(2026,1,1),"ESTIMATED",
        age,income,prior,extra,rate,"Synthetic annual figures");
  }

  @Test void eachAgeLimitIsAppliedToCappedAnnualEarnings() {
    int[][] cases = {{29,15},{30,20},{39,20},{40,25},{49,25},{50,30},{54,30},{55,35},{59,35},{60,40}};
    for (var c : cases) {
      var result = PensionComparison.estimate(input(c[0],14_000_000L,0,9_000_000L,20));
      assertEquals(11_500_000L * c[1] / 100, result.capMinor());
      assertEquals(result.capMinor(), result.eligibleMinor());
    }
  }

  @Test void onlyRemainingEmployeeHeadroomEarnsIllustrativeRelief() {
    var result = PensionComparison.estimate(input(42,4_000_000,995_000,20_000,40));
    assertEquals(1_000_000, result.capMinor());
    assertEquals(5_000, result.eligibleMinor());
    assertEquals(2_000, result.reliefMinor());
    assertEquals(20_000, result.immediateCostMinor());
    assertEquals(18_000, result.estimatedCostMinor());
    var exhausted = PensionComparison.estimate(input(42,4_000_000,1_100_000,20_000,40));
    assertEquals(0,exhausted.eligibleMinor());
    assertEquals(20_000,exhausted.estimatedCostMinor());
    assertEquals(0,PensionComparison.estimate(input(29,200_000,0,123,0)).reliefMinor());
  }

  @Test void financialInputsRejectInventedRatesNegativeAmountsAndUnsupportedYears() {
    assertThrows(IllegalArgumentException.class, () -> PensionComparison.estimate(input(42,10_000,-1,100,20)));
    assertThrows(IllegalArgumentException.class, () -> PensionComparison.estimate(input(42,10_000,0,100,100)));
    assertThrows(IllegalArgumentException.class, () -> PensionComparison.estimate(
        new PensionComparison.Input("synthetic-pay",1L,LocalDate.of(2025,12,31),"ESTIMATED",
            42,10_000L,0L,100L,20,"Synthetic assumptions")));
    var cents = PensionComparison.estimate(input(42,4_000_000,0,3,20));
    assertEquals(1,cents.reliefMinor());
    assertEquals(2,cents.estimatedCostMinor());
  }
}
