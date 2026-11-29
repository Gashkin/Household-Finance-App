package com.householdfinance.contracts;

import static org.junit.jupiter.api.Assertions.*;
import com.householdfinance.ledger.LedgerEntry;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubscriptionDiscoveryServiceTest {
  @Test void merchantNormalizationRemovesPaymentNoiseAndLongReferences() {
    assertEquals("netflix com", SubscriptionDiscoveryService.normalize("VISA NETFLIX.COM 1234567890"));
    assertEquals("spotify premium", SubscriptionDiscoveryService.normalize("Spotify Premium direct debit"));
  }

  @Test void cadenceRequiresRepeatedPlausibleMonthlyOrWeeklyIntervals() {
    assertEquals("MONTHLY", SubscriptionDiscoveryService.cadence(List.of(
        row("2026-01-02"), row("2026-02-01"), row("2026-03-03"), row("2026-04-02"))));
    assertEquals("WEEKLY", SubscriptionDiscoveryService.cadence(List.of(
        row("2026-01-02"), row("2026-01-09"), row("2026-01-16"), row("2026-01-23"))));
    assertNull(SubscriptionDiscoveryService.cadence(List.of(row("2026-01-01"), row("2026-01-15"), row("2026-02-02"))));
  }

  private static LedgerEntry row(String date) {
    var entry = new LedgerEntry(); entry.date = LocalDate.parse(date); return entry;
  }
}
