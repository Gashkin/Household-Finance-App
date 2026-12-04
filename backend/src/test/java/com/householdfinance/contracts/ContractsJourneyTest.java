package com.householdfinance.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.CommitmentService;
import com.householdfinance.ledger.LedgerService;
import com.householdfinance.workspace.WorkspaceFilter;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static com.householdfinance.contracts.ContractReview.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "workspace.password=synthetic-contract-owner-password",
    "workspace.time-zone=Europe/Dublin",
    "spring.datasource.url=jdbc:h2:mem:contract-journey;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
class ContractsJourneyTest {
  private static final String OWNER = "synthetic-contract-owner-password";
  private static final String MEMBER = "synthetic-contract-member-password";
  private static final String API = "/api/contracts";
  private static final LocalDate JULY = LocalDate.of(2026, 7, 1);
  private static final DatedEvidence UNKNOWN = new DatedEvidence(Certainty.UNKNOWN, null, null, null);

  static class MutableClock extends Clock {
    volatile Instant now = Instant.parse("2026-06-30T23:30:00Z");
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    @Override public Instant instant() { return now; }
  }

  @TestConfiguration
  static class TestClock {
    @Bean MutableClock testClock() { return new MutableClock(); }
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired WorkspaceFilter sessions;
  @Autowired MutableClock clock;
  @Autowired ContractAlerts scheduler;
  @Autowired CommitmentService commitments;
  @Autowired LedgerService ledger;
  @Autowired ActivityReviewService review;
  Cookie owner;

  @BeforeEach
  void start() throws Exception {
    clock.now = Instant.parse("2026-06-30T23:30:00Z");
    sessions.revokeAll();
    for (String table : List.of("CONTRACT_REVIEW_ALERTS", "HOUSEHOLD_CONTRACTS", "LEDGER_REVIEW_RECORDS",
        "LEDGER_AUDIT", "LEDGER_ENTRIES", "LEDGER_ACCOUNTS", "ACCESS_AUDIT", "HOUSEHOLD_USERS")) {
      jdbc.update("DELETE FROM " + table);
    }
    owner = login("owner", OWNER);
  }

  @Test
  void verifiedCutoffAndLocalMidnightDriveDeduplicatedDurableSnoozeAndDismissal() throws Exception {
    clock.now = Instant.parse("2026-06-30T22:59:00Z");
    var input = createInput("Synthetic broadband", terms("Synthetic ISP", JULY.minusMonths(2),
        new DatedEvidence(Certainty.ESTIMATED, JULY.plusDays(2), "Synthetic order", null), verified(JULY.plusDays(30)),
        null, true, null));
    var created = call("POST", API, owner, input, 201);
    call("POST", API, owner, input, 409);
    String id = id(created);
    String term = term(created);
    String alert = API + "/alerts/" + id + "/" + term;
    var earlier = notification(owner);
    assertEquals("UPCOMING", earlier.path("stage").asText());
    assertFalse(earlier.path("unread").asBoolean());
    assertEquals(JULY.toString(), earlier.path("target").asText());
    assertEquals(JULY.plusDays(30).toString(), earlier.path("cutoff").asText());

    clock.now = Instant.parse("2026-06-30T23:00:00Z");
    scheduler.evaluate();
    scheduler.evaluate();
    var due = notification(owner);
    assertEquals("DUE", due.path("stage").asText());
    assertEquals(JULY.toString(), call("GET", API + "/alerts", owner, null, 200).path("today").asText());
    assertTrue(due.path("unread").asBoolean());
    assertEquals(1, countAlerts());
    String timing = due.path("timing").asText();
    call("POST", alert, owner, new ContractAlerts.Change(ContractAlerts.Action.MARK_READ, null, timing), 204);
    scheduler.evaluate();
    assertFalse(notification(owner).path("unread").asBoolean());
    call("POST", alert, owner, new ContractAlerts.Change(ContractAlerts.Action.SNOOZE, JULY, timing), 400);
    call("POST", alert, owner, new ContractAlerts.Change(ContractAlerts.Action.SNOOZE, JULY.plusDays(2), timing), 204);

    clock.now = Instant.parse("2026-07-01T23:05:00Z");
    assertEquals(JULY.plusDays(2).toString(), notification(login("owner", OWNER)).path("snoozedUntil").asText());
    clock.now = Instant.parse("2026-07-02T23:05:00Z");
    owner = login("owner", OWNER);
    scheduler.evaluate();
    assertEquals("OVERDUE", notification(owner).path("stage").asText());
    assertTrue(notification(owner).path("unread").asBoolean());
    call("POST", alert, owner, new ContractAlerts.Change(ContractAlerts.Action.DISMISS, null, timing), 204);
    scheduler.evaluate();
    assertTrue(notification(owner).path("dismissed").asBoolean());
    assertEquals(1, countAlerts());

    var revised = terms("Synthetic ISP", JULY.minusMonths(2), UNKNOWN, verified(JULY.plusDays(35)),
        JULY, true, null);
    call("PUT", API + "/" + id + "/terms/" + term, owner,
        new ContractsService.Edit(1L, "Synthetic broadband", null, revised), 200);
    assertTrue(notification(owner).path("unread").asBoolean());
    assertFalse(notification(owner).path("dismissed").asBoolean());
    call("POST", alert, owner, new ContractAlerts.Change(ContractAlerts.Action.MARK_READ, null, timing), 400);
    assertEquals(1, countAlerts());
    assertEquals(1, call("GET", API, owner, null, 200).size());
  }

  @Test
  void rollingCancellationIntentAndFutureOutcomesPreserveHistoryAndCashFlow() throws Exception {
    var bill = seedBill();
    var created = call("POST", API, owner, createInput("Synthetic streaming", terms("Synthetic Video",
        JULY.minusMonths(1), UNKNOWN, UNKNOWN, JULY.minusDays(1), true, bill)), 201);
    String id = id(created);
    String root = API + "/" + id;
    String path = root + "/terms/" + term(created);
    call("POST", path + "/attempt", owner, new ContractsService.AttemptInput(1L, Decision.CANCEL, JULY, "Synthetic email"), 400);
    var decision = new ContractsService.DecisionInput(1L, Decision.CANCEL, JULY, "Synthetic low usage");
    var accepted = call("POST", path + "/decision", owner, decision, 200);
    assertEquals("ACTIVE", accepted.at("/summary/status").asText());
    assertTrue(accepted.at("/terms/0/term/confirmation").isNull());
    assertEquals("OVERDUE", notification(owner).path("stage").asText());
    call("POST", path + "/decision", owner, decision, 409);
    call("POST", path + "/attempt", owner, new ContractsService.AttemptInput(2L, Decision.CANCEL, JULY, "Synthetic portal request"), 200);
    var nextStart = JULY.plusDays(1);
    var replacement = terms("Synthetic Replacement", nextStart, UNKNOWN, UNKNOWN, nextStart, true, bill);
    var invalid = new ContractsService.ConfirmInput(3L, Outcome.RENEWED, JULY, nextStart, "Synthetic evidence", replacement);
    call("POST", path + "/confirmation", owner, invalid, 400);
    assertEquals(3, call("GET", root, owner, null, 200).path("revision").asLong());

    var switched = call("POST", path + "/confirmation", owner,
        new ContractsService.ConfirmInput(3L, Outcome.SWITCHED, JULY, nextStart, "Synthetic provider letter", replacement), 200);
    assertEquals("Synthetic Video", switched.at("/summary/provider").asText());
    assertEquals("SWITCHED", switched.at("/terms/0/term/confirmation/outcome").asText());
    assertEquals(2, switched.path("terms").size());
    String nextPath = root + "/terms/" + switched.path("latestTermId").asText();

    clock.now = Instant.parse("2026-07-01T23:10:00Z");
    owner = login("owner", OWNER);
    var now = call("GET", root, owner, null, 200);
    assertEquals("Synthetic Replacement", now.at("/summary/provider").asText());
    assertEquals("DUE", notification(owner).path("stage").asText());
    call("POST", nextPath + "/confirmation", owner,
        new ContractsService.ConfirmInput(4L, Outcome.CANCELLED, nextStart, nextStart.plusDays(1), "Synthetic written cancellation", null), 200);
    assertEquals("ACTIVE", call("GET", root, owner, null, 200).at("/summary/status").asText());

    clock.now = Instant.parse("2026-07-02T23:10:00Z");
    owner = login("owner", OWNER);
    assertEquals("CLOSED", call("GET", root, owner, null, 200).at("/summary/status").asText());
    var reactivated = call("POST", root + "/reactivate", owner, new ContractsService.Reactivate(5L,
        terms("Synthetic Replacement", JULY.plusDays(2), UNKNOWN, UNKNOWN, null, false, null)), 200);
    assertEquals("ACTIVE", reactivated.at("/summary/status").asText());
    assertEquals(3, reactivated.path("terms").size());
    assertEquals(1, reactivated.at("/terms/0/term/decisions").size());
    assertEquals(1, reactivated.at("/terms/0/term/attempts").size());
    assertEquals(2, call("GET", API + "/alerts", owner, null, 200).path("notifications").size());
    assertEquals(1, call("GET", "/api/forecast/commitments", owner, null, 200).at("/state/revision").asLong());
    assertEquals(1, call("GET", "/api/forecast/commitments", owner, null, 200).at("/state/schedules").size());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM LEDGER_ENTRIES", Integer.class));
  }

  @Test
  void privateAndSharedContractsEnforceOwnershipAcrossDeepLinksAlertsExportAndReferences() throws Exception {
    var reader = enrol("syntheticreader", "ADMIN", "READER");
    var editor = enrol("syntheticeditor", "EDITOR");
    var bill = seedBill();
    var created = call("POST", API, owner, createInput("Synthetic private subscription",
        terms("Synthetic service", JULY, UNKNOWN, UNKNOWN, JULY, true, bill)), 201);
    String path = API + "/" + id(created);
    String alertPath = API + "/alerts/" + id(created) + "/" + term(created);
    for (Cookie member : List.of(reader, editor)) {
      assertTrue(call("GET", API, member, null, 200).isEmpty());
      assertTrue(call("GET", API + "/export", member, null, 200).isEmpty());
      assertTrue(call("GET", API + "/alerts", member, null, 200).path("notifications").isEmpty());
      call("GET", path, member, null, 404);
      call("POST", alertPath, member, new ContractAlerts.Change(ContractAlerts.Action.MARK_READ, null, "synthetic"), 404);
    }
    call("GET", API + "/links", reader, null, 403);
    call("GET", API + "/links/" + bill.accountId() + "/transactions", editor, null, 400);

    call("POST", path + "/sharing", owner, new ContractsService.Sharing(1L, true), 200);
    assertEquals(3, countAlerts());
    assertTrue(call("GET", path, reader, null, 200).at("/terms/0/term/terms/references").isNull());
    var exported = call("GET", API + "/export", reader, null, 200);
    assertEquals(1, exported.size());
    assertFalse(exported.toString().contains(bill.transactionId()));
    assertFalse(exported.toString().contains(bill.billId()));
    assertEquals(bill.billId(), call("GET", path, owner, null, 200).at("/terms/0/term/terms/references/billId").asText());
    call("PUT", path + "/terms/" + term(created), editor, new ContractsService.Edit(2L, "Synthetic takeover", null, null), 403);
    String timing = notification(reader).path("timing").asText();
    call("POST", alertPath, reader, new ContractAlerts.Change(ContractAlerts.Action.DISMISS, null, timing), 204);
    assertTrue(notification(reader).path("dismissed").asBoolean());
    assertTrue(notification(owner).path("unread").asBoolean());

    call("POST", path + "/sharing", owner, new ContractsService.Sharing(2L, false), 200);
    assertEquals(1, countAlerts());
    call("GET", path, reader, null, 401);
    var signedInAgain = login("syntheticreader", MEMBER);
    call("GET", path, signedInAgain, null, 404);
    assertTrue(call("GET", API + "/export", signedInAgain, null, 200).isEmpty());
    assertTrue(call("GET", API + "/alerts", signedInAgain, null, 200).path("notifications").isEmpty());
  }

  @Test
  void providerHandoffRequiresApprovalAndCurrentDecisionWithoutChangingAnyRecords() throws Exception {
    var bill = seedBill();
    var created = call("POST", API, owner, createInput("Synthetic guide", terms("Synthetic Video",
        JULY.minusMonths(1), UNKNOWN, UNKNOWN, JULY, true, bill)), 201);
    String root = API + "/" + id(created);
    String path = root + "/terms/" + term(created);
    var input = new ProviderGuide.Input(1L, ProviderGuide.Channel.NETFLIX, true);
    call("POST", path + "/provider-guide", owner, input, 400);
    call("POST", path + "/decision", owner,
        new ContractsService.DecisionInput(1L, Decision.CANCEL, JULY, "Synthetic decision"), 200);
    var before = call("GET", root, owner, null, 200);
    var forecast = call("GET", "/api/forecast/commitments", owner, null, 200);
    var ledgerBefore = jdbc.queryForList("SELECT * FROM LEDGER_ENTRIES");
    var auditBefore = jdbc.queryForList("SELECT * FROM LEDGER_AUDIT");
    var alertsBefore = jdbc.queryForList("SELECT * FROM CONTRACT_REVIEW_ALERTS");
    call("POST", path + "/provider-guide", owner, input, 409);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(2L, ProviderGuide.Channel.NETFLIX, false), 400);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(2L, ProviderGuide.Channel.NETFLIX, null), 400);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(2L, null, true), 400);
    call("POST", path + "/provider-guide", owner, Map.of("revision", 2, "channel", "https://untrusted.invalid", "acknowledged", true), 400);
    call("POST", path + "/provider-guide", owner, Map.of("revision", 2, "channel", "NETFLIX", "acknowledged", true, "url", "https://untrusted.invalid"), 400);
    call("GET", path + "/provider-routes", owner, null, 200);
    for (var channel : ProviderGuide.Channel.values()) {
      var approved = new ProviderGuide.Input(2L, channel, true);
      var guide = call("POST", path + "/provider-guide", owner, approved, 200);
      assertEquals(guide, call("POST", path + "/provider-guide", owner, approved, 200));
      assertEquals("CANCEL", guide.path("action").asText());
      assertTrue(guide.toString().contains("does not send a request"));
      if (channel == ProviderGuide.Channel.OTHER) assertTrue(guide.path("url").isNull());
      else {
        var uri = java.net.URI.create(guide.path("url").asText());
        assertEquals("https", uri.getScheme());
        assertNull(uri.getQuery());
        assertTrue(Set.of("help.netflix.com", "support.spotify.com", "support.google.com", "support.apple.com", "www.paypal.com").contains(uri.getHost()));
      }
      assertFalse(guide.toString().contains(bill.accountId()));
      assertFalse(guide.toString().contains(id(created)));
    }
    assertEquals(before, call("GET", root, owner, null, 200));
    assertEquals(forecast, call("GET", "/api/forecast/commitments", owner, null, 200));
    assertEquals(ledgerBefore, jdbc.queryForList("SELECT * FROM LEDGER_ENTRIES"));
    assertEquals(auditBefore, jdbc.queryForList("SELECT * FROM LEDGER_AUDIT"));
    assertEquals(alertsBefore, jdbc.queryForList("SELECT * FROM CONTRACT_REVIEW_ALERTS"));
    // A prepared guide cannot keep authorizing an old decision after an edit.
    call("POST", path + "/decision", owner, new ContractsService.DecisionInput(2L, Decision.KEEP, JULY, null), 200);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(2L, ProviderGuide.Channel.NETFLIX, true), 409);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(3L, ProviderGuide.Channel.NETFLIX, true), 400);
    assertEquals(0, call("GET", root, owner, null, 200).at("/terms/0/term/attempts").size());
  }

  @Test
  void providerGuideDeniesOtherUsersAndConfirmedOrUnreviewableTerms() throws Exception {
    var editor = enrol("guideeditor", "EDITOR");
    var reader = enrol("guidereader", "READER");
    var created = call("POST", API, owner, createInput("Synthetic owner only guide",
        terms("Synthetic service", JULY, UNKNOWN, UNKNOWN, JULY, true, null)), 201);
    String root = API + "/" + id(created);
    String path = root + "/terms/" + term(created);
    call("POST", path + "/decision", owner, new ContractsService.DecisionInput(1L, Decision.RENEW, JULY, null), 200);
    call("POST", root + "/sharing", owner, new ContractsService.Sharing(2L, true), 200);
    var approved = new ProviderGuide.Input(3L, ProviderGuide.Channel.APPLE, true);
    var before = call("GET", root, owner, null, 200);
    for (Cookie other : List.of(reader, editor)) {
      call("GET", path + "/provider-routes", other, null, 403);
      call("POST", path + "/provider-guide", other, approved, 403);
    }
    call("POST", path + "/provider-guide", null, approved, 401);
    assertEquals(before, call("GET", root, owner, null, 200));
    assertEquals("RENEW", call("POST", path + "/provider-guide", owner, approved, 200).path("action").asText());
    var next = terms("Synthetic service", JULY.plusDays(1), UNKNOWN, UNKNOWN, JULY, true, null);
    call("POST", path + "/confirmation", owner, new ContractsService.ConfirmInput(3L, Outcome.RENEWED,
        JULY, JULY.plusDays(1), "Synthetic provider reference", next), 200);
    call("POST", path + "/provider-guide", owner, new ProviderGuide.Input(4L, ProviderGuide.Channel.APPLE, true), 400);
    call("GET", path + "/provider-routes", owner, null, 400);
    var current = call("GET", root, owner, null, 200);
    assertEquals(2, current.path("terms").size());
    assertEquals(0, current.at("/terms/0/term/attempts").size());
    String latest = root + "/terms/" + term(current);
    call("PUT", latest, owner, new ContractsService.Edit(4L, "Synthetic owner only guide", null,
        terms("Synthetic service", JULY.plusDays(1), UNKNOWN, UNKNOWN, null, false, null)), 200);
    call("POST", latest + "/provider-guide", owner, new ProviderGuide.Input(5L, ProviderGuide.Channel.APPLE, true), 400);
    assertEquals(5, call("GET", root, owner, null, 200).path("revision").asLong());
  }

  @Test
  void subscriptionAnalysisTracksRefundsRejectsStaleSourcesAndKeepsPrivateEvidenceOutOfSharedExports() throws Exception {
    var reader=enrol("costreader","READER");
    var created=call("POST",API,owner,createInput("Synthetic cost review",terms("Synthetic service",JULY.minusMonths(1),UNKNOWN,UNKNOWN,JULY,true,null)),201);
    String root=API+"/"+id(created), path=root+"/analysis";
    var account=UUID.randomUUID().toString(); var debit=UUID.randomUUID().toString(); var refund=UUID.randomUUID().toString();
    jdbc.update("INSERT INTO LEDGER_ACCOUNTS(ID,OWNER_ID,SHARED,NAME,KIND,OPENING_DATE,OPENING_MINOR,SOURCE,REVISION) VALUES(?,'owner',FALSE,'Synthetic cash','CASH',?,0,'Synthetic',0)",account,JULY.minusMonths(1));
    for(var row:List.of(new Object[]{debit,-1200L},new Object[]{refund,200L})) jdbc.update("INSERT INTO LEDGER_ENTRIES(ID,ACCOUNT_ID,REFERENCE,ACTIVITY_DATE,DESCRIPTION,AMOUNT_MINOR,STATUS,KIND,SOURCE,REVIEW_STATE) VALUES(?,?,?,?,?,?,'BOOKED','ACTIVITY','Synthetic','CONFIRMED')",row[0],account,row[0],JULY.minusDays(1),"Synthetic selected source",row[1]);
    var unrelated=UUID.randomUUID().toString();
    jdbc.update("INSERT INTO LEDGER_ENTRIES(ID,ACCOUNT_ID,REFERENCE,ACTIVITY_DATE,DESCRIPTION,AMOUNT_MINOR,STATUS,KIND,SOURCE,REVIEW_STATE) VALUES(?,?,?,?,'Synthetic unrelated source',-9900,'BOOKED','ACTIVITY','Synthetic','CONFIRMED')",unrelated,account,unrelated,JULY.minusDays(1));
    var input=new SubscriptionAnalysis.Input(JULY.minusDays(30),JULY,List.of(debit,refund),4,"Synthetic dated diary",JULY,JULY.plusDays(60),JULY.plusDays(30),new Price("5.00","EUR",JULY.plusDays(30)),Frequency.MONTHLY,new Price("0.00","EUR",null),"Synthetic owner assumption");
    var before=call("GET",root,owner,null,200);
    var ledgerBefore=jdbc.queryForList("SELECT * FROM LEDGER_ENTRIES");
    var fractional=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(new SubscriptionAnalysis.Request(1L,input));
    ((com.fasterxml.jackson.databind.node.ObjectNode)fractional.path("input")).put("uses",1.5);
    call("POST",path+"/preview",owner,fractional,400);
    call("POST",path+"/preview",null,new SubscriptionAnalysis.Request(1L,input),401);
    call("POST",path+"/preview",reader,new SubscriptionAnalysis.Request(1L,input),403);
    var preview=call("POST",path+"/preview",owner,new SubscriptionAnalysis.Request(1L,input),200);
    assertEquals("10.00",preview.at("/actual/amount").asText());
    assertEquals("2.50",preview.at("/perUse/amount").asText());
    assertEquals(1,preview.path("charges").asInt()); assertEquals(1,preview.path("refunds").asInt());
    assertEquals(before,call("GET",root,owner,null,200));
    jdbc.update("UPDATE LEDGER_ENTRIES SET AMOUNT_MINOR=-1300 WHERE ID=?",debit);
    call("POST",path+"/decision",owner,new SubscriptionAnalysis.Reviewed(1L,input,preview.path("fingerprint").asText(),Decision.CANCEL,"CANCEL",null),409);
    assertEquals(before,call("GET",root,owner,null,200));
    jdbc.update("UPDATE LEDGER_ENTRIES SET AMOUNT_MINOR=-1200 WHERE ID=?",debit);
    var saved=call("PUT",path,owner,new SubscriptionAnalysis.Request(1L,input),200);
    assertEquals(2,saved.path("revision").asInt());
    var exported=call("GET",path+"/export",owner,null,200);
    assertEquals(2,exported.path("eligible").size());
    assertFalse(exported.toString().contains("Synthetic unrelated source"));
    call("PUT",path,owner,new SubscriptionAnalysis.Request(1L,input),409);
    call("POST",root+"/sharing",owner,new ContractsService.Sharing(2L,true),200);
    var shared=call("GET",path+"/export",reader,null,200);
    assertTrue(shared.path("input").isNull()); assertTrue(shared.path("actual").isNull()); assertEquals(0,shared.path("eligible").size());
    assertFalse(shared.toString().contains("Synthetic selected source"));
    call("POST",path+"/preview",reader,new SubscriptionAnalysis.Request(3L,input),403);
    call("PUT",root+"/terms/"+term(created),owner,new ContractsService.Edit(3L,"Synthetic renamed",null,null),200);
    assertEquals("Synthetic dated diary",call("GET",path,owner,null,200).at("/input/usageNote").asText());
    preview=call("POST",path+"/preview",owner,new SubscriptionAnalysis.Request(4L,input),200);
    call("POST",path+"/decision",owner,new SubscriptionAnalysis.Reviewed(4L,input,preview.path("fingerprint").asText(),Decision.CANCEL,"CANCEL","Synthetic review"),200);
    assertEquals("ACTIVE",call("GET",root,owner,null,200).at("/summary/status").asText());
    assertEquals("Synthetic dated diary",call("GET",path,owner,null,200).at("/input/usageNote").asText());
    assertEquals(ledgerBefore,jdbc.queryForList("SELECT * FROM LEDGER_ENTRIES"));
    jdbc.update("UPDATE LEDGER_ENTRIES SET REVIEW_STATE='PROVISIONAL' WHERE ID=?",debit);
    var stale=call("GET",path,owner,null,200);
    assertTrue(stale.path("actual").isNull());assertTrue(stale.path("perUse").isNull());
    call("PUT",path,owner,new SubscriptionAnalysis.Request(5L,input),400);
    assertEquals(5,call("GET",root,owner,null,200).path("revision").asInt());
    call("POST",root+"/sharing",owner,new ContractsService.Sharing(5L,false),200);
    call("GET",path+"/export",reader,null,401);
    call("GET",path+"/export",login("costreader",MEMBER),null,404);
  }

  @Test
  void directComparedDecisionKeepsImmutablePublicAssumptionsAfterAnalysisAndPriceEdits() throws Exception {
    var reader=enrol("snapshotreader","READER");
    var terms=new Terms("Synthetic snapshot service","Plan",TermType.ROLLING,JULY.minusMonths(1),true,
        UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN,verified(JULY),JULY,null,null,Frequency.MONTHLY,
        null,new Price("12.00","EUR",JULY.minusMonths(1)),null,null,null);
    var created=call("POST",API,owner,createInput("Synthetic decision snapshot",terms),201);
    String root=API+"/"+id(created), path=root+"/analysis";
    var input=new SubscriptionAnalysis.Input(JULY.minusDays(30),JULY,List.of(),7,"PRIVATE usage diary",
        JULY,JULY.plusMonths(2).minusDays(1),JULY.plusDays(15),new Price("6.00","EUR",JULY.plusDays(15)),
        Frequency.MONTHLY,new Price("2.00","EUR",null),"Synthetic advertised offer");
    var preview=call("POST",path+"/preview",owner,new SubscriptionAnalysis.Request(1L,input),200);
    var decided=call("POST",path+"/decision",owner,new SubscriptionAnalysis.Reviewed(1L,input,
        preview.path("fingerprint").asText(),Decision.RENEW,"DOWNGRADE",null),200);
    var snapshot=decided.at("/terms/0/term/decisions/0/comparison");
    assertEquals(JULY.plusDays(15).toString(),snapshot.path("changeDate").asText());
    assertEquals("6.00",snapshot.at("/alternative/amount").asText());
    assertEquals("MONTHLY",snapshot.path("alternativeFrequency").asText());
    assertEquals("2.00",snapshot.at("/fee/amount").asText());
    assertEquals("12.00",snapshot.at("/basis/0/terms/standardPrice/amount").asText());
    assertTrue(decided.at("/terms/0/term/decisions/0/evidence").asText().contains("26.00 EUR"));
    assertTrue(call("GET",path,owner,null,200).path("input").isNull());
    var changed=new SubscriptionAnalysis.Input(input.from(),input.to(),List.of(),9,"PRIVATE changed diary",
        input.horizonStart(),input.horizonEnd(),JULY.plusDays(20),new Price("99.00","EUR",JULY.plusDays(20)),
        Frequency.YEARLY,new Price("5.00","EUR",null),"Changed assumptions");
    call("PUT",path,owner,new SubscriptionAnalysis.Request(2L,changed),200);
    var revised=new Terms(terms.provider(),terms.plan(),terms.type(),terms.start(),true,UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN,
        verified(JULY),JULY,null,null,Frequency.MONTHLY,null,new Price("30.00","EUR",terms.start()),null,null,null);
    call("PUT",root+"/terms/"+term(created),owner,new ContractsService.Edit(3L,"Synthetic decision snapshot",null,revised),200);
    assertEquals(snapshot,call("GET",root,owner,null,200).at("/terms/0/term/decisions/0/comparison"));
    call("POST",root+"/sharing",owner,new ContractsService.Sharing(4L,true),200);
    var exported=call("GET",API+"/export",reader,null,200).get(0);
    assertEquals(snapshot,exported.at("/terms/0/term/decisions/0/comparison"));
    assertFalse(exported.toString().contains("PRIVATE"));
    assertFalse(snapshot.has("transactionIds"));assertFalse(snapshot.has("uses"));
    assertTrue(snapshot.at("/basis/0/terms/references").isNull());
  }

  @Test
  void concurrentAnalysisSavesAllowOneWinnerAndNoLifecycleSideEffects() throws Exception {
    var created=call("POST",API,owner,createInput("Synthetic concurrent value",terms("Synthetic service",JULY,UNKNOWN,UNKNOWN,JULY,true,null)),201);
    String root=API+"/"+id(created);
    var input=new SubscriptionAnalysis.Input(JULY.minusDays(1),JULY,List.of(),0,"Synthetic",JULY,JULY.plusDays(10),null,null,null,null,null);
    var ready=new java.util.concurrent.CountDownLatch(2); var go=new java.util.concurrent.CountDownLatch(1);
    java.util.function.Supplier<Integer> write=()->{
      ready.countDown(); try {go.await();return mvc.perform(MockMvcRequestBuilders.put(root+"/analysis").cookie(owner)
          .header("X-Workspace-Request","1").contentType("application/json")
          .content(json.writeValueAsBytes(new SubscriptionAnalysis.Request(1L,input)))).andReturn().getResponse().getStatus();
      }catch(Exception e){throw new RuntimeException(e);}
    };
    var first=java.util.concurrent.CompletableFuture.supplyAsync(write);var second=java.util.concurrent.CompletableFuture.supplyAsync(write);
    assertTrue(ready.await(10,java.util.concurrent.TimeUnit.SECONDS));go.countDown();
    assertEquals(Set.of(200,409),Set.of(first.get(30,java.util.concurrent.TimeUnit.SECONDS),second.get(30,java.util.concurrent.TimeUnit.SECONDS)));
    var result=call("GET",root,owner,null,200);assertEquals(2,result.path("revision").asInt());
    assertEquals(0,result.at("/terms/0/term/decisions").size());assertEquals(0,result.at("/terms/0/term/attempts").size());
    assertTrue(result.at("/terms/0/term/confirmation").isNull());
  }

  private JsonNode notification(Cookie cookie) throws Exception {
    return call("GET", API + "/alerts", cookie, null, 200).at("/notifications/0");
  }

  private int countAlerts() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM CONTRACT_REVIEW_ALERTS", Integer.class);
  }

  private References seedBill() {
    AccessContext.enter(new AccessContext.Actor("owner", "owner", Set.of("EDITOR", "READER", "ADMIN"), 0, true));
    try {
      var date = LocalDate.now(ZoneId.of("Europe/Dublin"));
      var account = ledger.create(new LedgerService.AccountInput("Synthetic bill cash", "CASH", date, "100.00", "Synthetic statement"));
      var category = review.category(null, new ActivityReviewService.CategoryInput(null, "Synthetic home",
          null, false, "0.00", null, "Synthetic category"));
      var bill = UUID.randomUUID().toString();
      var rule = new CommitmentService.Rule("Synthetic recurring plan", account.id(), category.id(), "EXPENSE", "EXPECTED",
          "FIXED", "10.00", "MONTHLY", date, null, null, 0, null);
      commitments.batch(new CommitmentService.Batch(0L, UUID.randomUUID().toString(), "Synthetic bills",
          List.of(new CommitmentService.Edit(bill, 0L, date, false, rule))));
      ledger.manual(account.id(), new LedgerService.Manual(0L,
          new LedgerService.Row("synthetic-contract-paid", date, "Synthetic payment", "-10.00", "BOOKED", "ACTIVITY"),
          "Synthetic statement", true));
      return new References(bill, account.id(), ledger.activity(account.id()).getFirst().id);
    } finally {
      AccessContext.clear();
    }
  }

  private static DatedEvidence verified(LocalDate date) {
    return new DatedEvidence(Certainty.VERIFIED, date, "Synthetic signed agreement", null);
  }

  private static Terms terms(String provider, LocalDate start, DatedEvidence end, DatedEvidence notice,
      LocalDate review, boolean enabled, References references) {
    return new Terms(provider, "Synthetic plan", TermType.ROLLING, start, enabled, end, notice, UNKNOWN,
        UNKNOWN, UNKNOWN, review, null, null, Frequency.MONTHLY, null, new Price("10.00", "EUR", start),
        null, "Synthetic notice rules", references);
  }

  private static ContractsService.Create createInput(String name, Terms terms) {
    return new ContractsService.Create(UUID.randomUUID().toString().replace("-", ""), name, Kind.SUBSCRIPTION,
        new Assessment(Usage.LOW, Closing.CONSIDER_CANCELLING, "Synthetic review"), terms);
  }

  private static String id(JsonNode detail) { return detail.at("/summary/id").asText(); }
  private static String term(JsonNode detail) { return detail.path("latestTermId").asText(); }

  private Cookie enrol(String username, String... roles) throws Exception {
    var invite = call("POST", "/api/access/invitations", owner, Map.of("username", username), 200);
    call("POST", "/api/access/accept", null, Map.of("code", invite.path("code").asText(), "password", MEMBER, "accepted", true), 200);
    var user = java.util.stream.StreamSupport.stream(call("GET", "/api/access/users", owner, null, 200).spliterator(), false)
        .filter(value -> username.equals(value.path("username").asText())).findFirst().orElseThrow();
    call("PUT", "/api/access/users/" + user.path("id").asText(), owner,
        Map.of("revision", user.path("revision").asLong(), "roles", roles, "state", "ACTIVE"), 200);
    return login(username, MEMBER);
  }

  private Cookie login(String username, String password) throws Exception {
    var result = mvc.perform(MockMvcRequestBuilders.post("/api/workspace/unlock").header("X-Workspace-Request", "1")
        .contentType("application/json").content(json.writeValueAsBytes(Map.of("username", username, "password", password))))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    return new Cookie("workspace_session", result.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1]);
  }

  private JsonNode call(String method, String path, Cookie cookie, Object body, int expected) throws Exception {
    var request = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), path)
        .header("X-Workspace-Request", "1");
    if (cookie != null) request.cookie(cookie);
    if (body != null) request.contentType("application/json").content(json.writeValueAsBytes(body));
    var response = mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse();
    if (response.getContentAsByteArray().length == 0) return json.nullNode();
    if (response.getContentType() != null && response.getContentType().startsWith("text/plain")) {
      return json.getNodeFactory().textNode(response.getContentAsString());
    }
    return json.readTree(response.getContentAsByteArray());
  }
}
