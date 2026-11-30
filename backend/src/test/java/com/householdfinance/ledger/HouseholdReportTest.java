package com.householdfinance.ledger;

import static com.householdfinance.ledger.HouseholdReportService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.workspace.WorkspaceBackupService;
import com.householdfinance.workspace.WorkspaceFilter;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {"workspace.password=synthetic-report-owner-password",
    "spring.datasource.url=jdbc:h2:mem:household-report;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ExtendWith(OwnerFixture.class)
class HouseholdReportTest {
  private static final String PASSWORD = "synthetic-report-owner-password";
  private static final String MEMBER_PASSWORD = "synthetic-report-member-password";
  private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));

  @Autowired HouseholdReportService reports;
  @Autowired LedgerService ledger;
  @Autowired LedgerEntryRepository entries;
  @Autowired ActivityReviewService review;
  @Autowired BudgetService budgets;
  @Autowired CommitmentService commitments;
  @Autowired WorkspaceBackupService backup;
  @Autowired WorkspaceFilter sessions;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;

  @BeforeEach
  void reset() {
    sessions.revokeAll();
    var tables = new ArrayList<>(backup.counts().keySet());
    Collections.reverse(tables);
    tables.forEach(table -> jdbc.update("DELETE FROM " + table));
  }

  @Test
  void partialPayPeriodUsesCanonicalRefundsVarianceAndBookedBalanceWithoutFutureRows() {
    var p = today.minusDays(2);
    var root = category("Housekeeping", null);
    var child = category("Groceries", root);
    var account = account("Synthetic current", "CASH", today.minusMonths(4));
    var card = account("Synthetic card", "DEBT", today.minusMonths(4));
    var transfer = account("Synthetic savings", "CASH", today.minusMonths(4));
    var original = entry(account, "Earlier purchase", today.minusMonths(2), "-11.11", "BOOKED", child);
    var refund = entry(account, "Current refund", today, "2.34", "BOOKED", null);
    link(account, refund, account, original, "REFUND");
    entry(card, "Groceries on card", p, "-9.45", "BOOKED", child);
    entry(account, "Salary", p, "301.21", "BOOKED", child);
    var cashSettlement = entry(account, "Card payment", today, "-9.45", "BOOKED", null);
    var cardSettlement = entry(card, "Card payment", today, "9.45", "BOOKED", null);
    link(account, cashSettlement, card, cardSettlement, "CARD_SETTLEMENT");
    var debit = entry(account, "Cash savings transfer", today, "-6.00", "BOOKED", null);
    var credit = entry(transfer, "Cash savings transfer", today, "6.00", "BOOKED", null);
    link(account, debit, transfer, credit, "TRANSFER");
    entry(account, "Pending", today, "-7.25", "PENDING", child);
    entry(account, "Provisional", today, "-12.00", "BOOKED", null);

    var template = budgets.template(null, new BudgetService.TemplateInput(null, "Synthetic pay period",
        "500.00", "PAY_DAY", today.getDayOfMonth(), List.of(line(child, "100.00")), "Synthetic plan"));
    var period = budgets.instantiate(template.id(), new BudgetService.Instantiate(template.revision(), today, "Synthetic period"));
    // The selected saved window starts today. Move the booked example into it, while retaining a historical actual above.
    entry(account, "Current groceries", today, "-15.46", "BOOKED", child);
    budgets.change(period.id(), new BudgetService.Change(period.revision(), "500.00",
        List.of(line(child, "80.00")), "Synthetic revision"));
    // Normal capture rejects future booking. Seed an imported/recovered record to test the report's own cutoff.
    LedgerEntry future = new LedgerEntry();
    future.id = UUID.randomUUID().toString();
    future.accountId = account;
    future.reference = "fixture-future";
    future.date = today.plusDays(1);
    future.description = "Future booked fixture";
    future.amountMinor = -999;
    future.status = "BOOKED";
    future.kind = "ACTIVITY";
    future.reviewState = "CONFIRMED";
    future.categoryId = child;
    future.source = "Synthetic persisted fixture";
    entries.saveAndFlush(future);

    var report = reports.preview(new Filter(Scope.OWNED, PeriodKind.SAVED, null, null, null, period.id(), true)).report();
    assertEquals(today, report.actuals().range().to());
    assertEquals(1312L, report.actuals().spentMinor());
    assertEquals(0L, report.actuals().incomeMinor());
    assertEquals(2, report.actuals().unresolved());
    assertFalse(report.activity().stream().anyMatch(a -> a.description().equals(future.description)));
    assertEquals("Groceries", report.categories().getFirst().subcategory());
    assertEquals(1312, report.groups().getFirst().spendMinor());
    assertEquals(1312L, report.budget().data().actualMinor());
    var row = report.budget().data().rows().getFirst();
    assertEquals(8688L, row.varianceMinor());
    assertEquals(6688L, row.remainingMinor());
    assertEquals(2311, budgets.report(period.id()).actualMinor());
    assertNull(report.comparison().spendingChangeMinor());
    assertEquals(0L, report.accounts().stream().filter(a -> a.id().equals(card)).findFirst().orElseThrow().balanceMinor());
  }

  @Test
  void currentReconciliationSupportsEarlierComparableWindowsAndDistinguishesUnknownFromZero() {
    var food = category("Food", null);
    var account = account("Synthetic cash", "CASH", today.minusDays(20));
    assertNull(preview(today.minusDays(2), today, false).actuals().spentMinor());
    entry(account, "Prior eligible spending", today.minusDays(4), "-10.02", "BOOKED", food);
    entry(account, "Current eligible spending", today.minusDays(1), "-11.04", "BOOKED", food);
    reconcile(account, "78.94");
    var comparison = preview(today.minusDays(2), today, true).comparison();
    assertEquals(today.minusDays(5), comparison.previous().range().from());
    assertEquals(102L, comparison.spendingChangeMinor());
    assertEquals(0L, comparison.incomeChangeMinor());
    assertEquals(0L, preview(today.minusDays(12), today.minusDays(10), false).actuals().spentMinor());
    var newer = account("Account opened between windows", "CASH", today.minusDays(2));
    reconcile(newer, "100.00");
    assertNull(preview(today.minusDays(2), today, true).comparison().spendingChangeMinor());
  }

  @Test
  void confirmedTransferWithMissingCounterpartSuppressesPeriodChange() {
    var category = category("Transfers", null);
    var account = account("Synthetic current", "CASH", today.minusDays(10));
    ledger.manual(account, new LedgerService.Manual(revision(account), new LedgerService.Row(id(),
        today.minusDays(3), "Unlinked transfer", "-4.50", "BOOKED", "TRANSFER"), "Synthetic source", true));
    var transfer = ledger.activity(account).getFirst();
    review.classify(transfer.id, new ActivityReviewService.Classification(revision(account), category,
        "CONFIRMED", "Synthetic reviewed movement", false));
    reconcile(account, "95.50");
    var report = preview(today.minusDays(2), today, true);
    assertEquals(1, report.comparison().previous().unresolved());
    assertNull(report.comparison().spendingChangeMinor());
    var source = preview(today.minusDays(3), today, false).activity().getFirst();
    assertEquals("Missing transfer counterpart", source.issue());
    assertEquals(0L, source.spendMinor());
  }

  @Test
  void narrowExportWorksDespiteLargeHistoryAndWideEarlierRangeIsExplicit() throws Exception {
    var generated = account("Synthetic long history", "CASH", today.minusMonths(12));
    // Short opaque legacy IDs keep this history inside the supported encrypted backup bound.
    var account = "history";
    jdbc.update("UPDATE LEDGER_ACCOUNTS SET ID=? WHERE ID=?", account, generated);
    var old = today.minusMonths(2);
    var category = category("Groceries", null);
    entry(account, "Recent groceries", today, "-1.23", "BOOKED", category);
    jdbc.update("""
        INSERT INTO LEDGER_ENTRIES (ID, ACCOUNT_ID, REFERENCE, ACTIVITY_DATE, DESCRIPTION, AMOUNT_MINOR,
            STATUS, KIND, SOURCE, REVIEW_STATE)
        SELECT CONCAT('o', X), ?, CONCAT('r', X), ?, 'Old', 1,
            'BOOKED', 'ACTIVITY', 'S', 'CONFIRMED' FROM SYSTEM_RANGE(1, 20001)
        """, account, old);
    var owner = login("owner", PASSWORD);
    var report = body(reportRequest(get("/api/reports"), owner, "OWNED"), 200);
    assertEquals(1, report.at("/report/activity").size());
    assertTrue(export(owner, "OWNED", "ACTIVITY", report.path("fingerprint").asText(), 200)
        .contains("Recent groceries"));
    var oldRequest = get("/api/reports").cookie(owner).param("kind", "CUSTOM").param("compare", "true")
        .param("from", old.plusDays(1).toString()).param("to", old.plusDays(1).toString());
    assertTrue(body(oldRequest, 200).at("/report/comparison/note").asText().contains("exceeds the activity limit"));
    body(get("/api/reports").cookie(owner).param("kind", "CUSTOM").param("from", old.toString()).param("to", old.toString()), 400);
  }

  @Test
  void matchedCommitmentUsesDueAndPaidDatesWithoutAddingAnExpense() {
    var account = account("Synthetic cash", "CASH", today.minusDays(7));
    var category = category("Bills", null);
    var due = today.minusDays(1);
    var rule = new CommitmentService.Rule("Scheduled bill", account, category, "EXPENSE", "EXPECTED",
        "FIXED", "4.00", "ONCE", due, null, null, 0, null);
    var state = commitments.batch(new CommitmentService.Batch(0L, id(), "Synthetic schedule",
        List.of(new CommitmentService.Edit(id(), 0L, due, false, rule))));
    var occurrence = commitments.upcoming(due, today).getFirst();
    var activity = entry(account, "Paid bill", today, "-3.96", "BOOKED", category);
    commitments.exception(new CommitmentService.ExceptionInput(state.revision(), id(), "Synthetic approved match",
        occurrence.id(), null, null, false, activity.id, "MATCH", revision(account)));
    var report = preview(due, today.plusDays(4), false);
    assertEquals(396L, report.actuals().spentMinor());
    var paid = report.commitments().data().getFirst();
    assertEquals("MATCHED", paid.state());
    assertEquals(due, paid.dueDate());
    assertEquals(today, paid.paymentDate());
    assertEquals(396L, paid.matchedMinor());
  }

  @Test
  void unavailableOptionalSourceDoesNotInvalidateCoreReport() throws Exception {
    var account = account("Synthetic current", "CASH", today.minusDays(7));
    var stale = account("Former commitment source", "CASH", today.minusDays(7));
    var category = category("Bills", null);
    var rule = new CommitmentService.Rule("Private unavailable bill", stale, category, "EXPENSE", "EXPECTED",
        "FIXED", "4.00", "ONCE", today, null, null, 0, null);
    commitments.batch(new CommitmentService.Batch(0L, id(), "Synthetic schedule",
        List.of(new CommitmentService.Edit(id(), 0L, today, false, rule))));
    entry(account, "Available purchase", today, "-2.50", "BOOKED", category);
    // Simulate older recovered evidence whose source is no longer visible.
    jdbc.update("UPDATE LEDGER_ACCOUNTS SET OWNER_ID = ? WHERE ID = ?", "former-owner", stale);
    var owner = login("owner", PASSWORD);
    var report = body(reportRequest(get("/api/reports"), owner, "OWNED"), 200).path("report");
    assertEquals(250, report.at("/actuals/spentMinor").asInt());
    assertEquals(1, report.path("accounts").size());
    assertTrue(report.at("/commitments/data").isNull());
    assertTrue(report.at("/savings/data").isNull());
    assertFalse(report.toString().contains("Private unavailable bill"));
  }

  @Test
  void authenticatedExportsMatchPreviewAndRejectStaleOrInvalidRequestsWithoutWrites() throws Exception {
    var account = account("Synthetic cash", "CASH", today.minusMonths(2));
    var food = category("Food", null);
    entry(account, "=1+2", today, "-1.23", "BOOKED", food);
    var owner = login("owner", PASSWORD);
    var before = backup.counts();
    var preview = body(reportRequest(get("/api/reports"), owner, "OWNED"), 200);
    var fingerprint = preview.path("fingerprint").asText();
    var csv = export(owner, "OWNED", "ACTIVITY", fingerprint, 200);
    assertTrue(csv.contains("\"'=1+2\""));
    assertTrue(csv.contains(",123,0,\"\"\r\n"));
    assertTrue(export(owner, "OWNED", "REPORT", fingerprint, 200).contains("Net spending EUR 1.23"));
    assertTrue(export(owner, "OWNED", "ACCOUNTS", fingerprint, 200).contains("9877"));
    assertTrue(export(owner, "OWNED", "RECURRING", fingerprint, 200).contains("due_date"));
    export(owner, "OWNED", "BUDGETS", fingerprint, 422);
    export(owner, "OWNED", "ACTIVITY", "missing", 400);
    export(null, "OWNED", "ACTIVITY", fingerprint, 401);
    body(get("/api/reports").cookie(owner).param("kind", "CUSTOM").param("from", "2020-01-01")
        .param("to", "2020-03-01"), 400);
    assertEquals(before, backup.counts());
    entry(account, "Changed evidence", today, "-2.00", "BOOKED", food);
    assertFalse(export(owner, "OWNED", "ACTIVITY", fingerprint, 409).contains("Changed evidence"));
  }

  @Test
  void sharedReportProjectsPrivateFieldsAndCannotExportAfterWithdrawal() throws Exception {
    var visible = account("Shared synthetic account", "CASH", today.minusMonths(2));
    var hidden = account("Hidden private account", "DEBT", today.minusMonths(2));
    String privateCategory = category("Private category label", null);
    var a = entry(visible, "Private description on shared row", today, "-25.01", "BOOKED", privateCategory);
    var b = entry(hidden, "Private counterparty description", today, "25.01", "BOOKED", null);
    link(visible, a, hidden, b, "CARD_SETTLEMENT");
    ledger.share(visible, new LedgerService.Sharing(revision(visible), true));
    var owner = login("owner", PASSWORD);
    var invitation = body(postJson("/api/access/invitations", owner, Map.of("username", "reportreader")), 200);
    body(postJson("/api/access/accept", null, Map.of("code", invitation.path("code").asText(),
        "password", MEMBER_PASSWORD, "accepted", true)), 200);
    var user = body(get("/api/access/users").cookie(owner), 200).valueStream()
        .filter(row -> row.path("username").asText().equals("reportreader")).findFirst().orElseThrow();
    mvc.perform(put("/api/access/users/" + user.path("id").asText()).cookie(owner)
        .header("X-Workspace-Request", "1").contentType("application/json")
        .content(json.writeValueAsBytes(Map.of("revision", user.path("revision").asLong(),
            "roles", List.of("READER"), "state", "ACTIVE")))).andExpect(status().isOk());
    var reader = login("reportreader", MEMBER_PASSWORD);
    assertEquals("SHARED", body(get("/api/reports/options").cookie(reader), 200).path("suggestedScope").asText());
    var preview = body(reportRequest(get("/api/reports"), reader, "SHARED"), 200);
    var fingerprint = preview.path("fingerprint").asText();
    assertEquals(0, preview.at("/report/actuals/spentMinor").asInt());
    assertEquals(1, preview.at("/report/activity").size());
    assertEquals(0, preview.at("/report/categories").size());
    for (String visibleText : List.of(preview.toString(), export(reader, "SHARED", "ACTIVITY", fingerprint, 200),
        export(reader, "SHARED", "ACCOUNTS", fingerprint, 200), export(reader, "SHARED", "REPORT", fingerprint, 200))) {
      assertTrue(visibleText.contains("Shared synthetic account"));
      for (String secret : List.of("Hidden private account", "Private description", "Private counterparty",
          "Private category label", "Private statement source", a.id, b.id, hidden, privateCategory)) {
        assertFalse(visibleText.contains(secret));
      }
    }
    export(reader, "SHARED", "BUDGETS", fingerprint, 422);
    export(reader, "SHARED", "RECURRING", fingerprint, 422);
    mvc.perform(postJson("/api/reports", reader, Map.of())).andExpect(status().isForbidden());
    assertEquals(0, body(reportRequest(get("/api/reports"), reader, "OWNED"), 200).at("/report/accounts").size());
    ledger.share(visible, new LedgerService.Sharing(revision(visible), false));
    export(reader, "SHARED", "ACTIVITY", fingerprint, 401);
    var signedBackIn = login("reportreader", MEMBER_PASSWORD);
    export(signedBackIn, "SHARED", "ACTIVITY", fingerprint, 409);
  }

  private Report preview(LocalDate from, LocalDate to, boolean compare) {
    return reports.preview(new Filter(Scope.OWNED, PeriodKind.CUSTOM, null, from, to, null, compare)).report();
  }

  private BudgetService.LineInput line(String category, String amount) {
    return new BudgetService.LineInput(category, amount, false, null);
  }

  private String category(String name, String parent) {
    return review.category(null, new ActivityReviewService.CategoryInput(null, name, parent, false,
        "0.00", null, "Synthetic category")).id();
  }

  private String account(String name, String kind, LocalDate opened) {
    return ledger.create(new LedgerService.AccountInput(name, kind, opened,
        kind.equals("CASH") ? "100.00" : "0.00", "Private statement source")).id();
  }

  private long revision(String account) {
    return ledger.position(today).accounts().stream().filter(a -> a.id().equals(account))
        .findFirst().orElseThrow().revision();
  }

  private LedgerEntry entry(String account, String description, LocalDate date, String amount, String state, String category) {
    var reference = id();
    ledger.manual(account, new LedgerService.Manual(revision(account), new LedgerService.Row(reference, date,
        description, amount, state, "ACTIVITY"), "Private transaction source", true));
    var row = ledger.activity(account).stream().filter(e -> e.reference.equals(reference)).findFirst().orElseThrow();
    if (category != null) review.classify(row.id, new ActivityReviewService.Classification(
        revision(account), category, "CONFIRMED", "Synthetic review", false));
    return row;
  }

  private void link(String account, LedgerEntry entry, String counterpartAccount, LedgerEntry counterpart, String type) {
    review.link(entry.id, new ActivityReviewService.Link(revision(account), counterpart.id,
        revision(counterpartAccount), type, "Synthetic link"));
  }

  private void reconcile(String account, String balance) {
    ledger.reconcile(account, today, new LedgerService.Reconcile(revision(account), balance,
        "Synthetic reconciled statement", true, false));
  }

  private String id() { return UUID.randomUUID().toString(); }

  private MockHttpServletRequestBuilder reportRequest(MockHttpServletRequestBuilder request, Cookie cookie, String scope) {
    if (cookie != null) request.cookie(cookie);
    return request.param("scope", scope).param("kind", "CUSTOM")
        .param("from", today.toString()).param("to", today.toString());
  }

  private String export(Cookie actor, String scope, String dataset, String fingerprint, int expected) throws Exception {
    var response = mvc.perform(reportRequest(get("/api/reports/download"), actor, scope)
        .param("dataset", dataset).param("fingerprint", fingerprint))
        .andExpect(status().is(expected)).andReturn().getResponse();
    if (expected == 200) {
      assertEquals("no-store", response.getHeader("Cache-Control"));
      assertTrue(response.getHeader("Content-Disposition").startsWith("attachment"));
    }
    return response.getContentAsString();
  }

  private JsonNode body(MockHttpServletRequestBuilder request, int expected) throws Exception {
    return json.readTree(mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray());
  }

  private MockHttpServletRequestBuilder postJson(String path, Cookie cookie, Map<String, ?> body) throws Exception {
    var request = post(path).header("X-Workspace-Request", "1").contentType("application/json")
        .content(json.writeValueAsBytes(body));
    if (cookie != null) request.cookie(cookie);
    return request;
  }

  private Cookie login(String name, String password) throws Exception {
    var response = mvc.perform(postJson("/api/workspace/unlock", null, Map.of("username", name, "password", password)))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    return new Cookie("workspace_session", response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2)[1]);
  }
}
