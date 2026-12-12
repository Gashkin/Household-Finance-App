package com.householdfinance.contracts;

import com.householdfinance.access.AccessContext;
import com.householdfinance.workspace.WorkspaceBackupService;
import com.householdfinance.workspace.BackupCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static com.householdfinance.contracts.ContractReview.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"workspace.password=synthetic-reminder-password",
    "spring.datasource.url=jdbc:h2:mem:review-emails;DB_CLOSE_DELAY=-1", "workspace.time-zone=Europe/Dublin"})
@AutoConfigureMockMvc
class ReviewEmailsTest {
  static class MutableClock extends Clock {
    volatile Instant now = Instant.parse("2026-06-30T22:59:00Z");
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    public Instant instant() { return now; }
  }
  static class Mail implements ReviewEmailTransport {
    boolean configured = true;
    String code;
    Result result = Result.ACCEPTED;
    final List<String> keys = Collections.synchronizedList(new ArrayList<>());
    public boolean configured() { return configured; }
    public Result verification(String address, String value, String key) { code = value; return Result.ACCEPTED; }
    public Result reminder(String address, String key) { keys.add(key); return result; }
    public Result riskReminder(String address, String key) { throw new AssertionError("No risk consent"); }
  }
  @TestConfiguration static class Config {
    @Bean MutableClock clock() { return new MutableClock(); }
    @Bean @Primary Mail fakeMail() { return new Mail(); }
  }
  @Autowired ReviewEmails emails;
  @Autowired ContractAlerts alerts;
  @Autowired ContractsService contracts;
  @Autowired JdbcTemplate jdbc;
  @Autowired MutableClock clock;
  @Autowired Mail mail;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired WorkspaceBackupService backup;
  String cookie;

  @BeforeEach void start() throws Exception {
    clock.now = Instant.parse("2026-06-30T22:59:00Z"); mail.keys.clear(); mail.result = ReviewEmailTransport.Result.ACCEPTED; mail.configured = true;
    for (var table : List.of("REVIEW_EMAIL_DELIVERIES", "REVIEW_EMAIL_PREFERENCES", "CONTRACT_REVIEW_ALERTS", "HOUSEHOLD_CONTRACTS")) jdbc.update("DELETE FROM " + table);
    var response = mvc.perform(MockMvcRequestBuilders.post("/api/workspace/unlock").header("X-Workspace-Request", "1")
        .contentType("application/json").content("{\"username\":\"owner\",\"password\":\"synthetic-reminder-password\"}"))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    cookie = response.getHeader("Set-Cookie").split(";", 2)[0];
    owner();
  }
  @AfterEach void clear() { AccessContext.clear(); }
  void owner() { AccessContext.enter(new AccessContext.Actor("owner", "owner", Set.of("EDITOR", "READER", "ADMIN"), 0, true)); }
  void optIn() {
    emails.requestVerification("synthetic@example.test");
    emails.verify(mail.code);
    assertFalse(emails.status().enabled());
    emails.consent(true);
  }
  ContractsService.Detail seed() {
    var start = LocalDate.of(2026, 6, 1);
    var terms = new Terms("Private synthetic provider", "Private plan", TermType.ROLLING, start, true,
        null, null, null, null, null, LocalDate.of(2026, 7, 1), "Synthetic review target", null, Frequency.MONTHLY,
        null, new Price("10.00", "EUR", start), null, null, null);
    return contracts.create(new ContractsService.Create(UUID.randomUUID().toString().replace("-", ""), "Private contract",
        Kind.SUBSCRIPTION, null, terms));
  }
  String deliveryId() { return jdbc.queryForObject("SELECT ID FROM REVIEW_EMAIL_DELIVERIES", String.class); }
  String state() { return jdbc.queryForObject("SELECT STATE FROM REVIEW_EMAIL_DELIVERIES", String.class); }

  @Test void requiresVerificationAndSeparateConsentAndLimitsWrongCodesDurably() {
    seed();
    assertThrows(IllegalArgumentException.class, () -> emails.consent(true));
    emails.requestVerification("synthetic@example.test");
    assertThrows(IllegalArgumentException.class, () -> emails.requestVerification("other@example.test"));
    for (int i = 0; i < 5; i++) assertThrows(IllegalArgumentException.class, () -> emails.verify("invalid"));
    assertEquals(5, jdbc.queryForObject("SELECT CODE_ATTEMPTS FROM REVIEW_EMAIL_PREFERENCES", Integer.class));
    assertThrows(IllegalArgumentException.class, () -> emails.verify(mail.code));
    assertFalse(emails.status().verified());
    clock.now = clock.now.plusSeconds(601);
    emails.requestVerification("synthetic@example.test"); emails.verify(mail.code);
    emails.evaluate(); assertTrue(mail.keys.isEmpty());
    emails.consent(true); emails.evaluate(); assertEquals(1, mail.keys.size());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM HOUSEHOLD_CONTRACTS", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM LEDGER_ENTRIES", Integer.class));
  }

  @Test void localMidnightRetryAndRepeatedSchedulersUseOneStableProviderKey() throws Exception {
    seed(); optIn(); emails.evaluate(); assertTrue(mail.keys.isEmpty());
    clock.now = Instant.parse("2026-06-30T23:00:00Z");
    mail.result = ReviewEmailTransport.Result.RETRY; emails.evaluate();
    assertEquals("RETRY", state()); assertEquals(1, mail.keys.size());
    emails.evaluate(); assertEquals(1, mail.keys.size());
    clock.now = clock.now.plusSeconds(61); mail.result = ReviewEmailTransport.Result.ACCEPTED;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(emails::evaluate); var b = pool.submit(emails::evaluate); a.get(); b.get();
    }
    assertEquals("ACCEPTED", state()); assertEquals(2, mail.keys.size());
    assertEquals(mail.keys.get(0), mail.keys.get(1));
    clock.now = clock.now.plus(Duration.ofDays(2)); emails.evaluate(); assertEquals(2, mail.keys.size());
  }

  @Test void optOutRevokedRolesAndChangedDeadlineSuppressRetries() {
    var saved = seed(); optIn(); clock.now = clock.now.plusSeconds(61);
    mail.result = ReviewEmailTransport.Result.RETRY; emails.evaluate();
    emails.consent(false); clock.now = clock.now.plusSeconds(61); emails.evaluate();
    assertEquals("SUPPRESSED", state()); assertEquals(1, mail.keys.size());
    emails.consent(true); emails.evaluate(); assertEquals(1, mail.keys.size());
    // New review timing creates a new occurrence, then loss of finance permission blocks its retry.
    var t = saved.terms().getFirst().term().terms();
    var changed = new Terms(t.provider(), t.plan(), t.type(), t.start(), true, t.termEnd(), t.notice(), t.promotion(),
        t.priceChange(), t.nextCharge(), LocalDate.of(2026, 6, 30), "Synthetic new date", null, t.frequency(),
        t.promotionalPrice(), t.standardPrice(), t.exitFee(), t.noticeTerms(), t.references());
    contracts.edit(saved.summary().id(), saved.latestTermId(), new ContractsService.Edit(saved.revision(), "Private contract", null, changed));
    emails.evaluate(); assertEquals(2, mail.keys.size());
    jdbc.update("UPDATE HOUSEHOLD_USERS SET ROLES='ADMIN' WHERE ID='owner'");
    clock.now = clock.now.plusSeconds(61); emails.evaluate(); assertEquals(2, mail.keys.size());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM REVIEW_EMAIL_DELIVERIES WHERE STATE='RETRY'", Integer.class));
    jdbc.update("UPDATE HOUSEHOLD_USERS SET ROLES='ADMIN,EDITOR,READER' WHERE ID='owner'");
  }

  @Test void dismissedSnoozedAndClosedReviewsDoNotSend() {
    var saved = seed(); optIn(); clock.now = clock.now.plusSeconds(61); alerts.evaluate();
    var n = alerts.inbox().notifications().getFirst();
    alerts.change(saved.summary().id(), saved.latestTermId(), new ContractAlerts.Change(ContractAlerts.Action.SNOOZE, alerts.today().plusDays(1), n.timing()));
    emails.evaluate(); assertTrue(mail.keys.isEmpty());
    alerts.change(saved.summary().id(), saved.latestTermId(), new ContractAlerts.Change(ContractAlerts.Action.DISMISS, null, n.timing()));
    emails.evaluate(); assertTrue(mail.keys.isEmpty());
    alerts.change(saved.summary().id(), saved.latestTermId(), new ContractAlerts.Change(ContractAlerts.Action.REOPEN, null, n.timing()));
    contracts.decide(saved.summary().id(), saved.latestTermId(), new ContractsService.DecisionInput(1L, Decision.KEEP, alerts.today(), "Synthetic done"));
    emails.evaluate(); assertTrue(mail.keys.isEmpty());
  }

  @Test void expiredIdempotencyWindowAndPermanentFailureAreVisibleWithoutResending() {
    seed(); optIn(); clock.now = clock.now.plusSeconds(61); mail.result = ReviewEmailTransport.Result.RETRY;
    emails.evaluate(); clock.now = clock.now.plus(Duration.ofHours(13)); emails.evaluate();
    assertEquals("UNKNOWN", state()); assertEquals(1, mail.keys.size());
    jdbc.update("DELETE FROM REVIEW_EMAIL_DELIVERIES"); mail.result = ReviewEmailTransport.Result.FAILED;
    emails.evaluate(); assertEquals("FAILED", state()); emails.evaluate(); assertEquals(2, mail.keys.size());
  }

  @Test void apiRejectsUnknownAndDuplicateFieldsAndReaderAccessWithoutPreferenceWrites() throws Exception {
    for (String payload : List.of("{\"enabled\":true,\"enabled\":false}", "{\"enabled\":true,\"other\":1}", "null")) {
      mvc.perform(MockMvcRequestBuilders.post("/api/contracts/reminders/consent").header("Cookie", cookie)
          .cookie(new jakarta.servlet.http.Cookie("workspace_session", cookie.split("=", 2)[1]))
          .header("X-Workspace-Request", "1").contentType("application/json").content(payload)).andExpect(status().isBadRequest());
    }
    AccessContext.enter(new AccessContext.Actor("reader", "reader", Set.of("READER"), 0, false));
    assertThrows(org.springframework.web.server.ResponseStatusException.class, emails::status);
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> emails.requestVerification("other@example.test"));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM REVIEW_EMAIL_PREFERENCES", Integer.class));
  }
}
