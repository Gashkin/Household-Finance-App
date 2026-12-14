package com.householdfinance.contracts;

import com.householdfinance.access.AccessContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.householdfinance.contracts.ContractReview.*;

@Service
class ReviewEmails {
  record VerificationStarted(String user) {}
  record Preferences(String address, boolean verified, boolean enabled, String challenge,
      String codeHash, Instant codeExpires, Instant requestedAt, int attempts) {}
  record Status(boolean configured, String address, boolean verified, boolean enabled,
      List<Map<String, Object>> deliveries) {}
  record Delivery(String id, String user, String contract, String term, String timing, String address,
      String state, int attempts, Instant first, Instant next) {}

  private final JdbcTemplate jdbc;
  private final ContractStore store;
  private final ContractAlerts alerts;
  private final ReviewEmailTransport mail;
  private final ApplicationEventPublisher events;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  ReviewEmails(JdbcTemplate jdbc, ContractStore store, ContractAlerts alerts, ReviewEmailTransport mail,
      PlatformTransactionManager manager, ObjectProvider<Clock> clock, ApplicationEventPublisher events) {
    this.jdbc = jdbc; this.store = store; this.alerts = alerts; this.mail = mail;
    this.events = events;
    this.tx = new TransactionTemplate(manager);
    this.clock = clock.getIfAvailable(Clock::systemUTC);
  }

  String verifiedAddress(String user) {
    var p = preferences(user);
    return p != null && p.verified() ? p.address() : "";
  }

  Status status() {
    AccessContext.requireEdit();
    String user = AccessContext.userId();
    var p = preferences(user);
    var counts = jdbc.queryForList("SELECT STATE, COUNT(*) AS TOTAL FROM REVIEW_EMAIL_DELIVERIES WHERE USER_ID=? GROUP BY STATE", user);
    return new Status(mail.configured(), p == null ? "" : p.address(), p != null && p.verified(),
        p != null && p.enabled(), counts);
  }

  void requestVerification(String address) {
    AccessContext.requireEdit();
    require(mail.configured(), "Email reminders are not configured on this installation.");
    require(address != null && address.length() <= 254
        && address.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"), "Enter a valid email address.");
    String user = AccessContext.userId();
    String code = String.format(java.util.Locale.ROOT, "%08d", random.nextInt(100_000_000));
    String challenge = UUID.randomUUID().toString();
    // Commit the rate limit and invalidation before any external side effect.
    tx.executeWithoutResult(ignored -> {
      var p = preferences(user);
      require(p == null || !p.requestedAt().plus(Duration.ofMinutes(10)).isAfter(clock.instant()),
          "Wait 10 minutes before requesting another verification email.");
      jdbc.update("MERGE INTO REVIEW_EMAIL_PREFERENCES KEY(USER_ID) VALUES(?,?,FALSE,FALSE,?,?,?,?,0)",
          user, address, challenge, hash(challenge + ":" + code), timestamp(clock.instant().plusSeconds(600)), timestamp(clock.instant()));
      suppress(user);
      events.publishEvent(new VerificationStarted(user));
    });
    if (mail.verification(address, code, "review-verify/" + challenge) != ReviewEmailTransport.Result.ACCEPTED)
      throw new IllegalArgumentException("Verification delivery could not be confirmed. Check the address and mail configuration; try again after 10 minutes.");
  }

  void verify(String code) {
    AccessContext.requireEdit();
    String user = AccessContext.userId();
    boolean success = Boolean.TRUE.equals(tx.execute(ignored -> {
      var p = preferences(user);
      if (p == null || p.codeHash() == null || p.attempts() >= 5 || p.codeExpires() == null
          || !p.codeExpires().isAfter(clock.instant())) return false;
      jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET CODE_ATTEMPTS=CODE_ATTEMPTS+1 WHERE USER_ID=?", user);
      if (code == null || !code.matches("[0-9]{8}") || !MessageDigest.isEqual(
          hash(p.challenge() + ":" + code).getBytes(StandardCharsets.UTF_8), p.codeHash().getBytes(StandardCharsets.UTF_8))) return false;
      jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET VERIFIED=TRUE,CODE_HASH=NULL,CHALLENGE=NULL,CODE_EXPIRES=NULL WHERE USER_ID=?", user);
      return true;
    }));
    require(success, "Invalid or expired verification code. Request a new code after the cooldown.");
  }

  void consent(Boolean enabled) {
    AccessContext.requireEdit();
    require(enabled != null, "Choose whether to enable email reminders.");
    String user = AccessContext.userId();
    tx.executeWithoutResult(ignored -> {
      var p = preferences(user);
      if (enabled) require(mail.configured() && p != null && p.verified(), "Verify your email address before enabling reminders.");
      jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET ENABLED=? WHERE USER_ID=?", enabled, user);
      if (!enabled) suppress(user);
    });
  }

  private void suppress(String user) {
    jdbc.update("UPDATE REVIEW_EMAIL_DELIVERIES SET STATE='SUPPRESSED' WHERE USER_ID=? AND STATE IN ('READY','RETRY')", user);
  }

  @EventListener
  public void capabilitiesChanged(com.householdfinance.access.AccessService.CapabilitiesChanged event) {
    tx.executeWithoutResult(ignored -> {
      if (!eligibleUser(event.userId())) {
        jdbc.update("UPDATE REVIEW_EMAIL_PREFERENCES SET ENABLED=FALSE WHERE USER_ID=?", event.userId());
        suppress(event.userId());
      }
    });
  }

  @EventListener(ApplicationReadyEvent.class)
  @Scheduled(initialDelay = 90_000, fixedDelay = 60_000)
  public void evaluate() {
    if (!mail.configured()) return;
    tx.executeWithoutResult(ignored -> {
      for (String user : store.readers()) {
        var p = preferences(user);
        if (p == null || !p.enabled() || !p.verified() || !eligibleUser(user)) continue;
        for (var saved : store.visible(user)) {
          var term = saved.record().asOf(alerts.today());
          String timing = deadline(term, alerts.today()).timing();
          if (!eligible(user, saved.id(), term.id(), timing)) continue;
          String id = hash(user + ":" + saved.id() + ":" + term.id() + ":" + timing);
          if (jdbc.queryForObject("SELECT COUNT(*) FROM REVIEW_EMAIL_DELIVERIES WHERE ID=?", Long.class, id) == 0)
            jdbc.update("INSERT INTO REVIEW_EMAIL_DELIVERIES VALUES(?,?,?,?,?,?,'READY',0,NULL,?)",
                id, user, saved.id(), term.id(), timing, p.address(), timestamp(clock.instant()));
        }
      }
    });
    // Bound each scheduler pass. Reservation commits BEFORE IO, including the first-attempt timestamp.
    var ids = jdbc.queryForList("SELECT ID FROM REVIEW_EMAIL_DELIVERIES WHERE STATE IN ('READY','RETRY') AND NEXT_ATTEMPT<=? ORDER BY NEXT_ATTEMPT LIMIT 10",
        String.class, timestamp(clock.instant()));
    for (String id : ids) dispatch(id);
  }

  void dispatch(String id) {
    var reserved = tx.execute(ignored -> {
      var d = delivery(id);
      if (d == null || !List.of("READY", "RETRY").contains(d.state()) || d.next().isAfter(clock.instant())) return false;
      var now = clock.instant();
      if (d.first() != null && ReviewEmailTransport.expired(d.first(), now)) {
        state(id, "UNKNOWN"); return false;
      }
      if (d.attempts() >= ReviewEmailTransport.MAX_ATTEMPTS) { state(id, "UNKNOWN"); return false; }
      jdbc.update("UPDATE REVIEW_EMAIL_DELIVERIES SET FIRST_ATTEMPT=COALESCE(FIRST_ATTEMPT,?),ATTEMPTS=ATTEMPTS+1,NEXT_ATTEMPT=? WHERE ID=?",
          timestamp(now), timestamp(ReviewEmailTransport.retryAt(now, d.attempts())), id);
      return true;
    });
    if (!Boolean.TRUE.equals(reserved)) return;
    tx.executeWithoutResult(ignored -> {
      var d = delivery(id);
      var p = preferences(d.user());
      if (!List.of("READY", "RETRY").contains(d.state())) return;
      // The machine may have slept after reservation. Recheck the window at the IO boundary too.
      if (d.first() == null || ReviewEmailTransport.expired(d.first(), clock.instant())) { state(id, "UNKNOWN"); return; }
      if (p == null || !p.enabled() || !p.verified() || !p.address().equals(d.address())
          || !eligible(d.user(), d.contract(), d.term(), d.timing())) {
        state(id, "SUPPRESSED"); return;
      }
      // The application's existing write guard serializes revocation against this bounded send.
      var result = mail.reminder(d.address(), "review-reminder/" + id);
      state(id, switch (result) {
        case ACCEPTED -> "ACCEPTED";
        case RETRY -> "RETRY";
        case FAILED -> "FAILED";
      });
    });
  }

  private boolean eligibleUser(String user) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM HOUSEHOLD_USERS WHERE ID=? AND STATE='ACTIVE' AND (',' || ROLES || ',') LIKE '%,EDITOR,%'", Long.class, user) == 1;
  }

  private boolean eligible(String user, String id, String termId, String timing) {
    if (!eligibleUser(user)) return false;
    var saved = store.visible(id, user);
    if (saved == null) return false;
    var term = saved.record().asOf(alerts.today());
    var deadline = deadline(term, alerts.today());
    if (!term.id().equals(termId) || !term.terms().reviewEnabled() || !deadline.timing().equals(timing)
        || !(deadline.stage() == Stage.DUE || deadline.stage() == Stage.OVERDUE)) return false;
    var a = store.alert(id, termId, user);
    return a == null || !Objects.equals(a.timing(), timing) || (a.disposition() != Disposition.DISMISSED
        && (a.until() == null || !a.until().isAfter(alerts.today())));
  }

  private void state(String id, String state) { jdbc.update("UPDATE REVIEW_EMAIL_DELIVERIES SET STATE=? WHERE ID=?", state, id); }

  private Preferences preferences(String user) {
    return jdbc.query("SELECT * FROM REVIEW_EMAIL_PREFERENCES WHERE USER_ID=?", (r, i) -> new Preferences(
        r.getString("ADDRESS"), r.getBoolean("VERIFIED"), r.getBoolean("ENABLED"), r.getString("CHALLENGE"),
        r.getString("CODE_HASH"), instant(r.getTimestamp("CODE_EXPIRES")), instant(r.getTimestamp("REQUESTED_AT")), r.getInt("CODE_ATTEMPTS")), user).stream().findFirst().orElse(null);
  }

  private Delivery delivery(String id) {
    return jdbc.query("SELECT * FROM REVIEW_EMAIL_DELIVERIES WHERE ID=?", (r, i) -> new Delivery(id,
        r.getString("USER_ID"), r.getString("CONTRACT_ID"), r.getString("TERM_ID"), r.getString("TIMING"),
        r.getString("ADDRESS"), r.getString("STATE"), r.getInt("ATTEMPTS"), instant(r.getTimestamp("FIRST_ATTEMPT")),
        instant(r.getTimestamp("NEXT_ATTEMPT"))), id).stream().findFirst().orElse(null);
  }

  static String hash(String value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }
  private static Timestamp timestamp(Instant value) { return Timestamp.from(value); }
  private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
}
