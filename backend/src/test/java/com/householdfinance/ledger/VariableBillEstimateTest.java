package com.householdfinance.ledger;

import com.householdfinance.access.*;
import com.householdfinance.workspace.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"workspace.password=synthetic-bill-estimate-password","spring.datasource.url=jdbc:h2:mem:bill-estimates;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@org.junit.jupiter.api.extension.ExtendWith(OwnerFixture.class)
class VariableBillEstimateTest {
 @Autowired VariableBillEstimates estimates;@Autowired CommitmentService bills;@Autowired LedgerService ledger;
 @Autowired ActivityReviewService review;@Autowired WorkspaceBackupService backups;@Autowired JdbcTemplate jdbc;
 @Autowired MockMvc mvc;@Autowired ObjectMapper json;@Autowired LedgerEntryRepository entries;
 String account,category,schedule,target;LocalDate today=LocalDate.now(ZoneId.of("Europe/Dublin"));
 String id(){return UUID.randomUUID().toString();}
 long revision(){return bills.get().state().revision();}
 long accountRevision(){return ledger.position(today).accounts().stream().filter(a->a.id().equals(account)).findFirst().orElseThrow().revision();}
 @BeforeEach void reset(){
  var tables=new ArrayList<>(backups.counts().keySet());Collections.reverse(tables);tables.forEach(t->jdbc.update("DELETE FROM "+t));
  account=ledger.create(new LedgerService.AccountInput("Synthetic utility account","CASH",LocalDate.of(2000,1,1),"1000.00","Synthetic")).id();
  category=review.category(null,new ActivityReviewService.CategoryInput(null,"Synthetic utilities",null,false,"0.00",null,"Synthetic")).id();
  schedule=id();var anchor=today.minusMonths(4);var rule=new CommitmentService.Rule("Synthetic variable bill",account,category,"EXPENSE","EXPECTED","ESTIMATED","20.00","MONTHLY",anchor,null,null,0,null);
  bills.batch(new CommitmentService.Batch(revision(),id(),"Synthetic schedule",List.of(new CommitmentService.Edit(schedule,0L,anchor,false,rule))));
  target=schedule+"/"+today;
 }
 LedgerEntry payment(LocalDate date,String amount){
  var ref=id();ledger.manual(account,new LedgerService.Manual(accountRevision(),new LedgerService.Row(ref,date,"Synthetic full utility",amount,"BOOKED","ACTIVITY"),"Synthetic",true));
  var e=ledger.activity(account).stream().filter(x->x.reference.equals(ref)).findFirst().orElseThrow();
  review.classify(e.id,new ActivityReviewService.Classification(accountRevision(),category,"CONFIRMED","Synthetic approved",false));return e;
 }
 void match(String occurrence,LedgerEntry e){bills.exception(new CommitmentService.ExceptionInput(revision(),id(),"Synthetic explicit match",occurrence,null,null,false,e.id,"MATCH",accountRevision()));}
 void seed(String... amounts){for(int i=0;i<amounts.length;i++){var date=today.minusMonths(amounts.length-i);match(schedule+"/"+date,payment(date,amounts[i]));}}
 VariableBillEstimates.Selection selection(){return new VariableBillEstimates.Selection(target,estimates.load(target).evidence().samples().stream().filter(VariableBillEstimates.Sample::eligible).map(VariableBillEstimates.Sample::occurrenceId).toList(),true);}
 VariableBillEstimates.Save request(VariableBillEstimates.View v,String action,String amount){return new VariableBillEstimates.Save(v.revision(),id(),v.fingerprint(),action,amount,"Synthetic reviewed estimate",v.evidence().selection());}
 CommitmentService.Occurrence target(){return bills.upcoming(today,today.plusDays(10)).stream().filter(o->o.id().equals(target)).findFirst().orElseThrow();}
 Map<String,Long> invariant(){return Map.of("revision",revision(),"entries",entries.count(),"audit",jdbc.queryForObject("SELECT COUNT(*) FROM LEDGER_AUDIT",Long.class),"cash",ledger.position(today).cashMinor());}
 @Test void editableAcceptancePreservesMovedDueDateLedgerAndImmutableVariance(){
  seed("-9.00","-10.00","-11.00");
  bills.exception(new CommitmentService.ExceptionInput(revision(),id(),"Synthetic moved bill",target,today.plusDays(2),"25.00",false,null,"OVERRIDE",null));
  var v=estimates.preview(selection());assertEquals(1000L,v.evidence().suggestedMinor());assertEquals(900L,v.evidence().minimumMinor());assertEquals(1100L,v.evidence().maximumMinor());
  assertEquals(4,v.evidence().scheduledPeriods());assertEquals(2500L,v.currentMinor());var before=invariant();
  var request=request(v,"ACCEPT","10.50");var saved=estimates.decide(request);assertEquals(1050L,target().amountMinor());assertEquals(today.plusDays(2),target().date());
  assertEquals(before.get("entries"),entries.count());assertEquals(before.get("cash"),ledger.position(today).cashMinor());
  assertEquals(1050L,saved.history().getFirst().decision().acceptedMinor());var revisionAfter=revision();
  estimates.decide(request);assertEquals(revisionAfter,revision());assertEquals(1,estimates.load(target).history().size());
  bills.exception(new CommitmentService.ExceptionInput(revision(),id(),"Synthetic later manual change",target,today.plusDays(2),"12.00",false,null,"OVERRIDE",null));
  match(target,payment(today,"-11.25"));var history=estimates.load(target).history();assertEquals(1125L,history.getFirst().actualMinor());assertEquals(75L,history.getFirst().varianceMinor());assertEquals(1050L,history.getFirst().decision().acceptedMinor());
  assertEquals(1,estimates.decide(request).history().size());
 }
 @Test void unavailableSparseStaleAndPartialHistoryNeverChangesFinancialState(){
  var empty=estimates.load(target);assertEquals("UNAVAILABLE",empty.evidence().status());
  seed("-9.00","-10.00");var sparse=estimates.preview(selection());assertNull(sparse.evidence().suggestedMinor());var before=invariant();
  assertThrows(IllegalArgumentException.class,()->estimates.decide(request(sparse,"ACCEPT","10.00")));assertEquals(before,invariant());
  var notComplete=estimates.preview(new VariableBillEstimates.Selection(target,selection().completeOccurrenceIds(),false));assertNull(notComplete.evidence().suggestedMinor());
  var old=today.minusMonths(8);var s=id();var rule=new CommitmentService.Rule("Synthetic old bill",account,category,"EXPENSE","EXPECTED","ESTIMATED","10.00","MONTHLY",old,null,null,0,null);
  bills.batch(new CommitmentService.Batch(revision(),id(),"Synthetic old schedule",List.of(new CommitmentService.Edit(s,0L,old,false,rule))));
  for(int n=8;n>=6;n--){var d=today.minusMonths(n);match(s+"/"+d,payment(d,"-10.00"));}
  var selected=estimates.load(s+"/"+today).evidence().samples().stream().filter(VariableBillEstimates.Sample::eligible).map(VariableBillEstimates.Sample::occurrenceId).toList();
  var stale=estimates.preview(new VariableBillEstimates.Selection(s+"/"+today,selected,true));assertNull(stale.evidence().suggestedMinor());assertTrue(stale.evidence().warnings().stream().anyMatch(w->w.contains("stale")));
 }
 @Test void changedAccountScheduleAndSelectionRejectWithoutPartialWrites(){
  seed("-9.00","-10.00","-11.00");var v=estimates.preview(selection());payment(today,"-1.00");var before=invariant();
  assertThrows(IllegalArgumentException.class,()->estimates.decide(request(v,"ACCEPT","10.00")));assertEquals(before,invariant());
  var fresh=estimates.preview(selection());var basis=bills.estimateBasis(target);
  bills.batch(new CommitmentService.Batch(revision(),id(),"Synthetic changed tariff",List.of(new CommitmentService.Edit(schedule,basis.state().schedules().getFirst().revision(),today,false,new CommitmentService.Rule("Synthetic new tariff",account,category,"EXPENSE","EXPECTED","ESTIMATED","30.00","MONTHLY",today.minusMonths(4),null,null,0,null)))));
  before=invariant();assertThrows(IllegalArgumentException.class,()->estimates.decide(request(fresh,"ACCEPT","10.00")));assertEquals(before,invariant());assertTrue(estimates.load(target).evidence().samples().isEmpty());
  assertThrows(IllegalArgumentException.class,()->estimates.preview(new VariableBillEstimates.Selection(target,List.of("unavailable"),true)));
 }
 @Test void refundsChangedMatchesOutliersRoundingAndDismissalAreExplicit(){
  seed("-10.00","-10.01","-10.02","-99.00");var v=estimates.preview(selection());assertEquals(1002L,v.evidence().suggestedMinor());assertTrue(v.evidence().warnings().stream().anyMatch(w->w.contains("outlier")));
  var before=invariant();var request=request(v,"DISMISS",null);estimates.decide(request);assertEquals(before.get("revision"),revision());assertEquals(before.get("entries"),entries.count());assertEquals(2000L,target().amountMinor());
  var sample=v.evidence().samples().stream().filter(VariableBillEstimates.Sample::eligible).findFirst().orElseThrow();
  var refund=payment(today,"1.00");refund.linkedEntryId=sample.entryId();refund.linkType="REFUND";entries.save(refund);
  var after=estimates.load(target);assertTrue(after.evidence().samples().stream().anyMatch(s->s.occurrenceId().equals(sample.occurrenceId())&&!s.eligible()&&s.exclusion().contains("refund")));
  assertThrows(IllegalArgumentException.class,()->estimates.preview(v.evidence().selection()));
  assertThrows(IllegalArgumentException.class,()->estimates.decide(new VariableBillEstimates.Save(request.revision(),request.operationId(),request.fingerprint(),"DISMISS",null,"Different payload",request.selection())));
 }
 @Test void deniedSourcesAndRolesHideHistoryAndRejectWrites(){
  seed("-9.00","-10.00","-11.00");var v=estimates.preview(selection());var request=request(v,"ACCEPT","10.00");var before=invariant();
  AccessContext.enter(new AccessContext.Actor("reader","reader",Set.of("READER"),0,false));
  assertThrows(RuntimeException.class,()->estimates.load(target));assertThrows(RuntimeException.class,()->estimates.decide(request));
  AccessContext.enter(new AccessContext.Actor("owner","owner",Set.of("READER"),0,true));assertThrows(RuntimeException.class,()->estimates.decide(request));
  AccessContext.enter(new AccessContext.Actor("owner","owner",Set.of("EDITOR","READER","ADMIN"),0,true));assertEquals(before,invariant());
 }
 @Test void skippedOrMatchedTargetsCannotBeOverwrittenAndInvalidAmountRollsBack(){
  seed("-9.00","-10.00","-11.00");var v=estimates.preview(selection());var before=invariant();
  assertThrows(IllegalArgumentException.class,()->estimates.decide(request(v,"ACCEPT","0.001")));assertEquals(before,invariant());
  bills.exception(new CommitmentService.ExceptionInput(revision(),id(),"Synthetic skip",target,null,null,true,null,"OVERRIDE",null));
  var skipped=estimates.preview(selection());before=invariant();assertThrows(IllegalArgumentException.class,()->estimates.decide(request(skipped,"ACCEPT","10.00")));assertEquals(before,invariant());
  match(target,payment(today,"-10.00"));var matched=estimates.preview(selection());before=invariant();assertThrows(IllegalArgumentException.class,()->estimates.decide(request(matched,"ACCEPT","10.00")));assertEquals(before,invariant());
 }
 @Test void encryptedRecoveryRetainsDecisionAndRejectsMalformedPayload(){
  seed("-9.00","-10.00","-11.00");estimates.decide(request(estimates.preview(selection()),"ACCEPT","10.00"));
  var history=estimates.load(target).history();var archive=backups.exportBackup("synthetic-estimate-recovery-password");
  var tables=new ArrayList<>(backups.counts().keySet());Collections.reverse(tables);tables.forEach(t->jdbc.update("DELETE FROM "+t));
  backups.restore(archive,"synthetic-estimate-recovery-password","RESTORE INTO EMPTY WORKSPACE");assertEquals(history,estimates.load(target).history());assertEquals(1000L,target().amountMinor());
  assertThrows(IllegalArgumentException.class,()->VariableBillEstimates.validateRecovery("{\"decisions\":[{}]}",json));
 }

 @Test void concurrentHttpDecisionsAcceptOnlyOnePreviewRevision()throws Exception{
  seed("-9.00","-10.00","-11.00");var v=estimates.preview(selection());var before=invariant();
  var login=mvc.perform(post("/api/workspace/unlock").header("Origin","http://127.0.0.1:5173").header("X-Workspace-Request","1").contentType("application/json").content("{\"password\":\"synthetic-bill-estimate-password\"}")).andExpect(status().isNoContent()).andReturn();
  var cookie=login.getResponse().getCookie("workspace_session");
  var first=request(v,"ACCEPT","10.00");var second=request(v,"ACCEPT","11.00");
  var latch=new java.util.concurrent.CountDownLatch(1);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
  try{
   java.util.function.Function<VariableBillEstimates.Save,java.util.concurrent.Callable<Integer>> call=input->()->{
    latch.await();return mvc.perform(post("/api/forecast/commitments/estimates/decision").cookie(cookie).header("Origin","http://127.0.0.1:5173").header("X-Workspace-Request","1").contentType("application/json").content(json.writeValueAsString(input))).andReturn().getResponse().getStatus();
   };
   var a=pool.submit(call.apply(first));var b=pool.submit(call.apply(second));latch.countDown();
   assertEquals(Set.of(200,400),Set.of(a.get(20,java.util.concurrent.TimeUnit.SECONDS),b.get(20,java.util.concurrent.TimeUnit.SECONDS)));
  }finally{pool.shutdownNow();}
  assertEquals(1,estimates.load(target).history().size());assertEquals(before.get("entries"),entries.count());assertEquals(before.get("cash"),ledger.position(today).cashMinor());assertEquals(before.get("revision")+1,revision());
 }


 @Test void cancellationKeepsAcceptedHistoryRecoveryAndVarianceReadable(){
  seed("-9.00","-10.00","-11.00");target=schedule+"/"+today.plusMonths(1);
  var v=estimates.preview(selection());var request=request(v,"ACCEPT","10.50");estimates.decide(request);
  var scheduleRevision=bills.get().state().schedules().getFirst().revision();
  bills.batch(new CommitmentService.Batch(revision(),id(),"Synthetic cancellation",List.of(new CommitmentService.Edit(schedule,scheduleRevision,today,true,null))));
  assertEquals(1,estimates.load(target).history().size());assertFalse(estimates.load(target).canAccept());assertEquals(1,estimates.decide(request).history().size());
  var cancelledPreview=estimates.preview(selection());var before=invariant();
  assertThrows(IllegalArgumentException.class,()->estimates.decide(request(cancelledPreview,"ACCEPT","11.00")));assertEquals(before,invariant());
  match(target,payment(today,"-11.25"));var history=estimates.load(target).history();
  assertEquals(1050L,history.getFirst().decision().acceptedMinor());assertEquals(1125L,history.getFirst().actualMinor());assertEquals(75L,history.getFirst().varianceMinor());
 }

 @Test void strictAuthenticatedApiRejectsWrongTypesAndUnknownFields()throws Exception{
  var result=mvc.perform(post("/api/workspace/unlock").header("Origin","http://127.0.0.1:5173").header("X-Workspace-Request","1").contentType("application/json").content("{\"password\":\"synthetic-bill-estimate-password\"}")).andExpect(status().isNoContent()).andReturn();
  Cookie cookie=result.getResponse().getCookie("workspace_session");
  mvc.perform(get("/api/forecast/commitments/estimates").param("id",target)).andExpect(status().isUnauthorized());
  mvc.perform(post("/api/forecast/commitments/estimates/preview").cookie(cookie).header("Origin","http://127.0.0.1:5173").header("X-Workspace-Request","1").contentType("application/json").content("{\"occurrenceId\":\""+target+"\",\"completeOccurrenceIds\":[],\"completePayments\":\"true\"}")).andExpect(status().isBadRequest());
  mvc.perform(post("/api/forecast/commitments/estimates/preview").cookie(cookie).header("Origin","http://127.0.0.1:5173").header("X-Workspace-Request","1").contentType("application/json").content("{\"occurrenceId\":\""+target+"\",\"completeOccurrenceIds\":[],\"completePayments\":false,\"unexpected\":1}")).andExpect(status().isBadRequest());
 }
}
