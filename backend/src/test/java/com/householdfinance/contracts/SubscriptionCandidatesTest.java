package com.householdfinance.contracts;

import com.householdfinance.access.AccessContext;
import com.householdfinance.ledger.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionCandidatesTest {
  final LedgerAccountRepository accounts = mock(LedgerAccountRepository.class);
  final LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
  final ContractStore contracts = mock(ContractStore.class);
  final CommitmentService commitments = mock(CommitmentService.class);
  final SubscriptionDiscoveryService service = new SubscriptionDiscoveryService(accounts, entries, contracts, commitments);
  final LocalDate today = LocalDate.now(java.time.ZoneId.of("Europe/Dublin"));
  LedgerAccount account;
  List<LedgerEntry> rows;

  @BeforeEach void setup() {
    AccessContext.enter(new AccessContext.Actor("owner", "owner", Set.of("EDITOR"), 1, true));
    account = new LedgerAccount(); account.id="cash"; account.name="Synthetic cash"; account.kind="CASH";
    when(accounts.findAll()).thenReturn(List.of(account));
    when(accounts.findById("cash")).thenReturn(Optional.of(account));
    rows = new ArrayList<>();
    for (int i=3;i>0;i--) {
      var e = new LedgerEntry(); e.id="charge-"+i; e.date=today.minusMonths(i).withDayOfMonth(1);
      e.description="VISA NETFLIX.COM 1234567890"; e.status="BOOKED"; e.reviewState="CONFIRMED";
      e.kind="ACTIVITY"; e.amountMinor=-1299; rows.add(e);
    }
    when(entries.findByAccountIdOrderByDateAscReferenceAsc("cash")).thenReturn(rows);
    when(contracts.visible("owner")).thenReturn(List.of());
    schedules(List.of());
  }
  @AfterEach void clear() { AccessContext.clear(); }

  void schedules(List<CommitmentService.Schedule> schedules) {
    when(commitments.get()).thenReturn(new CommitmentService.Workspace(today,
        new CommitmentService.State(1, schedules, List.of(), List.of(), Map.of()), List.of(), List.of()));
  }
  CommitmentService.Schedule schedule(String frequency, LocalDate anchor, LocalDate end, boolean cancelled) {
    var rule = new CommitmentService.Rule("Netflix", "cash", null, "EXPENSE", "EXPECTED",
        "FIXED", "12.99", frequency, anchor, end, null, 0, null);
    return new CommitmentService.Schedule("bill", 1, List.of(new CommitmentService.Version(today.minusMonths(6), cancelled, rule)));
  }
  @Test void discoveryReadsOnlyAndReturnsStableEvidence() {
    var first=service.candidates();
    assertEquals(1, first.size()); assertEquals("MONTHLY", first.getFirst().frequency());
    assertEquals(3, first.getFirst().charges().size()); assertEquals(1299, first.getFirst().typicalAmountMinor());
    assertEquals(first, service.candidates());
    verify(accounts, never()).save(any()); verify(entries, never()).save(any());
  }
  @Test void matchesIndependentNameAndProviderAndKeepsAccountScope() {
    for (String name : List.of("Netflix", "Streaming")) {
      var terms = mock(ContractReview.Terms.class);
      when(terms.provider()).thenReturn("Netflix");
      var record = new ContractReview.Record(name, ContractReview.Kind.SUBSCRIPTION, null,
          List.of(ContractReview.Term.open(terms)));
      when(contracts.visible("owner")).thenReturn(List.of(new ContractStore.Saved("existing","owner",false,1,record)));
      assertTrue(service.candidates().isEmpty());
      when(terms.references()).thenReturn(new ContractReview.References(null,"other-account",null));
      assertEquals(1, service.candidates().size());
    }
    assertFalse(SubscriptionDiscoveryService.sameMerchant("Net", "Netflix.com"));
    assertFalse(SubscriptionDiscoveryService.sameMerchant("", "Netflix.com"));
  }
  @Test void onlyActiveRecurringSchedulesSuppressCandidates() {
    for (var schedule : List.of(
        schedule("ONCE", today.minusMonths(2), null, false),
        schedule("MONTHLY", today.minusMonths(6), today.minusDays(1), false),
        schedule("MONTHLY", today.plusDays(1), null, false),
        schedule("MONTHLY", today.minusMonths(6), null, true))) {
      schedules(List.of(schedule)); assertEquals(1, service.candidates().size());
    }
    schedules(List.of(schedule("MONTHLY", today.minusMonths(6), today, false)));
    assertTrue(service.candidates().isEmpty());
  }
  @Test void inaccessibleAccountsAndForbiddenActivityNeverBecomeCandidates() {
    account.ownerId="someone-else"; assertTrue(service.candidates().isEmpty()); account.ownerId="owner";
    for (String status : List.of("PENDING", "VOID")) {
      rows.getFirst().status=status; assertTrue(service.candidates().isEmpty());
    }
    rows.getFirst().status="BOOKED";
    rows.getFirst().reviewState="UNREVIEWED"; assertTrue(service.candidates().isEmpty());
    rows.getFirst().reviewState="CONFIRMED";
    rows.getFirst().linkType="TRANSFER"; assertTrue(service.candidates().isEmpty());
    rows.getFirst().linkType=null;
    rows.getFirst().kind="ADJUSTMENT"; assertTrue(service.candidates().isEmpty());
    rows.getFirst().kind="ACTIVITY";
    rows.getFirst().amountMinor=1299; assertTrue(service.candidates().isEmpty());
    rows.getFirst().amountMinor=-5000; assertTrue(service.candidates().isEmpty());
    AccessContext.clear(); assertThrows(org.springframework.web.server.ResponseStatusException.class, service::candidates);
  }
}
