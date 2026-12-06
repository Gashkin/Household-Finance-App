package com.householdfinance.splits;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.claims.ClaimService;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.LedgerService;
import com.householdfinance.workspace.WorkspaceBackupService;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static com.householdfinance.splits.SplitRules.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {"workspace.password=synthetic-shared-expense-password",
        "spring.datasource.url=jdbc:h2:mem:split-journey;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class SplitJourneyTest {
    private static final LocalDate DATE = LocalDate.of(2026, 1, 15);
    private static final String REASON = "Synthetic reviewed activity";
    private static final String BACKUP = "synthetic-shared-expense-backup";
    private static final String CONFIRM = "RESTORE INTO EMPTY WORKSPACE";
    @Autowired SplitService splits;
    @Autowired ClaimService claims;
    @Autowired LedgerService ledger;
    @Autowired ActivityReviewService reviews;
    @Autowired WorkspaceBackupService backup;
    @Autowired AccessService access;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private String account;
    private String category;
    private String member;
    private Pick me;
    private Pick other;
    private Pick external;

    @BeforeEach void setUp() {
        clearWorkspace();
        access.ensureOwner();
        account = account("Private source account");
        category = reviews.category(null, new ActivityReviewService.CategoryInput(null,"Synthetic spending",null,
                false,"0.00",null,REASON)).id();
        member = invite("synthetic-member");
        me = new Pick(uuid(),"owner",null,null);
        other = new Pick(uuid(),member,null,null);
        external = new Pick(uuid(),null,"Unshared external label",null);
    }

    private void clearWorkspace() {
        var tables = new ArrayList<>(backup.counts().keySet());
        Collections.reverse(tables);
        tables.forEach(table -> db.update("delete from " + table));
        db.update("delete from access_audit");
        db.update("delete from household_users where id<>'owner'");
    }

    private String invite(String name) {
        var invitation = access.invite(name);
        assertTrue(access.accept(invitation.code(),"synthetic-participant-password",true).accepted());
        var user = access.users().stream().filter(u -> u.username().equals(name)).findFirst().orElseThrow();
        assertTrue(access.change(user.id(),new AccessService.Change(user.revision(),Set.of("READER"),"ACTIVE")).accepted());
        return user.id();
    }

    private String account(String name) {
        return ledger.create(new LedgerService.AccountInput(name,"CASH",DATE,"500.00",REASON)).id();
    }

    private long revision(String accountId) {
        return db.queryForObject("select revision from ledger_accounts where id=?",Long.class,accountId);
    }

    private String entry(String accountId, String label, String amount) {
        var saved = ledger.manual(accountId,new LedgerService.Manual(revision(accountId),
                new LedgerService.Row(label,DATE,label,amount,"BOOKED","ACTIVITY"),REASON,true));
        String id = db.queryForObject("select id from ledger_entries where account_id=? and reference=?",
                String.class,accountId,label);
        reviews.classify(id,new ActivityReviewService.Classification(saved.revision(),category,"CONFIRMED",REASON,false));
        return id;
    }

    private static String uuid() { return UUID.randomUUID().toString(); }

    private Ref purchase(String id) {
        return splits.workspace().purchases().stream().map(SplitEvidence.Source::ref)
                .filter(p -> p.id().equals(id)).findFirst().orElseThrow();
    }
    private Ref receipt(String id) {
        return new SplitEvidence(db).forOwner("owner").get(id).ref();
    }
    private SplitService.View expense(String id) {
        return splits.workspace().expenses().stream().filter(view -> view.id().equals(id)).findFirst().orElseThrow();
    }
    private Command propose(String id, Ref source, Pick... picks) {
        return new Command(id,0L,uuid(),Action.PROPOSE,"Shared group dinner",source,Division.EQUAL,List.of(picks),
                null,null,null,null,null,null);
    }
    private Command change(String id, long revision, Action action, String key) {
        return new Command(id,revision,uuid(),action,null,null,null,null,key,null,null,
                action==Action.CANCEL ? "Corrected purchase" : null,null,null);
    }
    private Command revise(String id, long version, List<Pick> picks) {
        return new Command(id,version,uuid(),Action.REVISE,"Shared group dinner",null,Division.CUSTOM,picks,
                null,null,null,"Private revision explanation",null,null);
    }
    private Command settle(String id, long version, Ref evidence, long amount) {
        return new Command(id,version,uuid(),Action.SETTLE,null,null,null,null,other.key(),amount,DATE,
                "Private proof note",evidence,null);
    }
    private Command reverse(String id, long version, String operation) {
        return new Command(id,version,uuid(),Action.REVERSE,null,null,null,null,null,null,null,"Correct payment",null,operation);
    }
    private Pick amount(Pick pick, long value) { return new Pick(pick.key(),pick.memberId(),pick.label(),value); }

    private void as(String id, Runnable action) {
        var previous = AccessContext.actor();
        AccessContext.enter(new AccessContext.Actor(id,"participant",Set.of("READER"),0,false));
        try { action.run(); } finally { AccessContext.enter(previous); }
    }

    private void conflict(Runnable action) {
        assertEquals(409,assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }

    @Test void exactCentDisputeRevisionAndInternalSettlementPreserveLedgerAndPrivacy() throws Exception {
        String purchaseId = entry(account,"Private bank merchant","-100.01");
        String secondAccount = account("Private counterpart");
        String out = entry(secondAccount,"Private transfer debit","-10.00");
        String in = entry(account,"Private transfer credit","10.00");
        reviews.link(in,new ActivityReviewService.Link(revision(account),out,revision(secondAccount),"TRANSFER",REASON));
        var before = ledger.position(DATE);
        assertEquals(10_001, before.spendingMinor());
        String id = uuid();
        var proposal = propose(id,purchase(purchaseId),me,other,external);
        splits.save(proposal);
        splits.save(proposal);
        assertEquals(List.of(3334L,3334L,3333L),expense(id).shares().stream().map(SplitService.ShareView::amountMinor).toList());
        as(member,() -> splits.save(change(id,1,Action.DISPUTE,other.key())));
        assertEquals(Response.DISPUTED,expense(id).shares().get(1).response());
        var wrong = revise(id,2,List.of(amount(me,3001),amount(other,4000),amount(external,3001)));
        assertThrows(IllegalArgumentException.class, () -> splits.save(wrong));
        assertEquals(2,expense(id).revision());
        splits.save(revise(id,2,List.of(amount(me,3001),amount(other,4000),amount(external,3000))));
        assertEquals(Response.PENDING,expense(id).shares().get(1).response());
        assertEquals("Private revision explanation",expense(id).history().getLast().reason());
        var matched = settle(id,3,receipt(in),1000);
        splits.save(matched);
        assertEquals(3000,expense(id).shares().get(1).outstandingMinor());
        assertEquals(Evidence.TRANSFER,expense(id).settlements().getFirst().evidence());
        assertEquals(before,ledger.position(DATE));
        conflict(() -> splits.save(settle(id,3,null,100)));
        assertThrows(IllegalArgumentException.class, () -> splits.save(settle(id,4,null,3001)));
        as(member,() -> {
            assertEquals(403,assertThrows(ResponseStatusException.class,() -> splits.save(change(id,4,Action.CANCEL,null)))
                    .getStatusCode().value());
            splits.save(change(id,4,Action.ACCEPT,other.key()));
        });
        String[] result = {""};
        as(member, () -> {
            var view = expense(id);
            assertEquals(1,view.shares().size());
            assertEquals(1,view.settlements().size());
            assertNull(view.settlements().getFirst().evidence());
            assertNull(view.purchase());
            result[0] = json.valueToTree(splits.workspace()).toString();
        });
        for (String secret : List.of("Private",purchaseId,in,out,external.key(),external.label(),me.key(),"Private revision explanation"))
            assertFalse(result[0].contains(secret),secret);
        String third = invite("synthetic-third");
        as(third, () -> {
            assertTrue(splits.workspace().expenses().isEmpty());
            assertEquals(404,assertThrows(ResponseStatusException.class,() -> splits.save(change(id,5,Action.ACCEPT,other.key())))
                    .getStatusCode().value());
        });
        splits.save(reverse(id,5,matched.operationId()));
        assertEquals(4000,expense(id).shares().get(1).outstandingMinor());
        assertTrue(expense(id).settlements().getFirst().reversed());
        assertEquals(6,expense(id).history().size());
        assertEquals(before,ledger.position(DATE));
    }

    @Test void crossFeatureReservationsAndEncryptedRestoreRejectDuplicateEvidenceAtomically() throws Exception {
        String purchaseId = entry(account,"Private purchase","-100.01");
        String receiptId = entry(account,"Ordinary\tcredit","20.00");
        var cashBefore = ledger.position(DATE);
        var source = claims.workspace().sources().stream().filter(s -> s.id().equals(receiptId)).findFirst().orElseThrow();
        var allocation = new ClaimService.Allocation(receiptId,source.fingerprint(),500L);
        String id = uuid();
        splits.save(propose(id,purchase(purchaseId),me,other,external));
        var payment = settle(id,1,receipt(receiptId),1500);
        var claimId = uuid();
        var claim = claim(claimId,0,List.of(allocation));
        claims.save(claim);
        assertFalse(splits.workspace().payments().stream().anyMatch(s -> s.ref().id().equals(receiptId)));
        conflict(() -> splits.save(payment));
        assertEquals(1,expense(id).revision());
        claims.save(claim(claimId,1,List.of()));
        splits.save(payment);
        assertEquals(cashBefore,ledger.position(DATE));
        var forged = claim(claimId,2,List.of(allocation));
        conflict(() -> claims.save(forged));
        assertEquals(2,claims.workspace().claims().getFirst().revision());
        byte[] valid = backup.exportBackup(BACKUP);
        db.update("""
                insert into claim_revisions(owner_id,claim_id,revision,operation_id,recorded_at,payload)
                values('owner',?,3,?,current_timestamp,?)
                """,claimId,forged.operationId(),json.writeValueAsString(forged));
        byte[] collision = backup.exportBackup(BACKUP);
        clearWorkspace();
        assertThrows(IllegalArgumentException.class, () -> backup.restore(collision,BACKUP,CONFIRM));
        assertEquals(0L,backup.counts().get("SPLIT_REVISIONS"));
        assertTrue(backup.counts().values().stream().allMatch(count -> count==0));
        assertEquals(2L,backup.restore(valid,BACKUP,CONFIRM).get("SPLIT_REVISIONS"));
        splits.save(payment);
        assertEquals(1834,expense(id).shares().get(1).outstandingMinor());
        assertEquals(Evidence.RECEIPT,expense(id).settlements().getFirst().evidence());
        assertEquals("Ordinary credit",expense(id).settlements().getFirst().note());
        assertEquals(cashBefore,ledger.position(DATE));
    }

    private ClaimService.Save claim(String id, long revision, List<ClaimService.Allocation> allocations) {
        return new ClaimService.Save(id,revision,uuid(),"Synthetic payer","INSURER","Synthetic manual evidence",
                5000L,5000L,DATE,null,"APPROVED",null,List.of(),allocations);
    }

    @Test void staleEvidenceWithholdsDueAndCanBeReversedAndReplaced() {
        String purchaseId = entry(account,"Correctable purchase","-100.01");
        String receiptId = entry(account,"Correctable receipt","20.00");
        String id = uuid();
        splits.save(propose(id,purchase(purchaseId),me,other,external));
        var payment = settle(id,1,receipt(receiptId),1500);
        splits.save(payment);
        reviews.classify(receiptId,new ActivityReviewService.Classification(revision(account),category,"PROVISIONAL",REASON,false));
        assertNull(expense(id).shares().get(1).outstandingMinor());
        assertTrue(expense(id).settlements().getFirst().stale());
        conflict(() -> splits.save(settle(id,2,null,500)));
        splits.save(reverse(id,2,payment.operationId()));
        assertEquals(3334,expense(id).shares().get(1).outstandingMinor());
        var manual = settle(id,3,null,500);
        splits.save(manual);
        reviews.classify(purchaseId,new ActivityReviewService.Classification(revision(account),category,"PROVISIONAL",REASON,false));
        assertTrue(expense(id).purchaseStale());
        assertNull(expense(id).shares().get(1).outstandingMinor());
        assertThrows(IllegalArgumentException.class, () -> splits.save(change(id,4,Action.CANCEL,null)));
        splits.save(reverse(id,4,manual.operationId()));
        splits.save(change(id,5,Action.CANCEL,null));
        ledger.correct(account,purchaseId,new LedgerService.Correction(revision(account),
                new LedgerService.Row("Correctable purchase",DATE,"Correctable purchase","-90.00","BOOKED","ACTIVITY"),REASON));
        reviews.classify(purchaseId,new ActivityReviewService.Classification(revision(account),category,"CONFIRMED",REASON,false));
        String replacement = uuid();
        splits.save(propose(replacement,purchase(purchaseId),me,other,external));
        assertTrue(expense(id).cancelled());
        assertEquals(3000,expense(replacement).shares().get(1).outstandingMinor());
    }

    @Test void bookedFullAndPartialRefundsWithholdTheOriginalShare() {
        String full = entry(account,"Fully refunded purchase","-100.01");
        String partial = entry(account,"Partly refunded purchase","-100.01");
        String id = uuid();
        splits.save(propose(id,purchase(partial),me,other,external));
        Ref fullSource = purchase(full);
        String fullCredit = entry(account,"Full merchant refund","100.01");
        String partialCredit = entry(account,"Partial merchant refund","15.00");
        reviews.link(fullCredit,new ActivityReviewService.Link(revision(account),full,revision(account),"REFUND",REASON));
        reviews.link(partialCredit,new ActivityReviewService.Link(revision(account),partial,revision(account),"REFUND",REASON));
        conflict(() -> splits.save(propose(uuid(),fullSource,me,other,external)));
        assertTrue(expense(id).purchaseStale());
        assertNull(expense(id).shares().get(1).outstandingMinor());
        conflict(() -> splits.save(settle(id,1,null,1000)));
        assertEquals(1,expense(id).revision());
        splits.save(change(id,1,Action.CANCEL,null));
        assertTrue(expense(id).cancelled());
    }

    @Test void simultaneousPaymentsCanOnlyUseTheReceiptOnce() throws Exception {
        String receiptId = entry(account,"One eligible receipt","20.00");
        String one = uuid(), two = uuid();
        splits.save(propose(one,purchase(entry(account,"First dinner","-100.01")),me,other,external));
        splits.save(propose(two,purchase(entry(account,"Second dinner","-100.01")),me,other,external));
        Ref receipt = receipt(receiptId);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> trySettle(gate,settle(one,1,receipt,1000)));
            var second = pool.submit(() -> trySettle(gate,settle(two,1,receipt,1000)));
            gate.countDown();
            assertNotEquals(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
        }
        assertEquals(1,expense(one).settlements().size()+expense(two).settlements().size());
        assertEquals(3L,backup.counts().get("SPLIT_REVISIONS"));
    }

    private boolean trySettle(CountDownLatch gate, Command command) throws Exception {
        return OwnerFixture.call(() -> {
            assertTrue(gate.await(10,TimeUnit.SECONDS));
            try { splits.save(command); return true; }
            catch (ResponseStatusException ex) { assertEquals(409,ex.getStatusCode().value()); return false; }
        });
    }

    @Test void aReplacementCannotSeePriorParticipantEvidenceOrReuseAFormerShareKey() {
        String id = uuid();
        splits.save(propose(id,purchase(entry(account,"Private purchase","-100.01")),me,other,external));
        var recorded = settle(id,1,null,500);
        splits.save(recorded);
        splits.save(reverse(id,2,recorded.operationId()));
        String third = invite("synthetic-third");
        var replacement = new Pick(uuid(),third,null,4000L);
        splits.save(revise(id,3,List.of(amount(me,3001),replacement,amount(external,3000))));
        as(third, () -> {
            var view = expense(id);
            assertEquals(List.of(4L),view.history().stream().map(SplitService.History::revision).toList());
            assertTrue(view.settlements().isEmpty());
        });
        var recycled = new Pick(other.key(),third,null,4000L);
        assertThrows(IllegalArgumentException.class,
                () -> splits.save(revise(id,4,List.of(amount(me,3001),recycled,amount(external,3000)))));
        assertEquals(4,expense(id).revision());
    }
}
