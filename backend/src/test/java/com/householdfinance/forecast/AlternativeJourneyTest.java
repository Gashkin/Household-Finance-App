package com.householdfinance.forecast;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.*;
import com.householdfinance.forecast.AlternativeCalculator.Assumption;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = {
    "workspace.password=synthetic-alternative-workspace",
    "spring.datasource.url=jdbc:h2:mem:alternative-journey;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ExtendWith(OwnerFixture.class)
class AlternativeJourneyTest {
  @Autowired AlternativeService alternatives;
  @Autowired ForecastService forecasts;
  @Autowired ForecastPlanRepository plans;
  @Autowired AlternativeRepository rows;
  @Autowired ObjectMapper json;
  @Autowired MockMvc mvc;
  Cookie cookie;
  final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
  final String event = UUID.randomUUID().toString();
  final String id = UUID.randomUUID().toString();
  final String path = "/api/forecast/alternatives";

  @BeforeEach void setup() throws Exception {
    var response = mvc.perform(post("/api/workspace/unlock").header("X-Workspace-Request", "1")
        .contentType("application/json").content("{\"password\":\"synthetic-alternative-workspace\"}"))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    cookie = new Cookie("workspace_session", response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1]);
    new OwnerFixture().beforeEach(null);
    rows.deleteAll();
    plans.deleteAll();
    baseline(0, "100", true);
  }

  private void baseline(long revision, String amount, boolean includeEvent) {
    var expense = new ForecastService.EventInput(event, today.plusDays(2), "Bill", "EXPENSE", "EXPECTED", "25", "Synthetic bill");
    forecasts.save(new ForecastService.Input(revision, "Synthetic forecast",
        new ForecastService.BaselineInput("MANUAL", today, amount, "0", "Synthetic estimate"),
        today.plusDays(7), "0", includeEvent ? List.of(expense) : List.of(), true));
  }

  private AlternativeService.Input input(long revision, Assumption... assumptions) {
    return new AlternativeService.Input(id, revision, "Move bill", "FORECAST", List.of(assumptions));
  }

  @Test void apiReopensAgainstCurrentInputsAndDeletesOnlyTheAlternative() throws Exception {
    var cancel = new Assumption("CANCEL", event, null, null, null, null);
    mvc.perform(post(path).cookie(cookie).header("X-Workspace-Request", "1").contentType("application/json")
        .content(json.writeValueAsBytes(input(0, cancel)))).andExpect(status().isOk())
        .andExpect(jsonPath("$.comparison.baseline.closingMinor").value(7500))
        .andExpect(jsonPath("$.comparison.scenario.closingMinor").value(10000));
    new OwnerFixture().beforeEach(null);
    baseline(1, "120", true);
    mvc.perform(get(path + "/" + id).cookie(cookie)).andExpect(status().isOk())
        .andExpect(jsonPath("$.comparison.scenario.closingMinor").value(12000))
        .andExpect(content().string(org.hamcrest.Matchers.containsString("changed since")));
    mvc.perform(post(path + "/" + id + "/delete").cookie(cookie).header("X-Workspace-Request", "1")
        .contentType("application/json").content("{\"revision\":1}")).andExpect(status().isOk());
    new OwnerFixture().beforeEach(null);
    assertTrue(alternatives.list().isEmpty());
    assertEquals(9500, forecasts.get().plan().projection().closingMinor());
  }

  @Test void conflictingChangesAreAtomicAndMissingTargetsCanBeRemoved() {
    var cancel = new Assumption("CANCEL", event, null, null, null, null);
    var move = new Assumption("MOVE", event, null, today.plusDays(3), null, null);
    var original = alternatives.save(input(0, cancel));
    assertThrows(IllegalArgumentException.class, () -> alternatives.save(input(1, cancel, move)));
    assertThrows(OptimisticLockingFailureException.class, () -> alternatives.save(input(0, move)));
    assertThrows(OptimisticLockingFailureException.class, () -> alternatives.delete(id, 0L));
    assertEquals(original.revision(), alternatives.open(id).revision());
    baseline(1, "100", false);
    var orphan = alternatives.open(id);
    assertNull(orphan.comparison());
    assertNull(orphan.assumptions().getFirst().target());
    assertEquals(10000, alternatives.save(input(1)).comparison().scenario().closingMinor());
  }

  @Test void onlyOneWriterCanReplaceTheSameRevision() throws Exception {
    var cancel = new Assumption("CANCEL", event, null, null, null, null);
    alternatives.save(input(0, cancel));
    var start = new java.util.concurrent.CyclicBarrier(2);
    java.util.concurrent.Callable<Boolean> update = () -> OwnerFixture.call(() -> {
      start.await(5, java.util.concurrent.TimeUnit.SECONDS);
      try {
        alternatives.save(input(1));
        return true;
      } catch (OptimisticLockingFailureException expected) {
        return false;
      }
    });
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var first = pool.submit(update);
      var second = pool.submit(update);
      assertNotEquals(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
          second.get(15, java.util.concurrent.TimeUnit.SECONDS));
    }
    assertEquals(2, alternatives.open(id).revision());
  }

  @Test void databaseRejectsStaleWriteAndDeleteEvenAfterBothWritersReadTheSameRevision() {
    alternatives.save(input(0, new Assumption("CANCEL", event, null, null, null, null)));
    var first = rows.findById(id).orElseThrow();
    var second = rows.findById(id).orElseThrow();
    assertEquals(first.revision, second.revision);
    assertEquals(1, rows.updateAtRevision(id, first.ownerId, first.revision, "Winner", "[]", first.fingerprint));
    assertEquals(0, rows.updateAtRevision(id, second.ownerId, second.revision, "Stale edit", "[]", second.fingerprint));
    assertEquals(0, rows.deleteAtRevision(id, second.ownerId, second.revision));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
        () -> rows.insertNew(id, first.ownerId, "Duplicate", first.basis, "[]", first.fingerprint));
    assertEquals("Winner", alternatives.open(id).name());
    assertEquals(2, alternatives.open(id).revision());
  }

  @Test void namedAlternativesArePrivateAndReaderCannotMutate() {
    alternatives.save(input(0, new Assumption("REPLACE", event, 500L, null, null, null)));
    AccessContext.enter(new AccessContext.Actor("other", "other", Set.of("EDITOR"), 0, false));
    assertTrue(alternatives.list().isEmpty());
    assertEquals(404, assertThrows(ResponseStatusException.class, () -> alternatives.open(id)).getStatusCode().value());
    assertThrows(ResponseStatusException.class, () -> alternatives.delete(id, 1L));
    AccessContext.enter(new AccessContext.Actor("owner", "owner", Set.of("READER"), 0, false));
    assertEquals(9500, alternatives.open(id).comparison().scenario().closingMinor());
    assertThrows(ResponseStatusException.class, () -> alternatives.save(input(1)));
    assertThrows(ResponseStatusException.class, () -> alternatives.delete(id, 1L));
  }
}
