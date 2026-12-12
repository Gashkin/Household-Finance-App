package com.householdfinance.contracts;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.contracts.ReviewEmailTransport.Result;
import com.householdfinance.ledger.MoneyRiskInbox;
import com.householdfinance.ledger.MoneyRiskProjection;
import com.householdfinance.ledger.MoneyRiskProjection.Finding;
import com.householdfinance.ledger.MoneyRiskProjection.Risk;
import java.net.http.*;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = {"workspace.password=synthetic-risk-reminder-password",
    "spring.datasource.url=jdbc:h2:mem:risk-mails;DB_CLOSE_DELAY=-1"})
class RiskEmailsTest {
  static final String ADDRESS = "synthetic@example.test";

  record Message(String address, String key, String user) {}

  static class Mail extends ReviewEmailsTest.Mail {
    boolean interrupt;
    final List<Message> sent = Collections.synchronizedList(new ArrayList<>());

    @Override public Result riskReminder(String address, String key) {
      sent.add(new Message(address, key, AccessContext.userId()));
      if (interrupt) throw new IllegalStateException("Synthetic interruption before saving the result");
      return result;
    }
  }

  @TestConfiguration static class Config {
    @Bean ReviewEmailsTest.MutableClock clock() { return new ReviewEmailsTest.MutableClock(); }
    @Bean @Primary Mail fakeMail() { return new Mail(); }
  }

  @Autowired ReviewEmailsTest.MutableClock clock;
  @Autowired Mail mail;
  @Autowired ReviewEmails contracts;
  @Autowired RiskEmails emails;
  @Autowired MoneyRiskInbox inbox;
  @Autowired AccessService access;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;
  @Autowired PlatformTransactionManager transactions;
  @Autowired ObjectProvider<Clock> clocks;
  @MockitoBean MoneyRiskProjection projection;

  private MoneyRiskProjection.Result risks(String... versions) {
    var items = new ArrayList<Finding>();
    for (String version : versions) {
      items.add(new Finding(ReviewEmails.hash("account" + items.size()), ReviewEmails.hash(version),
          new Risk("CASH", "Synthetic shortfall", "Secret account", LocalDate.of(2026, 7, 1),
              -12345L, 12345L, List.of("Unpaid €123.45"), List.of("forecast"))));
    }
    return new MoneyRiskProjection.Result(true, null, items);
  }

  @BeforeEach void start() {
    for (String table : List.of("LEDGER_REVIEW_RECORDS", "REVIEW_EMAIL_PREFERENCES", "ACCESS_AUDIT"))
      jdbc.update("DELETE FROM " + table);
    jdbc.update("DELETE FROM HOUSEHOLD_USERS WHERE ID<>'owner'");
    clock.now = Instant.parse("2026-06-30T22:59:00Z");
    mail.result = Result.ACCEPTED;
    mail.configured = true;
    mail.interrupt = false;
    mail.sent.clear();
    access.ensureOwner();
    signIn("owner");
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("original"));
  }

  @AfterEach void clear() { AccessContext.clear(); }

  private void signIn(String user) { AccessContext.enter(access.active(user, access.user(user).revision())); }

  private void verify() {
    contracts.requestVerification(ADDRESS);
    contracts.verify(mail.code);
  }

  private void optIn() {
    verify();
    emails.consent(true, ADDRESS);
  }

  @Test void verificationAndConsentAreIndependentFromContractsAndBoundToTheDisplayedAddress() {
    assertThrows(IllegalArgumentException.class, () -> emails.consent(true, ADDRESS));
    verify();
    contracts.consent(true);
    assertTrue(emails.status().verified());
    assertFalse(emails.status().enabled());
    assertThrows(IllegalArgumentException.class, () -> emails.consent(true, "previous@example.test"));
    emails.evaluate();
    assertTrue(mail.sent.isEmpty());
    emails.consent(true, ADDRESS);
    contracts.consent(false);
    assertTrue(emails.status().enabled());
    mail.configured = false;
    assertFalse(emails.status().configured());
    emails.evaluate();
    assertTrue(mail.sent.isEmpty());
    emails.consent(false, null);
    assertFalse(emails.status().enabled());
    assertThrows(IllegalArgumentException.class, () -> emails.consent(true, ADDRESS));
    assertFalse(contracts.status().enabled());
  }

  @Test void providerReceivesOnlyTheFixedGenericTemplate() throws Exception {
    var mapper = spy(new ObjectMapper());
    var provider = new ResendReviewEmail("synthetic", "sender@example.test", mapper);
    var client = mock(HttpClient.class);
    ReflectionTestUtils.setField(provider, "client", client);
    @SuppressWarnings("unchecked") HttpResponse<Void> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(202);
    when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<Void>>any()))
        .thenReturn(response);
    assertEquals(Result.ACCEPTED, provider.riskReminder(ADDRESS, "synthetic-key"));
    org.mockito.Mockito.verify(mapper).writeValueAsString(Map.of(
        "from", "sender@example.test", "to", List.of(ADDRESS),
        "subject", "You have something to check",
        "text", "Open your Finance App and check Money risks. You can manage these email reminders there."));
  }

  @Test void initialEmptyViewCannotEnableAfterSameAddressReverification() {
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(
        new MoneyRiskProjection.Result(false, null, List.of()));
    verify();
    long generation = inbox.current().revision();
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM LEDGER_REVIEW_RECORDS", Integer.class));
    clock.now = clock.now.plusSeconds(601);
    verify();
    assertNotEquals(generation, inbox.current().revision());
    assertEquals(409, assertThrows(ResponseStatusException.class,
        () -> emails.changeConsent(generation, true, ADDRESS)).getStatusCode().value());
    assertFalse(emails.status().enabled());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("first"));
    emails.evaluate();
    assertTrue(mail.sent.isEmpty());
    emails.changeConsent(inbox.current().revision(), true, ADDRESS);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
  }

  @Test void pendingRetrySurvivesUnknownEligibilityAtReservationAndAtDispatch() {
    optIn();
    mail.result = Result.RETRY;
    emails.evaluate();
    var first = mail.sent.getFirst();
    var blocked = new MoneyRiskProjection.Result(true, "Repair a match", List.of());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(blocked);
    clock.now = clock.now.plusSeconds(61);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    assertTrue(emails.status().status().contains("pending"));
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("original"), blocked);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    assertTrue(emails.status().status().contains("pending"));
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("original"));
    clock.now = clock.now.plusSeconds(121);
    mail.result = Result.ACCEPTED;
    emails.evaluate();
    emails.evaluate();
    assertEquals(List.of(first, first), mail.sent);
    assertFalse(emails.status().status().contains("pending"));
  }

  @Test void forecastFailureCannotBlockOptOutOrReviveQueuedMail() {
    optIn();
    mail.result = Result.RETRY;
    emails.evaluate();
    var view = inbox.current();
    org.mockito.Mockito.doThrow(new IllegalArgumentException("Unavailable")).when(projection)
        .calculate(any(), anyInt(), anyLong());
    assertThrows(IllegalArgumentException.class, inbox::current);
    emails.changeConsent(view.revision(), false, null);
    assertFalse(emails.status().enabled());
    emails.disable();
    org.mockito.Mockito.doReturn(risks("original", "new")).when(projection)
        .calculate(any(), anyInt(), anyLong());
    clock.now = clock.now.plusSeconds(121);
    new RiskEmails(jdbc, json, access, contracts, mail, inbox, transactions, clocks).evaluate();
    assertEquals(1, mail.sent.size());
    assertFalse(emails.status().enabled());
    assertTrue(jdbc.queryForObject("SELECT PAYLOAD FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL'",
        String.class).contains("\"pending\":[]"));
  }

  @Test void sameAddressChallengeCancelsQueuedMailAndInvalidatesStaleWrites() {
    optIn();
    mail.result = Result.RETRY;
    emails.evaluate();
    var old = inbox.current();
    clock.now = clock.now.plusSeconds(601);
    verify();
    assertFalse(emails.status().enabled());
    assertThrows(ResponseStatusException.class, () -> inbox.advance(old.revision()));
    emails.consent(true, ADDRESS);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    assertFalse(contracts.status().enabled());
  }

  @Test void concurrentCatchUpBatchesOnlyNewOccurrencesAndUsesOneGenericProviderKeyPerBatch() throws Exception {
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("a", "b"));
    optIn();
    mail.result = Result.RETRY;
    emails.evaluate();
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    var sent = mail.sent.getFirst();
    assertEquals(ADDRESS, sent.address());
    assertTrue(sent.key().matches("risk-reminder/[a-f0-9-]{36}"));
    assertFalse(jdbc.queryForObject("SELECT PAYLOAD FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL'",
        String.class).contains(ADDRESS));
    clock.now = clock.now.plusSeconds(61);
    mail.result = Result.ACCEPTED;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(emails::evaluate);
      var b = pool.submit(emails::evaluate);
      a.get();
      b.get();
    }
    assertEquals(List.of(sent, sent), mail.sent);
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("a", "changed"));
    emails.evaluate();
    emails.evaluate();
    assertEquals(3, mail.sent.size());
    assertNotEquals(sent.key(), mail.sent.getLast().key());
    for (var table : List.of("LEDGER_ENTRIES", "LEDGER_AUDIT", "ACCESS_AUDIT", "REVIEW_EMAIL_DELIVERIES"))
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
  }

  @Test void interruptedSendSurvivesServiceRestartWithTheOriginalKey() {
    optIn();
    mail.interrupt = true;
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    mail.interrupt = false;
    var restarted = new RiskEmails(jdbc, json, access, contracts, mail, inbox, transactions, clocks);
    restarted.evaluate();
    assertEquals(1, mail.sent.size());
    clock.now = clock.now.plusSeconds(61);
    restarted.evaluate();
    restarted.evaluate();
    assertEquals(2, mail.sent.size());
    assertEquals(mail.sent.getFirst(), mail.sent.getLast());
  }

  @Test void liveDestinationAndEditorChecksDoNotDependOnChangeEvents() {
    optIn();
    jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET ADDRESS='replacement@example.test' WHERE USER_ID='owner'");
    emails.evaluate();
    assertTrue(mail.sent.isEmpty());
    assertFalse(emails.status().enabled());
    emails.consent(true, "replacement@example.test");
    jdbc.update("UPDATE HOUSEHOLD_USERS SET ROLES='ADMIN' WHERE ID='owner'");
    try {
      assertThrows(ResponseStatusException.class, () -> emails.consent(true, "replacement@example.test"));
      emails.evaluate();
    } finally {
      jdbc.update("UPDATE HOUSEHOLD_USERS SET ROLES='ADMIN,EDITOR,READER' WHERE ID='owner'");
    }
    assertFalse(emails.status().enabled());
    assertTrue(mail.sent.isEmpty());
  }

  @Test void rechecksAtSendAndSuppressesWithdrawnRisksAndOptedOutRetries() {
    optIn();
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("original"), risks());
    emails.evaluate();
    assertTrue(mail.sent.isEmpty());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("new"));
    mail.result = Result.RETRY;
    emails.evaluate();
    var view = inbox.current();
    inbox.decide(new MoneyRiskInbox.Decision(view.revision(), view.items().getFirst().id(), "ACKNOWLEDGE", null));
    clock.now = clock.now.plusSeconds(61);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("newer"));
    emails.evaluate();
    assertEquals(2, mail.sent.size());
    emails.consent(false, null);
    emails.consent(true, ADDRESS);
    clock.now = clock.now.plusSeconds(61);
    emails.evaluate();
    assertEquals(2, mail.sent.size());
  }

  @Test void editorRevocationIsImmediateEvenIfRestoredBeforeTheNextPass() {
    var invitation = access.invite("synthetic");
    assertTrue(access.accept(invitation.code(), "synthetic-invite-password", true).accepted());
    String id = access.users().stream().filter(u -> !u.custodian()).findFirst().orElseThrow().id();
    changeRole(id, "EDITOR");
    signIn(id);
    optIn();
    signIn("owner");
    mail.result = Result.RETRY;
    emails.evaluate();
    assertEquals("owner", AccessContext.userId());
    assertEquals(id, mail.sent.getFirst().user());
    assertEquals("", emails.status().address());
    changeRole(id, "READER");
    signIn(id);
    assertThrows(ResponseStatusException.class, emails::status);
    assertThrows(ResponseStatusException.class, () -> emails.consent(true, ADDRESS));
    signIn("owner");
    changeRole(id, "EDITOR");
    signIn(id);
    assertFalse(emails.status().enabled());
    clock.now = clock.now.plusSeconds(61);
    emails.evaluate();
    assertEquals(1, mail.sent.size());
  }

  private void changeRole(String id, String role) {
    var change = new AccessService.Change(access.user(id).revision(), Set.of(role), "ACTIVE");
    assertTrue(access.change(id, change).accepted());
  }

  @Test void backoffIsBoundedEvenAfterSleepOrProviderRejection() {
    optIn();
    mail.result = Result.RETRY;
    for (int i = 0; i < 10; i++) {
      emails.evaluate();
      clock.now = clock.now.plus(Duration.ofHours(1));
    }
    assertEquals(8, mail.sent.size());
    assertTrue(emails.status().status().contains("could not be confirmed"));
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("after sleep"));
    emails.evaluate();
    clock.now = clock.now.plus(Duration.ofHours(13));
    emails.evaluate();
    assertEquals(9, mail.sent.size());
    when(projection.calculate(any(), anyInt(), anyLong())).thenReturn(risks("rejected"));
    mail.result = Result.FAILED;
    emails.evaluate();
    clock.now = clock.now.plusSeconds(61);
    emails.evaluate();
    assertEquals(10, mail.sent.size());
    assertTrue(emails.status().status().contains("could not be confirmed"));
  }
}
