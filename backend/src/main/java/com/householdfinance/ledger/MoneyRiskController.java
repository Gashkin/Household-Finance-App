package com.householdfinance.ledger;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.*;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.householdfinance.access.AccessContext;
import com.householdfinance.contracts.RiskEmails;
import com.householdfinance.ledger.MoneyRiskInbox.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/risks")
public class MoneyRiskController {
  record Email(Long revision, Boolean enabled, String destination) {}
  record Response(long revision, LocalDate today, LocalDate end, int horizonDays, long bufferMinor,
      boolean hasAccounts, String problem, List<Item> items, List<Event> history, RiskEmails.Status email) {}

  private final MoneyRiskInbox inbox;
  private final RiskEmails emails;
  private final ObjectMapper json;

  public MoneyRiskController(MoneyRiskInbox inbox, RiskEmails emails, ObjectMapper mapper) {
    this.inbox = inbox;
    this.emails = emails;
    this.json = mapper.copy()
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    json.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail);
    for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.String))
      json.coercionConfigFor(LogicalType.Boolean).setCoercion(shape, CoercionAction.Fail);
    for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean))
      json.coercionConfigFor(LogicalType.Textual).setCoercion(shape, CoercionAction.Fail);
  }

  private <T> T body(HttpServletRequest request, Class<T> target) throws IOException {
    byte[] bytes = request.getInputStream().readNBytes(4097);
    try {
      if (bytes.length > 4096) throw new IllegalArgumentException();
      T value = json.readValue(bytes, target);
      if (value == null) throw new IllegalArgumentException();
      return value;
    } catch (IOException invalid) {
      throw new IllegalArgumentException("Invalid risk fields");
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  private Response response(View v) {
    return new Response(v.revision(), v.today(), v.end(), v.horizonDays(), v.bufferMinor(),
        v.hasAccounts(), v.problem(), v.items(), v.history(),
        AccessContext.actor().edits() ? emails.status() : null);
  }

  @GetMapping
  @Transactional
  public Response get() {
    return response(inbox.current());
  }

  @PutMapping("/settings")
  public Response settings(HttpServletRequest request) throws IOException {
    return response(inbox.configure(body(request, Settings.class)));
  }

  @PostMapping("/decision")
  public Response decision(HttpServletRequest request) throws IOException {
    return response(inbox.decide(body(request, Decision.class)));
  }

  /** Always available to an authenticated editor, including when a forecast cannot load. */
  @DeleteMapping("/email")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  public void disable() {
    emails.disable();
  }

  @PutMapping("/email")
  public Response consent(HttpServletRequest request) throws IOException {
    var change = body(request, Email.class);
    if (change.enabled() == null) throw new IllegalArgumentException();
    emails.changeConsent(change.revision(), change.enabled(), change.destination());
    return response(inbox.current());
  }

  @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
  public ResponseEntity<Map<String, String>> rejected(org.springframework.web.server.ResponseStatusException error) {
    return ResponseEntity.status(error.getStatusCode()).body(Map.of("error",
        error.getStatusCode().value() == 409 ? "Money risks changed. Refresh and try again." : "Access denied."));
  }

  @ExceptionHandler({IllegalArgumentException.class, ArithmeticException.class})
  public ResponseEntity<Map<String, String>> invalid() {
    return ResponseEntity.badRequest().body(Map.of("error",
        "Check your risk settings, decision or verified email address and try again."));
  }
}
