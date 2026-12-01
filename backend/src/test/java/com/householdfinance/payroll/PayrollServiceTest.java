package com.householdfinance.payroll;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.ledger.LedgerService;
import com.householdfinance.payroll.PayrollService.Amounts;
import com.householdfinance.payroll.PayrollService.Save;
import com.householdfinance.payroll.PayrollService.Slip;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties = {"workspace.password=synthetic-payroll-password",
    "spring.datasource.url=jdbc:h2:mem:payroll-service;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class PayrollServiceTest {
  private static final LocalDate DATE = LocalDate.of(2026,1,1);
  private static final Amounts PAY = new Amounts(200_000L,10_000L,2_000L,40_000L,6_000L,9_000L,166_000L,8_000L);
  @Autowired PayrollService payroll;
  @Autowired AccessService access;
  @Autowired LedgerService ledger;
  @Autowired JdbcTemplate db;

  @BeforeEach void setup() {
    access.ensureOwner();
    for (String table : List.of("payroll_baselines","payroll_slips","ledger_entries","ledger_accounts","ledger_audit"))
      db.update("delete from " + table);
  }
  private Save input(Slip slip, String reference, String frequency, String layout, boolean regular,
      Amounts amounts, String receipt, LocalDate date) {
    return new Save(slip == null ? null : slip.id(), slip == null ? null : slip.revision(), "Synthetic payroll",
        frequency, reference, date, regular, layout, amounts, receipt, null, null);
  }
  private Slip by(String reference) {
    return payroll.workspace().slips().stream().filter(s -> s.reference().equals(reference)).findFirst().orElseThrow();
  }
  private static void actor(String id, String role) {
    AccessContext.enter(new AccessContext.Actor(id,id,Set.of(role),1,false));
  }
  private String account(String kind) {
    return ledger.create(new LedgerService.AccountInput("Synthetic "+kind,kind,DATE,"100.00","Synthetic opening")).id();
  }
  private String add(String account, String ref, String amount, String kind, String status) {
    var rev = db.queryForObject("select revision from ledger_accounts where id=?", Long.class, account);
    ledger.manual(account,new LedgerService.Manual(rev,new LedgerService.Row(ref,DATE,ref,amount,status,kind),
        "Synthetic bank evidence",true));
    return db.queryForObject("select id from ledger_entries where account_id=? and reference=?",String.class,account,ref);
  }
  @Test void linksOnceToOwnedIncomingCashAndRechecksCorrectionsTransfersVoidsAndReversals() {
    String cash = account("CASH"), debt = account("DEBT");
    String pay = add(cash,"Received pay","1660.00","ACTIVITY","BOOKED");
    add(debt,"Card credit","27.00","ACTIVITY","BOOKED");
    add(cash,"Transfer","27.00","TRANSFER","BOOKED");
    add(cash,"Pending","27.00","ACTIVITY","PENDING");
    add(cash,"Debit","-27.00","ACTIVITY","BOOKED");
    assertEquals(List.of(pay), payroll.workspace().receipts().stream().map(r->r.id()).toList());
    var ledgerBefore = ledger.position(DATE);
    var save = input(null,"A","MONTHLY","Print A",true,PAY,pay,DATE);
    payroll.save(save);
    assertEquals(ledgerBefore, ledger.position(DATE));
    var slip = by("A");
    assertEquals("MATCHED", slip.bankState());
    assertEquals(0L, slip.arithmeticVarianceMinor());
    assertEquals(0L, slip.varianceMinor());
    assertThrows(IllegalArgumentException.class, () -> payroll.save(input(null,"B","MONTHLY","B",true,PAY,pay,DATE)));
    assertThrows(IllegalArgumentException.class, () -> payroll.save(save));
    db.update("update ledger_entries set amount_minor=166001 where id=?",pay);
    assertEquals("CHANGED",payroll.slip(slip.id()).bankState());
    assertEquals(1L,payroll.slip(slip.id()).varianceMinor());
    payroll.save(input(slip,"A","MONTHLY","Print A",true,PAY,pay,DATE));
    assertEquals("VARIANCE",payroll.slip(slip.id()).bankState());
    db.update("update ledger_entries set status='VOID' where id=?",pay);
    assertEquals("INVALIDATED",payroll.slip(slip.id()).bankState());
    assertNull(payroll.slip(slip.id()).receipt());
    db.update("update ledger_entries set status='BOOKED',link_type='REFUND' where id=?",pay);
    assertTrue(payroll.workspace().receipts().isEmpty());
    db.update("update ledger_entries set link_type=null where id=?",pay);
    String reverse = add(cash,"Reverse pay","-1660.01","ACTIVITY","BOOKED");
    db.update("update ledger_entries set link_type='REVERSAL',linked_entry_id=? where id=?",pay,reverse);
    assertEquals("INVALIDATED",payroll.slip(slip.id()).bankState());
  }

  @Test void approvalsFreezeLikePeriodGrossAndNeverTreatUnknownAsZeroOrBonusAsRaise() {
    payroll.save(input(null,"Jan","MONTHLY",null,true,PAY,null,DATE));
    var january = by("Jan");
    assertEquals("Manual", january.layout());
    payroll.approve(january.id(),january.revision());
    assertThrows(ResponseStatusException.class, () -> payroll.approve(january.id(),january.revision()));
    var missing = new Amounts(203_000L,null,null,null,null,null,154_000L,null);
    payroll.save(input(null,"Feb","MONTHLY","Print B",true,missing,null,DATE.plusMonths(1)));
    assertEquals(3000L, by("Feb").baselineDeltaMinor());
    assertNull(by("Feb").arithmeticVarianceMinor());
    payroll.save(input(null,"Supplement","MONTHLY","Print B",false,PAY,null,DATE.plusMonths(1)));
    payroll.save(input(null,"Weekly","WEEKLY","Print A",true,PAY,null,DATE.plusMonths(1)));
    assertNull(by("Weekly").baselineDeltaMinor());
    assertNull(by("Supplement").baselineDeltaMinor());
    assertThrows(IllegalArgumentException.class, () -> payroll.approve(by("Supplement").id(),1L));
    assertEquals(18000L, payroll.workspace().employeeTotalMinor());
    assertEquals(27000L, payroll.workspace().employerTotalMinor());
    payroll.save(input(by("Jan"),"Jan","MONTHLY","New print",true,missing,null,DATE));
    assertEquals(200000L, payroll.workspace().baselines().getFirst().regularMinor());
    assertEquals(3000L, by("Jan").baselineDeltaMinor());
    payroll.approve(by("Jan").id(),by("Jan").revision());
    assertEquals(2,payroll.workspace().baselines().size());
    assertEquals(0L,by("Feb").baselineDeltaMinor());
  }

  @Test void originalOwnedAndOptInAndOtherUsersCannotInspectOrReplaceSlipOrSelectItsBankAccount() {
    String pay = add(account("CASH"),"Bank pay","1660.00","ACTIVITY","BOOKED");
    String doc = Base64.getEncoder().encodeToString("%PDF-1.4 synthetic bytes".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    var input = new Save(null,null,"Synthetic payroll","MONTHLY","Jan",DATE,true,"Print",PAY,pay,doc,"application/pdf");
    payroll.save(input);
    var slip = by("Jan");
    assertTrue(slip.hasOriginal());
    assertEquals(doc,Base64.getEncoder().encodeToString(payroll.original(slip.id()).bytes()));
    db.update("merge into household_users(id,username,roles,state) key(id) values('editor2','editor2','EDITOR','ACTIVE')");
    db.update("update ledger_accounts set shared=true");
    actor("editor2","EDITOR");
    assertTrue(payroll.workspace().receipts().isEmpty());
    assertTrue(payroll.workspace().slips().isEmpty());
    assertThrows(ResponseStatusException.class,() -> payroll.original(slip.id()));
    assertThrows(ResponseStatusException.class,() -> payroll.deleteOriginal(slip.id(),1L));
    assertThrows(ResponseStatusException.class,() -> payroll.save(input(slip,"Jan","MONTHLY","Print",true,PAY,null,DATE)));
    assertThrows(IllegalArgumentException.class,() -> payroll.save(input(null,"Jan","MONTHLY","Print",true,PAY,pay,DATE)));
    actor("owner","ADMIN");
    assertThrows(ResponseStatusException.class,payroll::workspace);
    actor("owner","READER");
    assertThrows(ResponseStatusException.class,() -> payroll.original(slip.id()));
    actor("owner","EDITOR");
    payroll.save(input(slip,"Jan","MONTHLY","Print B",true,PAY,null,DATE));
    assertTrue(by("Jan").hasOriginal());
    assertThrows(ResponseStatusException.class,() -> payroll.deleteOriginal(slip.id(),1L));
    payroll.deleteOriginal(slip.id(),by("Jan").revision());
    assertFalse(by("Jan").hasOriginal());
    assertThrows(ResponseStatusException.class,() -> payroll.original(slip.id()));
    assertThrows(IllegalArgumentException.class,() -> PayrollService.validateOriginal("image/png",doc));
    assertThrows(IllegalArgumentException.class,() -> PayrollService.validateOriginal("image/png","a".repeat(220_000)));
  }
}
