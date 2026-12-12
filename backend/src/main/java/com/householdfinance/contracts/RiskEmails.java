package com.householdfinance.contracts;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.ledger.MoneyRiskInbox;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** One generic reminder for a batch of new material occurrences. Never persist a second address. */
@Service
public class RiskEmails {
  public record Status(boolean configured, boolean verified, String address, boolean enabled, String status) {}

  private record Batch(String key, Set<String> ids, int attempts, Instant first, Instant next) {
    Batch reserve(Instant now) {
      return new Batch(key, ids, attempts + 1, first, ReviewEmailTransport.retryAt(now, attempts));
    }
  }

  private static final class State {
    public String destinationHash;
    public Set<String> seen = new HashSet<>();
    public List<Batch> pending = new ArrayList<>();
    public boolean failed;

    boolean permits(String address) {
      return !address.isEmpty() && ReviewEmails.hash(address).equals(destinationHash);
    }
  }

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final AccessService access;
  private final ReviewEmails verification;
  private final ReviewEmailTransport mail;
  private final MoneyRiskInbox inbox;
  private final TransactionTemplate tx;
  private final Clock clock;

  RiskEmails(JdbcTemplate jdbc, ObjectMapper json, AccessService access, ReviewEmails verification,
      ReviewEmailTransport mail, MoneyRiskInbox inbox, PlatformTransactionManager manager, ObjectProvider<Clock> clock) {
    this.jdbc = jdbc;
    this.json = json;
    this.access = access;
    this.verification = verification;
    this.mail = mail;
    this.inbox = inbox;
    this.tx = new TransactionTemplate(manager);
    this.clock = clock.getIfAvailable(Clock::systemUTC);
  }

  public Status status() {
    AccessContext.requireEdit();
    String user = AccessContext.userId();
    var state = read(user);
    String address = verification.verifiedAddress(user);
    boolean enabled = state.permits(address);
    boolean configured = mail.configured();
    String message;
    if (!configured) message = "Email delivery is unavailable. You can still check this inbox.";
    else if (address.isEmpty()) message = "Verify an address in Contracts & subscriptions first.";
    else if (!enabled) message = "Risk emails are off.";
    else if (state.failed) message = "A reminder could not be confirmed. Check this inbox.";
    else if (!state.pending.isEmpty()) message = "A reminder is pending. Retries are limited.";
    else message = "Risk emails are on.";
    return new Status(configured, !address.isEmpty(), address, enabled, message);
  }

  /** Commit consent separately from the refreshed view. No forecast error can undo opt-out. */
  @Transactional
  public void changeConsent(Long revision, boolean enabled, String destination) {
    inbox.advance(revision);
    consent(enabled, destination);
  }

  @Transactional
  public void disable() {
    consent(false, null);
    inbox.invalidateRevision(AccessContext.userId());
  }

  @Transactional
  void consent(boolean enabled, String destination) {
    AccessContext.requireEdit();
    String user = AccessContext.userId();
    if (!AccessContext.actor().equals(editor(user))) AccessService.forbidden();
    if (!enabled) {
      revoke(user);
      return;
    }
    String address = verification.verifiedAddress(user);
    if (!mail.configured() || address.isEmpty() || !address.equals(destination))
      throw new IllegalArgumentException("Check the verified address and email configuration before enabling risk emails.");
    var state = read(user);
    if (!state.permits(address)) {
      state.destinationHash = ReviewEmails.hash(address);
      state.pending.clear();
      state.failed = false;
      save(user, state);
    }
  }

  // Synchronous with the original mutation, including verification of an unchanged address.
  @EventListener
  public void verificationStarted(ReviewEmails.VerificationStarted event) {
    inbox.invalidateRevision(event.user());
    revoke(event.user());
  }

  @EventListener
  public void capabilitiesChanged(AccessService.CapabilitiesChanged event) {
    if (editor(event.userId()) == null) {
      inbox.invalidateRevision(event.userId());
      revoke(event.userId());
    }
  }

  private void revoke(String user) {
    var state = read(user);
    if (state.destinationHash == null) return;
    state.destinationHash = null;
    state.pending.clear();
    save(user, state); // Keep deduplication if the editor later opts in again.
  }

  private AccessContext.Actor editor(String user) {
    var u = access.user(user);
    if (u == null || !u.accepted()) return null;
    var actor = access.active(user, u.revision());
    return actor != null && actor.edits() ? actor : null;
  }

  @EventListener(ApplicationReadyEvent.class)
  @Scheduled(initialDelay = 90_000, fixedDelay = 60_000)
  public void evaluate() {
    if (!mail.configured()) return;
    var users = jdbc.queryForList("SELECT OWNER_ID FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL'", String.class);
    for (String user : users) {
      try {
        if (read(user).destinationHash == null) continue;
        // Commit the reservation and backoff before IO, even on the first attempt.
        Batch reserved = tx.execute(ignored -> evaluate(user, null));
        if (reserved != null) tx.executeWithoutResult(ignored -> evaluate(user, reserved));
      } catch (RuntimeException unavailable) {
        // A bad source or failed transaction must not block startup or another user's inbox.
        org.slf4j.LoggerFactory.getLogger(RiskEmails.class).warn("Unable to process a risk email. Check the in-app inbox.");
      }
    }
  }

  // The workspace write guard serializes both phases against access, consent and source changes.
  private Batch evaluate(String user, Batch reserved) {
    var state = read(user);
    var actor = editor(user);
    String address = verification.verifiedAddress(user);
    if (actor == null || !state.permits(address)) {
      revoke(user);
      return null;
    }
    if (!mail.configured() || (reserved != null && !state.pending.contains(reserved))) return null;
    var previous = AccessContext.actor();
    try {
      AccessContext.enter(actor);
      var eligible = inbox.eligible();
      var now = clock.instant();
      if (eligible.isEmpty()) {
        // Keep the original key and retry window through a temporary loss of evidence.
        if (state.pending.removeIf(b -> ReviewEmailTransport.expired(b.first(), now))) {
          state.failed = true;
          save(user, state);
        }
        return null;
      }
      var open = eligible.orElseThrow();
      if (reserved == null) return reserve(user, state, open, now);
      dispatch(address, state, open, reserved, now);
      save(user, state);
      return null;
    } finally {
      if (previous == null) AccessContext.clear();
      else AccessContext.enter(previous);
    }
  }

  private void dispatch(String address, State state, Set<String> open, Batch batch, Instant now) {
    state.pending.remove(batch);
    var live = new HashSet<>(batch.ids());
    live.retainAll(open);
    // An occurrence withdrawn before the first IO (e.g. snooze) can still be delivered when it wakes.
    if (batch.attempts() == 1) {
      state.seen.removeAll(batch.ids());
      state.seen.addAll(live);
    }
    if (live.isEmpty()) return;
    if (ReviewEmailTransport.expired(batch.first(), now)) {
      state.failed = true;
      return;
    }
    var result = mail.riskReminder(address, "risk-reminder/" + batch.key());
    if (result == ReviewEmailTransport.Result.RETRY && batch.attempts() < ReviewEmailTransport.MAX_ATTEMPTS)
      state.pending.add(new Batch(batch.key(), live, batch.attempts(), batch.first(), batch.next()));
    else state.failed = result != ReviewEmailTransport.Result.ACCEPTED;
  }

  private Batch reserve(String user, State state, Set<String> open, Instant now) {
    boolean changed = state.pending.removeIf(batch -> {
      if (Collections.disjoint(open, batch.ids())) return true;
      if (!ReviewEmailTransport.expired(batch.first(), now) && batch.attempts() < ReviewEmailTransport.MAX_ATTEMPTS)
        return false;
      state.failed = true;
      return true;
    });
    var due = state.pending.stream().filter(batch -> !batch.next().isAfter(now)).findFirst().orElse(null);
    if (due == null) {
      var fresh = new HashSet<>(open);
      fresh.removeAll(state.seen);
      if (fresh.isEmpty()) {
        if (changed) save(user, state);
        return null;
      }
      state.seen.addAll(fresh);
      due = new Batch(UUID.randomUUID().toString(), fresh, 0, now, now);
    } else {
      state.pending.remove(due);
    }
    var reserved = due.reserve(now);
    state.pending.add(reserved);
    save(user, state);
    return reserved;
  }

  private State read(String user) {
    return jdbc.query("SELECT PAYLOAD FROM LEDGER_REVIEW_RECORDS WHERE KIND='RISK_EMAIL' AND OWNER_ID=?", (rs, i) -> {
      try { return json.readValue(rs.getString(1), State.class); }
      catch (JsonProcessingException e) { throw new IllegalStateException("Invalid risk email state"); }
    }, user).stream().findFirst().orElseGet(State::new);
  }

  private void save(String user, State state) {
    String payload;
    try { payload = json.writeValueAsString(state); }
    catch (JsonProcessingException e) { throw new IllegalStateException("Could not save risk email state"); }
    if (jdbc.update("UPDATE LEDGER_REVIEW_RECORDS SET PAYLOAD=?, REVISION=REVISION+1 WHERE KIND='RISK_EMAIL' AND OWNER_ID=?",
        payload, user) == 0)
      jdbc.update("INSERT INTO LEDGER_REVIEW_RECORDS (ID, OWNER_ID, KIND, REVISION, PAYLOAD) VALUES (?,?,'RISK_EMAIL',1,?)",
          UUID.randomUUID().toString(), user, payload);
  }
}
