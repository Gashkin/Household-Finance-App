package com.householdfinance.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.*;
import com.householdfinance.ledger.*;
import com.householdfinance.payroll.PayrollService;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static com.householdfinance.ledger.NetWorthService.*;

@SpringBootTest(properties={"workspace.password=synthetic-wealth-password","spring.datasource.url=jdbc:h2:mem:net-worth;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc @ExtendWith(OwnerFixture.class)
class NetWorthJourneyTest {
  @Autowired NetWorthService wealth; @Autowired GoalService goals; @Autowired DebtService debts;
  @Autowired PayrollService payroll; @Autowired LedgerService ledger; @Autowired JdbcTemplate db;
  @Autowired WorkspaceBackupService backup; @Autowired AccessService access; @Autowired ObjectMapper json;
  @Autowired MockMvc mvc;
  final LocalDate to=LocalDate.now(ZoneId.of("Europe/Dublin")), from=to.minusMonths(1);
  String id() { return UUID.randomUUID().toString(); }
  Valuation val(LocalDate date,String amount) { return new Valuation(date,amount,"valuation-secret",false); }
  @BeforeEach void reset() {
    var tables=new ArrayList<>(backup.counts().keySet()); Collections.reverse(tables);
    tables.forEach(t->db.update("delete from "+t));
    db.update("delete from household_users where id<>'owner'");
    access.ensureOwner();
  }

  @Test void countsLinkedEvidenceOnceAndExplainsFirstCoverageAndCorrections() {
    var cash=ledger.create(new LedgerService.AccountInput("Savings","CASH",from.minusYears(1),"1000.01","ledger-secret"));
    var card=ledger.create(new LedgerService.AccountInput("Card","DEBT",from.minusYears(1),"-1000.00","lender-secret"));
    goals.change(new GoalService.Change(0L,id(),"Synthetic goal",id(),"Holiday","SAVINGS",to.plusDays(90),2,"500.00",
        "200.00","10.00",cash.id(),null,null,false,false,0L));
    var terms=new DebtService.Terms(card.id(),"Fixture card","CARD",cash.id(),"5000.00","100.00","0.00",
        to.plusYears(10),"1000.00","0.00","Synthetic terms",List.of(new DebtService.Rate(from.minusYears(1),"6")));
    var statement=new DebtService.Statement(id(),from,to.minusDays(1),to.plusDays(10),"Statement",true,
        "1000.00","0.00","0.00","0.00","0.00","1000.00","25.00",null);
    debts.change(new DebtService.Change(0L,id(),"Synthetic lender",id(),terms,statement));
    payroll.save(new PayrollService.Save(null,null,"Synthetic job","MONTHLY","pay-secret",from,true,null,
        new PayrollService.Amounts(null,null,null,null,10000L,20000L,null,null),null,null,null,null,null));
    String slip=payroll.workspace().slips().getFirst().id();
    var before=ledger.position(to);
    String pot=id(), property=id(), liability=id();
    wealth.create(pot,new Create("Pot",Kind.PENSION,slip,val(from.minusYears(2),"2000.00")));
    wealth.create(property,new Create("Home",Kind.PROPERTY,null,val(to,"75000.00")));
    wealth.create(liability,new Create("External loan",Kind.LIABILITY,null,val(from,"100.00")));
    wealth.value(pot,new Update(1L,val(to,"2100.00")));
    wealth.value(pot,new Update(2L,val(to,"2200.02")));
    wealth.value(liability,new Update(1L,val(to,"0")));
    assertThrows(ResponseStatusException.class,()->wealth.value(pot,new Update(2L,val(to,"99999"))));
    var r=wealth.report(from,to,Scope.VISIBLE);
    assertEquals(new Total(300001,110000,190001),r.start());
    assertEquals(new Total(7820003,100000,7720003),r.end());
    assertEquals(7500000,r.firstRecordedMinor()); assertEquals(30002,r.comparableChangeMinor());
    assertEquals(r.end().netMinor()-r.start().netMinor(),r.firstRecordedMinor()+r.comparableChangeMinor());
    assertNull(r.rows().stream().filter(x->x.name().equals("Home")).findFirst().orElseThrow().start());
    var pension=r.rows().stream().filter(x->x.name().equals("Pot")).findFirst().orElseThrow();
    assertTrue(pension.start().stale()); assertFalse(pension.end().stale());
    assertTrue(pension.references().getFirst().contains("pay-secret"));
    assertTrue(r.rows().stream().anyMatch(x->x.references().contains("Debt: Fixture card")));
    assertTrue(r.rows().stream().anyMatch(x->x.references().contains("Savings goal: Holiday")));
    assertEquals(3,wealth.history(pot).size()); assertEquals(before,ledger.position(to));
  }

  @Test void overdraftAndCardCreditCrossZeroWithoutChangingTheBridge() {
    var cash=ledger.create(new LedgerService.AccountInput("Current","CASH",from,"-30.01","Opening"));
    var card=ledger.create(new LedgerService.AccountInput("Overpaid card","DEBT",from,"0","Opening"));
    ledger.manual(cash.id(),new LedgerService.Manual(0L,new LedgerService.Row("deposit",to,"Deposit","40.02","BOOKED","ACTIVITY"),"Statement",true));
    ledger.manual(card.id(),new LedgerService.Manual(0L,new LedgerService.Row("credit",to,"Credit","5.00","BOOKED","ACTIVITY"),"Statement",true));
    var r=wealth.report(from,to,Scope.VISIBLE);
    assertEquals(new Total(0,3001,-3001),r.start());
    assertEquals(new Total(1501,0,1501),r.end());
    assertEquals(4502,r.comparableChangeMinor()); assertEquals(0,r.firstRecordedMinor());
    assertEquals(4502,r.changeMinor());
  }

  Cookie login(String name,String password) throws Exception {
    var response=mvc.perform(post("/api/workspace/unlock").header("X-Workspace-Request","1").contentType("application/json")
        .content(json.writeValueAsBytes(Map.of("username",name,"password",password))))
        .andExpect(status().isNoContent()).andReturn().getResponse();
    return new Cookie("workspace_session",response.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1]);
  }
  String export(Cookie who,Scope scope) throws Exception {
    return mvc.perform(get("/api/net-worth/export").param("from",from.toString()).param("to",to.toString())
        .param("scope",scope.name()).cookie(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
  }
  @Test void sharedExportsHideSourcesAndRevocationRemovesHistoricalTotals() throws Exception {
    Cookie owner=login("owner","synthetic-wealth-password");
    var cash=ledger.create(new LedgerService.AccountInput("Cash","CASH",from.minusYears(1),"10.01","ledger-secret"));
    ledger.share(cash.id(),new LedgerService.Sharing(0L,true));
    String house=id(); wealth.create(house,new Create("Shared home",Kind.PROPERTY,null,val(from,"200.01")));
    wealth.share(house,new Sharing(1L,true));
    wealth.create(id(),new Create("Private item",Kind.OTHER_ASSET,null,val(from,"77.77")));
    var invite=access.invite("wealth-reader");
    access.accept(invite.code(),"synthetic-wealth-member",true);
    var member=access.users().stream().filter(u->u.username().equals("wealth-reader")).findFirst().orElseThrow();
    access.change(member.id(),new AccessService.Change(member.revision(),Set.of("EDITOR"),"ACTIVE"));
    Cookie other=login("wealth-reader","synthetic-wealth-member");
    String privateReport=export(owner,Scope.VISIBLE);
    for(String secret:List.of("ledger-secret","valuation-secret","Private item")) assertTrue(privateReport.contains(secret));
    for(String report:List.of(export(owner,Scope.SHARED),export(other,Scope.VISIBLE),export(other,Scope.SHARED))) {
      assertEquals(21002,json.readTree(report).at("/end/netMinor").asLong());
      for(String secret:List.of("ledger-secret","valuation-secret","Private item",house,cash.id()))assertFalse(report.contains(secret));
    }
    mvc.perform(get("/api/net-worth/holdings/"+house+"/history").cookie(other)).andExpect(status().isNotFound());
    mvc.perform(post("/api/net-worth/holdings/"+house+"/valuations").cookie(other).header("X-Workspace-Request","1")
        .contentType("application/json").content(json.writeValueAsBytes(new Update(2L,val(to,"500"))))).andExpect(status().isNotFound());
    wealth.share(house,new Sharing(2L,false));
    mvc.perform(get("/api/net-worth/editor").cookie(other)).andExpect(status().isUnauthorized());
    String after=export(login("wealth-reader","synthetic-wealth-member"),Scope.VISIBLE);
    assertFalse(after.contains("Shared home"));assertEquals(1001,json.readTree(after).at("/start/netMinor").asLong());
  }

  @Test void encryptedRecoveryPreservesAllObservationsAndAcceptsPreviousManifest() throws Exception {
    String item=id(), password="synthetic-archive-passphrase", confirm="RESTORE INTO EMPTY WORKSPACE";
    wealth.create(item,new Create("Fixture property",Kind.PROPERTY,null,val(from,"9000")));
    wealth.value(item,new Update(1L,val(to,"9001.01")));
    var history=wealth.history(item); var report=wealth.report(from,to,Scope.VISIBLE);
    byte[] envelope=backup.exportBackup(password);
    var archive=json.readValue(BackupCrypto.decrypt(envelope,password),WorkspaceBackupService.Archive.class);
    var old=new WorkspaceBackupService.Archive(11,archive.createdAt(),LegacyArchiveFixture.tables(archive,11));
    var invalid = new LinkedHashMap<>(archive.tables());
    // Both sides of the FK agree, but a UUID route would normalize the uppercase key.
    for (String table : WorkspaceBackupService.WEALTH_TABLES) {
      var data = invalid.get(table);
      int index = data.columns().indexOf(table.equals("WEALTH_HOLDINGS") ? "ID" : "HOLDING_ID");
      var rows = data.rows().stream().map(row -> {
        List<String> copy = new ArrayList<>(row);
        copy.set(index, "ABBA0000-0000-0000-0000-000000000001");
        return copy;
      }).toList();
      invalid.put(table, new WorkspaceBackupService.TableData(data.columns(), rows));
    }
    var malformed = new WorkspaceBackupService.Archive(archive.version(),archive.createdAt(),invalid);
    byte[] bad = BackupCrypto.encrypt(json.writeValueAsBytes(malformed),password);
    reset();
    assertThrows(IllegalArgumentException.class, () -> backup.restore(bad,password,confirm));
    assertEquals(0L, backup.counts().get("WEALTH_HOLDINGS"));
    assertEquals(0L, backup.counts().get("WEALTH_VALUATIONS"));
    backup.restore(envelope,password,confirm);
    assertEquals(history,wealth.history(item));assertEquals(report,wealth.report(from,to,Scope.VISIBLE));
    reset();backup.restore(BackupCrypto.encrypt(json.writeValueAsBytes(old),password),password,confirm);
    assertTrue(wealth.report(from,to,Scope.VISIBLE).rows().isEmpty());
  }
}
