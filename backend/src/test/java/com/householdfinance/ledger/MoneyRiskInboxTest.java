package com.householdfinance.ledger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.householdfinance.access.*;
import com.householdfinance.ledger.MoneyRiskInbox.*;
import com.householdfinance.ledger.MoneyRiskProjection.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = {
    "workspace.password=synthetic-risk-inbox-password",
    "spring.datasource.url=jdbc:h2:mem:risk-inbox;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class MoneyRiskInboxTest {
  @Autowired MoneyRiskInbox inbox;
  @Autowired MoneyRiskCatchUp catchUp;
  @Autowired AccessService access;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean MoneyRiskProjection projection;
  static class DublinClock extends Clock {
    Instant now = Instant.parse("2026-06-09T22:59:59Z");
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    public Instant instant() { return now; }
  }
  @org.springframework.boot.test.context.TestConfiguration
  static class Time {
    @org.springframework.context.annotation.Bean DublinClock testClock() { return new DublinClock(); }
  }
  @Autowired DublinClock clock;

  private final LocalDate date = LocalDate.of(2026, 6, 9);

  private Result warning(String fingerprint) {
    return new Result(true, null, List.of(new Finding("a".repeat(64), fingerprint.repeat(64),
        new Risk("CASH", "Synthetic warning", "Synthetic account", date, -100L, 100L,
            List.of("Synthetic details"), List.of("forecast")))));
  }

  @BeforeEach void start() {
    jdbc.update("DELETE FROM LEDGER_REVIEW_RECORDS");
    clock.now = Instant.parse("2026-06-09T22:59:59Z");
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(warning("1"));
    access.ensureOwner();
  }

  @Test void catchUpWakesOnceAtDublinMidnightAndIgnoresDisabledUsers() {
    var initial = inbox.current();
    var id = initial.items().getFirst().id();
    assertEquals(date, initial.today());
    assertThrows(IllegalArgumentException.class,
        () -> inbox.decide(new Decision(initial.revision(), id, "SNOOZE", date)));
    assertEquals(initial, inbox.current());
    var quiet = inbox.decide(new Decision(initial.revision(), id, "SNOOZE", date.plusDays(1)));
    assertTrue(inbox.eligible().orElseThrow().isEmpty());
    assertEquals(quiet, inbox.current());
    clock.now = Instant.parse("2026-06-09T23:00:00Z");
    jdbc.update("UPDATE HOUSEHOLD_USERS SET STATE='DISABLED' WHERE ID='owner'");
    var before = AccessContext.actor();
    try {
      AccessContext.clear();
      catchUp.run();
      assertNull(AccessContext.actor());
      assertEquals(quiet.revision(), jdbc.queryForObject(
          "SELECT REVISION FROM LEDGER_REVIEW_RECORDS WHERE KIND='MONEY_RISKS'", Long.class));
      jdbc.update("UPDATE HOUSEHOLD_USERS SET STATE='ACTIVE' WHERE ID='owner'");
      catchUp.run();
      catchUp.run();
      assertNull(AccessContext.actor());
    } finally {
      AccessContext.enter(before);
    }
    var awake = inbox.current();
    assertEquals(date.plusDays(1), awake.today());
    assertEquals(quiet.revision() + 1, awake.revision());
    assertEquals(Set.of(id), inbox.eligible().orElseThrow());
    assertEquals("REOPENED", awake.history().getFirst().event());
  }

  @Test void failedProjectionNeverResolvesOrDeliversAndChangedEvidenceCannotBeAcknowledgedBlindly() {
    var view = inbox.current();
    var id = view.items().getFirst().id();
    var ack = inbox.decide(new Decision(view.revision(), id, "ACKNOWLEDGE", null));
    assertTrue(inbox.eligible().orElseThrow().isEmpty());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(
        new Result(true, "Repair the link", List.of()));
    assertEquals(ack.history(), inbox.current().history());
    assertTrue(inbox.current().items().isEmpty());
    assertTrue(inbox.eligible().isEmpty());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(warning("1"));
    assertEquals(ack, inbox.current());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(warning("2"));
    assertEquals(409, assertThrows(ResponseStatusException.class, () ->
        inbox.decide(new Decision(ack.revision(), id, "ACKNOWLEDGE", null))).getStatusCode().value());
    var changed = inbox.current();
    assertNotEquals(id, changed.items().getFirst().id());
    assertEquals("CHANGED", changed.history().getFirst().event());
    assertEquals("OPEN", changed.items().getFirst().state());
    assertEquals(changed, inbox.current());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(new Result(true, null, List.of()));
    var closed = inbox.current();
    assertTrue(closed.items().isEmpty());
    assertEquals("RESOLVED", closed.history().getFirst().event());
    assertEquals(closed, inbox.current());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(warning("2"));
    assertNotEquals(changed.items().getFirst().id(), inbox.current().items().getFirst().id());
  }

  @Test void concurrentDecisionsHaveOneWinnerAndDoNotTouchFinancialRecords() throws Exception {
    var first = inbox.current();
    var command = new Decision(first.revision(), first.items().getFirst().id(), "ACKNOWLEDGE", null);
    var start = new CyclicBarrier(2);
    Callable<Integer> compete = () -> OwnerFixture.call(() -> {
      start.await(5, TimeUnit.SECONDS);
      try {
        inbox.decide(command);
        return 200;
      } catch (ResponseStatusException conflict) {
        return conflict.getStatusCode().value();
      }
    });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var one = pool.submit(compete);
      var two = pool.submit(compete);
      assertEquals(Set.of(200, 409), Set.of(one.get(), two.get()));
    }
    var settled = inbox.current();
    assertEquals(first.revision() + 1, settled.revision());
    assertEquals(2, settled.history().size());
    assertEquals("ACKNOWLEDGED", settled.items().getFirst().state());
    assertThrows(ResponseStatusException.class, () -> inbox.decide(command));
    assertEquals(settled, inbox.current());
    for (String table : List.of("LEDGER_ACCOUNTS", "LEDGER_ENTRIES", "LEDGER_AUDIT"))
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
    assertFalse(jdbc.queryForObject("SELECT PAYLOAD FROM LEDGER_REVIEW_RECORDS", String.class)
        .contains("Synthetic account"));
  }
}
