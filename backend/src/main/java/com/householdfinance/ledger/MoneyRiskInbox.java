package com.householdfinance.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.ledger.MoneyRiskProjection.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Keep decisions and their provenance, never a second copy of the user's forecast. */
@Service
@Transactional
public class MoneyRiskInbox {
  private static final ZoneId DUBLIN = ZoneId.of("Europe/Dublin");
  private static final String KIND = "MONEY_RISKS";
  private static final long MAX_BUFFER = 100_000_000L;

  public record Settings(Long revision, Integer horizonDays, String bufferEuro) {}
  public record Decision(Long revision, String id, String action, LocalDate until) {}
  public record Item(String id, String state, LocalDate until, Risk risk) {}
  public record Event(String id, String kind, LocalDate date, String event, Instant at, LocalDate until) {}
  public record View(long revision, LocalDate today, LocalDate end, int horizonDays, long bufferMinor,
      boolean hasAccounts, String problem, List<Item> items, List<Event> history) {}

  // A material change or a recurrence after resolution gets a new delivery identity.
  private record Occurrence(String id, String kind, LocalDate date, String fingerprint,
      String state, LocalDate until) {
    Occurrence with(String value, LocalDate wake) {
      return new Occurrence(id, kind, date, fingerprint, value, wake);
    }
    Event event(String name, Instant at) {
      return new Event(id, kind, date, name, at, name.equals("SNOOZED") ? until : null);
    }
  }
  private record Saved(int horizonDays, long bufferMinor, Map<String, Occurrence> active,
      List<Event> history) {}
  private record Version(long revision, Saved saved, boolean persisted) {}

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final MoneyRiskProjection projection;
  private final Clock clock;

  public MoneyRiskInbox(JdbcTemplate jdbc, ObjectMapper json, MoneyRiskProjection projection,
      ObjectProvider<Clock> clock) {
    this.jdbc = jdbc;
    this.json = json;
    this.projection = projection;
    this.clock = clock.getIfAvailable(Clock::systemUTC);
  }

  public View current() {
    AccessContext.requireRead();
    return reconcile(read(), null, null);
  }

  public View configure(Settings change) {
    AccessContext.requireEdit();
    var current = read();
    checkRevision(current, change.revision());
    return reconcile(current, change, null);
  }

  public View decide(Decision decision) {
    AccessContext.requireEdit();
    var current = read();
    checkRevision(current, decision.revision());
    return reconcile(current, null, decision);
  }

  /** Advance consent without projecting. Revocation must not depend on valid forecast sources. */
  public void advance(Long revision) {
    AccessContext.requireEdit();
    var current = read();
    checkRevision(current, revision);
    save(current, current.saved());
  }

  /** Invalidate stale consent forms on verification restart or editor loss, even for the same address. */
  public void invalidateRevision(String user) {
    jdbc.update("""
        UPDATE LEDGER_REVIEW_RECORDS SET REVISION=REVISION+1 WHERE ID=? AND OWNER_ID=? AND KIND=?
        """, id(user), user, KIND);
  }

  /** An unavailable projection must suspend retries, whereas an empty set cancels them. */
  public Optional<Set<String>> eligible() {
    AccessContext.requireEdit();
    var view = current();
    if (view.problem() != null) return Optional.empty();
    return Optional.of(view.items().stream().filter(i -> i.state().equals("OPEN")).map(Item::id)
        .collect(Collectors.toUnmodifiableSet()));
  }

  private static void checkRevision(Version current, Long revision) {
    require(revision != null && revision >= 0);
    if (current.revision() != revision) throw stale();
  }

  private static ResponseStatusException stale() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "Money risks changed. Refresh and try again.");
  }

  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("Check the risk settings or decision and try again.");
  }

  private View reconcile(Version version, Settings settings, Decision decision) {
    Instant now = clock.instant();
    LocalDate today = now.atZone(DUBLIN).toLocalDate();
    Saved old = version.saved();
    int days = old.horizonDays();
    long buffer = old.bufferMinor();
    if (settings != null) {
      require(settings.horizonDays() != null);
      days = settings.horizonDays();
      buffer = LedgerService.money(settings.bufferEuro());
      require(validRange(days, buffer));
    }
    Result result = projection.calculate(today, days, buffer);
    var history = new ArrayList<>(old.history());
    var active = new LinkedHashMap<String, Occurrence>();
    var items = new ArrayList<Item>();
    boolean applied = false;
    for (Finding finding : result.findings()) {
      Risk risk = finding.risk();
      Occurrence previous = old.active().get(finding.key());
      Occurrence current = previous;
      if (previous == null || !previous.fingerprint().equals(finding.fingerprint())) {
        current = new Occurrence(UUID.randomUUID().toString(), risk.kind(), risk.date(),
            finding.fingerprint(), "OPEN", null);
        history.add(current.event(previous == null ? "OPENED" : "CHANGED", now));
      } else if (current.until() != null && !today.isBefore(current.until())) {
        current = current.with("OPEN", null);
        history.add(current.event("REOPENED", now));
      }
      if (decision != null && current.id().equals(decision.id())) {
        if (current != previous) throw stale();
        current = apply(current, decision, today);
        history.add(current.event(current.state().equals("OPEN") ? "REOPENED" : current.state(), now));
        applied = true;
      }
      if (active.put(finding.key(), current) != null)
        throw new IllegalStateException("Duplicate risk occurrence");
      items.add(new Item(current.id(), current.state(), current.until(), risk));
    }
    if (decision != null && !applied) throw stale();

    // An unavailable calculation is not evidence that any missing warning is resolved.
    old.active().forEach((key, prior) -> {
      if (active.containsKey(key)) return;
      if (result.problem() != null) active.put(key, prior);
      else history.add(prior.event("RESOLVED", now));
    });
    Saved next = new Saved(days, buffer, active, history);
    long revision = version.revision();
    if (!old.equals(next)) revision = save(version, next);
    return new View(revision, today, today.plusDays(days), days, buffer, result.hasAccounts(),
        result.problem(), List.copyOf(items), List.copyOf(history.reversed()));
  }

  private Occurrence apply(Occurrence target, Decision change, LocalDate today) {
    LocalDate until = change.until();
    require(change.action() != null && (until == null || change.action().equals("SNOOZE")));
    return switch (change.action()) {
      case "ACKNOWLEDGE" -> {
        require(target.state().equals("OPEN"));
        yield target.with("ACKNOWLEDGED", null);
      }
      case "SNOOZE" -> {
        require(target.state().equals("OPEN") && until != null && until.isAfter(today)
            && !until.isAfter(today.plusDays(90)));
        yield target.with("SNOOZED", until);
      }
      case "REOPEN" -> {
        require(!target.state().equals("OPEN"));
        yield target.with("OPEN", null);
      }
      default -> throw new IllegalArgumentException("Unknown risk action");
    };
  }

  private static String id(String user) {
    return UUID.nameUUIDFromBytes((user + ":money-risks").getBytes(StandardCharsets.UTF_8)).toString();
  }

  private Version read() {
    String user = AccessContext.userId();
    return jdbc.query("""
        SELECT REVISION,PAYLOAD FROM LEDGER_REVIEW_RECORDS
        WHERE ID=? AND OWNER_ID=? AND KIND=?
        """, (rs, n) -> new Version(rs.getLong(1), decode(json, rs.getString(2)), true),
        id(user), user, KIND).stream().findFirst()
        .orElseGet(() -> {
          // Even an empty inbox may display a verified address. Its first revision uses
          // GBD-40's durable challenge timestamp (requests are at least ten minutes apart).
          // No placeholder row is created by viewing an otherwise empty restore target.
          long generation = jdbc.query("""
              SELECT REQUESTED_AT FROM REVIEW_EMAIL_PREFERENCES WHERE USER_ID=? AND VERIFIED=TRUE
              """, (rs, n) -> rs.getTimestamp(1).toInstant().toEpochMilli(), user)
              .stream().findFirst().orElse(0L);
          return new Version(generation, new Saved(30, 0, Map.of(), List.of()), false);
        });
  }

  private long save(Version previous, Saved saved) {
    long revision = Math.incrementExact(previous.revision());
    String user = AccessContext.userId();
    String payload;
    try {
      payload = json.writeValueAsString(saved);
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("Risk history could not be saved");
    }
    // The workspace guard also serializes first use and offline catch-up with ledger edits.
    if (!previous.persisted()) {
      jdbc.update("""
          INSERT INTO LEDGER_REVIEW_RECORDS(ID, OWNER_ID, KIND, REVISION, PAYLOAD) VALUES(?,?,?,?,?)
          """, id(user), user, KIND, revision, payload);
    } else if (jdbc.update("""
        UPDATE LEDGER_REVIEW_RECORDS SET REVISION=?, PAYLOAD=?
        WHERE ID=? AND OWNER_ID=? AND KIND=? AND REVISION=?
        """, revision, payload, id(user), user, KIND, previous.revision()) != 1) throw stale();
    return revision;
  }

  private static Saved decode(ObjectMapper json, String payload) {
    try {
      return json.readValue(payload, Saved.class);
    } catch (java.io.IOException error) {
      throw new IllegalArgumentException("Invalid money risk records");
    }
  }

  private static boolean validRange(int days, long buffer) {
    return days >= 1 && days <= 90 && buffer >= 0 && buffer <= MAX_BUFFER;
  }

  /** No free text, account names or stored financial calculations may enter restored history. */
  public static void validateRestored(JdbcTemplate jdbc, ObjectMapper json) {
    var kinds = Set.of("CASH", "BUFFER", "CARD", "EVIDENCE");
    var events = Set.of("OPENED", "CHANGED", "ACKNOWLEDGED", "SNOOZED", "REOPENED", "RESOLVED");
    jdbc.query("""
        SELECT ID, OWNER_ID, REVISION, PAYLOAD FROM LEDGER_REVIEW_RECORDS WHERE KIND=?
        """, rs -> {
      try {
        String user = rs.getString(2);
        require(id(user).equals(rs.getString(1)) && rs.getLong(3) > 0);
        Saved s = decode(json, rs.getString(4));
        require(validRange(s.horizonDays(), s.bufferMinor()));
        var ids = new HashSet<String>();
        s.active().forEach((key, a) -> {
          require(key.matches("[a-f0-9]{64}") && a.fingerprint().matches("[a-f0-9]{64}")
              && UUID.fromString(a.id()).toString().equals(a.id()) && ids.add(a.id())
              && kinds.contains(a.kind()) && a.date() != null
              && Set.of("OPEN", "ACKNOWLEDGED", "SNOOZED").contains(a.state())
              && (a.until() != null) == a.state().equals("SNOOZED"));
        });
        for (Event e : s.history()) {
          require(UUID.fromString(e.id()).toString().equals(e.id()) && kinds.contains(e.kind())
              && events.contains(e.event()) && e.at() != null && e.date() != null
              && (e.until() != null) == e.event().equals("SNOOZED"));
        }
      } catch (RuntimeException invalid) {
        throw new IllegalArgumentException("Invalid restored money risk history");
      }
    }, KIND);
  }
}
