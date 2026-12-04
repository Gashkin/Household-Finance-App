package com.householdfinance.forecast;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.forecast.AlternativeCalculator.Assumption;
import com.householdfinance.ledger.LedgerService;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:alternative-calculations;DB_CLOSE_DELAY=-1")
@org.junit.jupiter.api.extension.ExtendWith(com.householdfinance.access.OwnerFixture.class)
@Transactional
class AlternativeCalculatorTest {
  @Autowired AlternativeCalculator calculator;
  @Autowired ForecastService forecasts;
  @Autowired LedgerService ledger;
  final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));

  @Test
  void recomputesRelativeAndFixedAgainstChangedCashAfterPending() {
    var account = ledger.create(new LedgerService.AccountInput("Synthetic cash", "CASH", today, "100", "Synthetic statement"));
    var relative = List.of(new Assumption("RELATIVE", account.id(), 1000L, null, null, null));
    var fixed = List.of(new Assumption("FIXED", account.id(), 11000L, null, null, null));
    var first = calculator.evaluate("OUTLOOK", relative);
    assertEquals(11000, first.comparison().scenario().closingMinor());
    ledger.manual(account.id(), new LedgerService.Manual(account.revision(),
        new LedgerService.Row("income", today, "Synthetic receipt", "20.00", "BOOKED", "ACTIVITY"), "Synthetic source change", true));
    var reopened = calculator.evaluate("OUTLOOK", relative);
    assertEquals(12000, reopened.comparison().baseline().closingMinor());
    assertEquals(13000, reopened.comparison().scenario().closingMinor());
    assertNotEquals(first.fingerprint(), reopened.fingerprint());
    assertEquals(11000, calculator.evaluate("OUTLOOK", fixed).comparison().scenario().closingMinor());
    assertEquals(12000, ledger.position(today).cashMinor());
  }

  @Test
  void forecastOverridesReuseIntradayLowsAndNeverWriteThePlan() {
    var date = today.plusDays(2);
    var bill = new ForecastService.EventInput(UUID.randomUUID().toString(), date, "Bill", "EXPENSE", "EXPECTED", "105", "Synthetic");
    var pay = new ForecastService.EventInput(UUID.randomUUID().toString(), date, "Pay", "INCOME", "EXPECTED", "30", "Synthetic");
    var plan = forecasts.save(new ForecastService.Input(0L,"Synthetic",new ForecastService.BaselineInput(
        "MANUAL",today,"100","2","Synthetic"),today.plusDays(7),"0",List.of(bill,pay),true)).plan();
    var moved = new Assumption("MOVE", pay.id(), null, date.plusDays(1), null, null);
    var replaced = new Assumption("REPLACE", bill.id(), 11000L, null, null, null);
    var added = new Assumption("ADD", null, 150L, date, "Fee", "EXPENSE");
    var result = calculator.evaluate("FORECAST", List.of(moved, replaced, added));
    assertEquals(-700, result.comparison().baseline().lowestMinor());
    assertEquals(-1350, result.comparison().scenario().lowestMinor());
    assertEquals(1650, result.comparison().scenario().closingMinor());
    assertEquals(date, result.comparison().scenario().shortfallDate());
    assertTrue(result.warnings().stream().anyMatch(w -> w.contains(today.toString())));
    var cancel = new Assumption("CANCEL", bill.id(), null, null, null, null);
    assertEquals(12800, calculator.evaluate("FORECAST", List.of(cancel)).comparison().scenario().closingMinor());
    assertThrows(IllegalArgumentException.class, () -> calculator.evaluate("FORECAST", List.of(cancel, replaced)));
    assertEquals(plan, forecasts.get().plan());
  }
}
