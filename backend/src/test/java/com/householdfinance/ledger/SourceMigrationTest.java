package com.householdfinance.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.householdfinance.access.*;
import com.householdfinance.ledger.LedgerService.*;
import com.householdfinance.member.MemberService;
import com.householdfinance.service.LedgerWorkbook;
import java.io.ByteArrayOutputStream;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;

@SpringBootTest(properties = {"workspace.password=synthetic-source-workspace-password",
    "spring.datasource.url=jdbc:h2:mem:source-migration;DB_CLOSE_DELAY=-1"})
@ExtendWith(OwnerFixture.class)
class SourceMigrationTest {
  static class TestClock extends Clock {
    Duration offset = Duration.ZERO;
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    public Instant instant() { return Instant.now().plus(offset); }
  }
  @TestConfiguration
  static class Time {
    @Bean @Primary TestClock testClock() { return new TestClock(); }
  }
  @Autowired TestClock clock;
  @Autowired LedgerService ledger;
  @Autowired ImportJournal journal;
  @Autowired LedgerReviewRepository records;
  @Autowired MemberService members;
  final LocalDate today = LocalDate.now(ZoneId.of("Europe/Dublin"));
  static final String AIB = "Posted Account,Posted Transactions Date,Description,Debit Amount,Credit Amount,Balance,Transaction Type\r\n";
  static final String PASSWORD = "synthetic retention password";
  String account;
  String day = today.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yy"));
  String create() {
    return ledger.create(new AccountInput("Synthetic " + UUID.randomUUID(), "CASH", today.minusDays(2),
        "100.00", "Source evidence")).id();
  }
  @BeforeEach void setup() {
    clock.offset = Duration.ZERO;
    account = create();
  }
  @AfterEach void resetTime() { clock.offset = Duration.ZERO; }
  AccountView current() {
    return ledger.position(today).accounts().stream().filter(a -> a.id().equals(account)).findFirst().orElseThrow();
  }
  Approval select(Preview preview, int i, String password) {
    var row = preview.proposals().get(i).row();
    return new Approval(preview.revision(), List.of(row), true, List.of(row.reference()), password, true);
  }
  String source(String id, String label) {
    return id + "," + day + "," + label + ",2.50,,97.50,Debit\r\n";
  }

  @Test void boundedPasteAndProfilesRejectUnknownOrAmbiguousLayouts() {
    String table = "reference\tdate\tdescription\tamount\ns\t" + today + "\tSynthetic\t-3.10\n";
    var p = ledger.preview(account, new PreviewInput(table, "Sheet copy"));
    assertEquals(-310, p.totalMinor());
    for (String invalid : List.of(table + "a\tb\tc\td\n".repeat(500), "x".repeat(100001),
        "Date,Description,Some Amount\n" + today + ",test,1", "%PDF-1.6",
        AIB + source("a","first") + source("b","second"),
        AIB + source("a","two").replace("2.50,,", "2.50,0,"),
        AIB + source("a","bad").replace("97.50", "97.501"),
        AIB + source("a","bad").replace("2.50","1 2.50"),
        "Posted Date,Description,Amount,Transaction Type,Balance\n" + today + ",card,23,unknown,12"))
      assertThrows(IllegalArgumentException.class, () -> ledger.preview(account, new PreviewInput(invalid, "Test")));
    clock.offset = Duration.ofMinutes(11);
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account, p.id(), select(p,0,null)));
    assertTrue(ledger.activity(account).isEmpty());
  }

  @Test void mixedPhysicalLinesPartialReplayAndPrivateIdentitySurviveRename() {
    String text = "\ufeff" + AIB + "\r\n" + source("test-0123","\"  Two\r\nlines  \"")
        + source("test-0123","omitted-secret").replace("2.50","2.555")
        + source("test-0123","Second");
    var input = new PreviewInput(text,"Statement","private-synthetic.csv",null,null);
    var p = ledger.preview(account, input);
    assertEquals("••••0123",p.maskedAccount());
    assertEquals(5,p.issues().getFirst().line());
    assertEquals(6,p.proposals().getLast().line());
    assertNull(p.statementBalanceEuro());
    var first = p.proposals().getFirst().row();
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,p.id(),
        new Approval(p.revision(), List.of(first),true)));
    var tampered = new Row("not-previewed",today,"Extra","-2","BOOKED","ACTIVITY");
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,p.id(),
        new Approval(p.revision(),List.of(first,tampered),true,List.of(first.reference()),null,true)));
    assertTrue(ledger.activity(account).isEmpty());
    assertTrue(ledger.imports(account).isEmpty());
    var saved = ledger.approve(account,p.id(),select(p,0,null));
    assertEquals(saved,ledger.approve(account,p.id(),select(p,0,null)));
    var batch = ledger.imports(account).getFirst();
    assertFalse(batch.retained());
    var line = batch.receipt().rows().getFirst();
    assertEquals("  Two\r\nlines  ",line.originalDescription());
    assertEquals(day,line.originalDate());
    assertEquals(today,line.normalized().date());
    assertEquals(3,line.line());
    assertFalse(records.findById(p.id()).orElseThrow().payload.contains("omitted-secret"));
    assertFalse(ledger.history(account).stream().anyMatch(a -> Objects.toString(a.beforeJson).contains("omitted-secret")));
    var renamed = ledger.rename(account,new Rename(saved.revision(),"Updated source","Synthetic name correction"));
    assertEquals(account, renamed.id());
    assertThrows(IllegalArgumentException.class, () -> ledger.rename(account,new Rename(saved.revision(),"Outdated","Stale")));
    var replay = ledger.preview(account,input);
    assertTrue(replay.seenBefore());
    assertEquals("DUPLICATE",replay.proposals().getFirst().disposition());
    assertEquals("NEW",replay.proposals().getLast().disposition());
    ledger.approve(account,replay.id(),select(replay,1,null));
    assertEquals(9500,current().bookedMinor());
    var other = create();
    assertThrows(IllegalArgumentException.class, () -> ledger.preview(other,input));
    assertThrows(IllegalArgumentException.class, () -> ledger.preview(account,
        new PreviewInput(text.replace("test-0123","test-1234"),"Wrong posted account")));
    ledger.share(account,new Sharing(current().revision(),true));
    var previous = AccessContext.actor();
    try {
      AccessContext.enter(new AccessContext.Actor("guest","guest",Set.of("EDITOR"),0,false));
      assertEquals("Statement",ledger.activity(account).getFirst().source);
      assertTrue(ledger.activity(account).stream().noneMatch(r -> r.reference.contains(p.digest())));
      assertTrue(ledger.history(account).isEmpty());
      assertThrows(IllegalArgumentException.class, () -> ledger.imports(account));
      assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,p.id(),select(p,0,null)));
      assertThrows(IllegalArgumentException.class, () -> ledger.original(account,p.id(),new ImportJournal.Action(1L,"DOWNLOAD",PASSWORD)));
    } finally { AccessContext.enter(previous); }
  }

  @Test void distinctFileLookalikesRequireExplicitChoice() {
    String first = AIB + source("look-0124","Synthetic coffee");
    var p = ledger.preview(account,new PreviewInput(first,"First"));
    ledger.approve(account,p.id(),select(p,0,null));
    var next = ledger.preview(account,new PreviewInput(first + "\n","Other interval"));
    var row = next.proposals().getFirst();
    assertTrue(row.possibleOverlap());
    assertFalse(row.matches().isEmpty());
    assertEquals("NEW", row.disposition());
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,next.id(),
        new Approval(next.revision(),List.of(row.row()),true,List.of(),null,true)));
    ledger.approve(account,next.id(),select(next,0,null));
    assertEquals(9500,current().bookedMinor());
  }

  String workbook() throws Exception {
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      for (String sheetName : List.of("Red","Blue")) {
        var sheet = book.createSheet(sheetName);
        var header = sheet.createRow(0);
        String[] titles = {"ID","Day","Memo","Value","Other"};
        for (int i=0;i<titles.length;i++) header.createCell(i).setCellValue(titles[i]);
        for (int i=1;i<=4;i++) {
          var row = sheet.createRow(i);
          row.createCell(0).setCellValue(sheetName + i);
          row.createCell(1).setCellValue(today.toString());
          row.createCell(2).setCellValue("Synthetic " + sheetName + i);
          var amount = row.createCell(3);
          if (i == 3) amount.setCellFormula("3+4");
          else amount.setCellValue(i == 4 ? 1.005 : -2.50 * i);
          row.createCell(4).setCellValue("Remapped " + i);
        }
      }
      book.write(out);
      return Base64.getEncoder().encodeToString(out.toByteArray());
    }
  }

  Preview mapped(String bytes, int sheet, int reference) {
    var m = new LedgerWorkbook.Mapping(1,sheet,1,reference,2,3,4);
    return ledger.preview(account,new PreviewInput(null,"Mapped sheet","synthetic.xlsx",bytes,m));
  }

  @Test void sheetScopedPartialRemapUndoAndExplicitReload() throws Exception {
    var bytes = workbook();
    assertThrows(IllegalArgumentException.class, () -> new LedgerWorkbook(false).decode(bytes));
    assertThrows(IllegalArgumentException.class, () -> mapped(bytes,1,2));
    var first = mapped(bytes,1,1);
    assertEquals(-750,first.totalMinor());
    assertEquals(2,first.issues().size());
    assertEquals("Red",first.layout().name());
    assertTrue(ledger.activity(account).isEmpty());
    var saved = ledger.approve(account,first.id(),select(first,0,null));
    var remapped = mapped(bytes,1,5);
    assertEquals("DUPLICATE",remapped.proposals().getFirst().disposition());
    assertEquals("NEW",remapped.proposals().getLast().disposition());
    var blue = mapped(bytes,2,1);
    assertEquals("NEW",blue.proposals().getFirst().disposition());
    var undo = new Undo(saved.revision(),"Wrong sheet");
    ledger.undo(account,first.id(),undo);
    assertEquals(10000,current().bookedMinor());
    assertTrue(ledger.imports(account).getFirst().reversed());
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,first.id(),select(first,0,null)));
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,blue.id(),select(blue,0,null)));
    var fresh = mapped(bytes,1,1);
    var loaded = ledger.approve(account,fresh.id(),select(fresh,0,null));
    clock.offset = Duration.ofMinutes(11);
    assertThrows(IllegalArgumentException.class, () -> ledger.undo(account,fresh.id(),new Undo(loaded.revision(),"Expired")));
    assertEquals(9750,current().bookedMinor());
  }

  @Test void equalReconciliationAndPurchaseMatchBothBlockUndoWithoutRevisionChanges() throws Exception {
    ledger.share(account, new Sharing(0L,true));
    var p = mapped(workbook(),1,1);
    var loaded = ledger.approve(account,p.id(),select(p,0,null));
    var entry = ledger.activity(account).getFirst();
    String purchase = UUID.randomUUID().toString();
    var created = members.create(new MemberService.NewPurchase(purchase,"Synthetic","Home","2.50",today,false,
        members.report().token(),true));
    var bought = members.change(purchase,new MemberService.Change(1L,"BOUGHT",null,null,null,created.report().token()));
    members.change(purchase,new MemberService.Change(2L,"MATCH",account,entry.id,null,bought.report().token()));
    var before = ledger.history(account).size();
    var undo = new Undo(loaded.revision(),"Do not remove linked entries");
    assertThrows(IllegalArgumentException.class, () -> ledger.undo(account,p.id(),undo));
    assertEquals(before,ledger.history(account).size());
    assertTrue(members.get().purchases().stream().anyMatch(v -> v.id().equals(purchase) && v.matchValid()));
    members.change(purchase,new MemberService.Change(3L,"UNMATCH",null,null,null,members.report().token()));
    ledger.reconcile(account,today,new Reconcile(loaded.revision(),"97.50","Synthetic statement",true,false));
    assertEquals(loaded.revision(),current().revision());
    assertThrows(IllegalArgumentException.class, () -> ledger.undo(account,p.id(),undo));
    assertTrue(current().reconciled());
    assertEquals(9750,current().bookedMinor());
  }

  @Test void retainedOriginalIsEncryptedPinnedAuditedAndExpires() {
    String text = "reference,date,description,amount\ns," + today + ",Test,-4\nignored,bad,never-in-clear,-5\n";
    var p = ledger.preview(account,new PreviewInput(text,"Review"));
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,p.id(),select(p,0,"short")));
    assertTrue(ledger.activity(account).isEmpty());
    ledger.approve(account,p.id(),select(p,0,PASSWORD));
    var payload = records.findById(p.id()).orElseThrow().payload;
    assertFalse(payload.contains("never-in-clear"));
    assertFalse(payload.contains(PASSWORD));
    ledger.original(account,p.id(),new ImportJournal.Action(1L,"PIN",null));
    clock.offset = Duration.ofDays(31);
    journal.expire();
    assertThrows(IllegalArgumentException.class, () -> ledger.original(account,p.id(),
        new ImportJournal.Action(2L,"DOWNLOAD","wrong passphrase value")));
    assertNotNull(ledger.original(account,p.id(),new ImportJournal.Action(2L,"DOWNLOAD",PASSWORD)).data());
    assertThrows(IllegalArgumentException.class, () -> ledger.original(account,p.id(),new ImportJournal.Action(1L,"DELETE",null)));
    ledger.original(account,p.id(),new ImportJournal.Action(2L,"UNPIN",null));
    clock.offset = Duration.ofDays(62);
    assertThrows(IllegalArgumentException.class, () -> ledger.original(account,p.id(),new ImportJournal.Action(3L,"PIN",null)));
    journal.expire();
    assertFalse(ledger.imports(account).getFirst().retained());
    assertTrue(ledger.history(account).stream().anyMatch(a -> a.action.equals("ORIGINAL_EXPIRED")));
    assertEquals(9600,current().bookedMinor());
  }
  @Test void reexportStillFindsTheOriginalSourceAfterMovingItsApprovedDate() {
    String csv = AIB + source("source-2042","Coffee");
    var p = ledger.preview(account,new PreviewInput(csv,"First"));
    var row = p.proposals().getFirst().row();
    Row earlier = new Row(row.reference(),today.minusDays(1),row.description(),row.amountEuro(),"BOOKED","ACTIVITY");
    ledger.approve(account,p.id(),new Approval(p.revision(),List.of(earlier),true,List.of(),null,true));
    var other = ledger.preview(account,new PreviewInput(csv + "\n","Another export"));
    var possible = other.proposals().getFirst();
    assertEquals("NEW",possible.disposition());
    assertTrue(possible.possibleOverlap());
    assertEquals(List.of(earlier),possible.matches());
    var events = ledger.history(account).size();
    assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,other.id(),
        new Approval(other.revision(),List.of(possible.row()),true,List.of(),null,true)));
    assertEquals(9750,current().bookedMinor());
    assertEquals(1,ledger.activity(account).size());
    assertEquals(1,ledger.imports(account).size());
    assertEquals(events,ledger.history(account).size());
  }

  @Test void finalEditedFactsMustBeCheckedAgainstSavedAndOtherSelectedRows() {
    String original = source("edit-2142","Coffee");
    var p = ledger.preview(account,new PreviewInput(AIB + original,"First"));
    ledger.approve(account,p.id(),select(p,0,null));
    String a = source("edit-2142","Other").replace("2.50","3.00");
    String b = source("edit-2142","Different").replace("2.50","4.00");
    var preview = ledger.preview(account,new PreviewInput(AIB + a + b,"Second"));
    assertTrue(preview.proposals().stream().noneMatch(Proposal::possibleOverlap));
    var left = preview.proposals().getFirst().row();
    var right = preview.proposals().getLast().row();
    var existing = new Row(left.reference(),today,"Coffee","-2.50","BOOKED","ACTIVITY");
    var twin = new Row(right.reference(),today,"Other","-3.00","BOOKED","ACTIVITY");
    var matches = ledger.recheck(account,preview.id(),new Recheck(List.of(existing,right)));
    assertTrue(matches.getFirst().possibleOverlap());
    assertEquals("Coffee",matches.getFirst().matches().getFirst().description());
    assertTrue(ledger.recheck(account,preview.id(),new Recheck(List.of(left,twin))).stream()
        .allMatch(Comparison::possibleOverlap));
    var events = ledger.history(account).size();
    for (var selection : List.of(List.of(right,existing),List.of(left,twin))) {
      assertThrows(IllegalArgumentException.class, () -> ledger.approve(account,preview.id(),
          new Approval(preview.revision(),selection,true,List.of(),null,true)));
      assertEquals(9750,current().bookedMinor());
      assertEquals(1,ledger.activity(account).size());
      assertEquals(1,ledger.imports(account).size());
      assertEquals(events,ledger.history(account).size());
    }
    var result = ledger.approve(account,preview.id(),new Approval(preview.revision(),List.of(left,twin),true,
        List.of(left.reference(),right.reference()),null,true));
    assertEquals(2,result.added());
    assertEquals(9150,current().bookedMinor());
  }

}
