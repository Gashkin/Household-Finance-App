package com.householdfinance.workspace;
import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.*;
import com.householdfinance.ledger.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.extension.ExtendWith(OwnerFixture.class)
class VariableBillEstimateRecoveryTest {
 @TempDir Path directory;
 ConfigurableApplicationContext start(String name){return new SpringApplicationBuilder(HouseholdFinanceApplication.class).web(WebApplicationType.NONE).run("--spring.datasource.url=jdbc:h2:file:"+directory.resolve(name)+";DB_CLOSE_ON_EXIT=FALSE","--workspace.password=synthetic-estimate-recovery-password","--spring.main.banner-mode=off","--logging.level.root=ERROR");}
 @Test void acceptedSnapshotAndAmountSurviveFileRestartEncryptedRestoreAndAnotherRestart()throws Exception{
  byte[] archive;List<VariableBillEstimates.Result> history;String target;var today=LocalDate.now(ZoneId.of("Europe/Dublin"));
  try(var app=start("source")){
   app.getBean(AccessService.class).ensureOwner();var bills=app.getBean(CommitmentService.class);var ledger=app.getBean(LedgerService.class);var review=app.getBean(ActivityReviewService.class);var estimates=app.getBean(VariableBillEstimates.class);
   String account=ledger.create(new LedgerService.AccountInput("Synthetic durable cash","CASH",today.minusDays(100),"1000.00","Synthetic")).id();
   String category=review.category(null,new ActivityReviewService.CategoryInput(null,"Synthetic utilities",null,false,"0.00",null,"Synthetic")).id();
   String schedule=UUID.randomUUID().toString();target=schedule+"/"+today;
   var rule=new CommitmentService.Rule("Synthetic weekly bill",account,category,"EXPENSE","EXPECTED","ESTIMATED","20.00","WEEKLY",today.minusDays(21),null,null,0,null);
   bills.batch(new CommitmentService.Batch(0L,UUID.randomUUID().toString(),"Synthetic schedule",List.of(new CommitmentService.Edit(schedule,0L,today.minusDays(21),false,rule))));
   long accountRevision=0;
   for(int n=3;n>=1;n--){
    var day=today.minusDays(n*7);var ref=UUID.randomUUID().toString();
    ledger.manual(account,new LedgerService.Manual(accountRevision++,new LedgerService.Row(ref,day,"Synthetic complete bill","-10.00","BOOKED","ACTIVITY"),"Synthetic",true));
    var entry=ledger.activity(account).stream().filter(e->e.reference.equals(ref)).findFirst().orElseThrow();
    review.classify(entry.id,new ActivityReviewService.Classification(accountRevision++,category,"CONFIRMED","Synthetic complete bill",false));
    bills.exception(new CommitmentService.ExceptionInput(bills.get().state().revision(),UUID.randomUUID().toString(),"Synthetic match",schedule+"/"+day,null,null,false,entry.id,"MATCH",accountRevision));
   }
   var selected=estimates.load(target).evidence().samples().stream().filter(VariableBillEstimates.Sample::eligible).map(VariableBillEstimates.Sample::occurrenceId).toList();
   var v=estimates.preview(new VariableBillEstimates.Selection(target,selected,true));
   estimates.decide(new VariableBillEstimates.Save(v.revision(),UUID.randomUUID().toString(),v.fingerprint(),"ACCEPT","10.50","Synthetic accepted estimate",v.evidence().selection()));
   history=estimates.load(target).history();archive=app.getBean(WorkspaceBackupService.class).exportBackup("synthetic-estimate-archive-passphrase");
  }
  // A real encrypted envelope with malformed nested evidence must fail before insertion.
  try(var app=start("rejected")){
   app.getBean(AccessService.class).ensureOwner();
   var json=app.getBean(com.fasterxml.jackson.databind.ObjectMapper.class);
   for(boolean missingIdentity:List.of(true,false)){
   var manifest=json.readTree(BackupCrypto.decrypt(archive,"synthetic-estimate-archive-passphrase"));
   var table=manifest.at("/tables/LEDGER_REVIEW_RECORDS");
   int payload=-1,kind=-1;
   for(int i=0;i<table.get("columns").size();i++){
    if(table.get("columns").get(i).asText().equals("PAYLOAD"))payload=i;
    if(table.get("columns").get(i).asText().equals("KIND"))kind=i;
   }
   boolean changed=false;
   for(var row:table.get("rows"))if(row.get(kind).asText().equals("BILL_ESTIMATES")){
    var evidence=json.readTree(row.get(payload).asText());
    if(missingIdentity)((com.fasterxml.jackson.databind.node.ObjectNode)evidence.at("/decisions/0/evidence/selection")).putNull("occurrenceId");
    else ((com.fasterxml.jackson.databind.node.ArrayNode)evidence.at("/decisions/0/evidence/samples")).set(0,com.fasterxml.jackson.databind.node.NullNode.getInstance());
    ((com.fasterxml.jackson.databind.node.ArrayNode)row).set(payload,new com.fasterxml.jackson.databind.node.TextNode(json.writeValueAsString(evidence)));changed=true;
   }
   assertTrue(changed);var malformed=BackupCrypto.encrypt(json.writeValueAsBytes(manifest),"synthetic-estimate-archive-passphrase");
   var backups=app.getBean(WorkspaceBackupService.class);var before=backups.counts();
   assertThrows(IllegalArgumentException.class,()->backups.restore(malformed,"synthetic-estimate-archive-passphrase","RESTORE INTO EMPTY WORKSPACE"));
   assertEquals(before,backups.counts());
   }
  }
  try(var app=start("source")){assertSaved(app,target,history,today);}
  try(var app=start("restored")){
   app.getBean(AccessService.class).ensureOwner();
   app.getBean(WorkspaceBackupService.class).restore(archive,"synthetic-estimate-archive-passphrase","RESTORE INTO EMPTY WORKSPACE");
   assertSaved(app,target,history,today);
  }
  try(var app=start("restored")){assertSaved(app,target,history,today);}
 }
 void assertSaved(ConfigurableApplicationContext app,String target,List<VariableBillEstimates.Result> history,LocalDate today){
  var view=app.getBean(VariableBillEstimates.class).load(target);assertEquals(history,view.history());assertEquals(1050L,view.currentMinor());
  assertEquals(today,view.dueDate());assertEquals(3,app.getBean(LedgerEntryRepository.class).count());
 }
}
