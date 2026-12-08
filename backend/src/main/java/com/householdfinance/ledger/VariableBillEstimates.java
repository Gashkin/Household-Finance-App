package com.householdfinance.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Local, explainable suggestions. Only an explicit decision can change a future amount. */
@Service
public class VariableBillEstimates {
  public record Selection(String occurrenceId,List<String> completeOccurrenceIds,boolean completePayments) {}
  public record Sample(String occurrenceId,String entryId,LocalDate period,LocalDate paidOn,long amountMinor,
      boolean eligible,String exclusion) {}
  public record Evidence(Selection selection,long commitmentRevision,long accountRevision,LocalDate regimeFrom,
      LocalDate asOf,int scheduledPeriods,List<Sample> samples,Long suggestedMinor,Long minimumMinor,
      Long maximumMinor,String status,String method,List<String> warnings) {}
  public record Decision(String id,Instant recordedAt,String action,String reason,Evidence evidence,
      long previousMinor,LocalDate dueDate,Long acceptedMinor,String requestHash) {}
  public record Result(Decision decision,Long actualMinor,Long varianceMinor) {}
  public record View(String fingerprint,long revision,long currentMinor,LocalDate dueDate,Evidence evidence,
      List<Result> history) {}
  public record Save(Long revision,String operationId,String fingerprint,String action,String amountEuro,
      String reason,Selection selection) {}
  public record Saved(List<Decision> decisions) {}
  private final CommitmentService commitments;
  private final LedgerReviewRepository records;
  private final LedgerAccountRepository accounts;
  private final LedgerEntryRepository entries;
  private final LedgerAuditRepository audits;
  private final LedgerService ledger;
  private final ObjectMapper json;
  public VariableBillEstimates(CommitmentService commitments,LedgerReviewRepository records,
      LedgerAccountRepository accounts,LedgerEntryRepository entries,LedgerAuditRepository audits,
      LedgerService ledger,ObjectMapper json) {
    this.commitments=commitments;this.records=records;this.accounts=accounts;this.entries=entries;
    this.audits=audits;this.ledger=ledger;this.json=json;
  }
  private static void require(boolean valid,String message){if(!valid)throw new IllegalArgumentException(message);}
  private LocalDate today(){return LocalDate.now(ZoneId.of("Europe/Dublin"));}
  private String encode(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("Cannot encode bill estimate",e);}}
  private String hash(Object value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(value).getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
  private String recordId(){return UUID.nameUUIDFromBytes((AccessContext.userId()+":bill-estimates").getBytes(StandardCharsets.UTF_8)).toString();}
  private Saved read(){
    AccessContext.requireRead();var record=records.findById(recordId()).orElse(null);
    if(record==null)return new Saved(List.of());
    require(AccessContext.owns(record.ownerId)&&"BILL_ESTIMATES".equals(record.kind),"Unavailable bill estimates");
    try {var saved=json.readValue(record.payload,Saved.class);validate(saved);return saved;}
    catch(Exception e){throw new IllegalArgumentException("Invalid bill estimates; restore a verified backup");}
  }
  private static void validate(Saved saved){
    require(saved!=null&&saved.decisions()!=null&&saved.decisions().size()<=100,"Invalid estimate history");
    var ids=new HashSet<String>();
    for(var d:saved.decisions()){
      require(d!=null&&d.id()!=null&&UUID.fromString(d.id()).toString().equals(d.id())&&ids.add(d.id()),"Invalid estimate identity");
      require(d.evidence()!=null&&d.evidence().selection()!=null&&d.evidence().samples()!=null&&d.evidence().warnings()!=null
          &&d.evidence().selection().completeOccurrenceIds()!=null&&d.evidence().samples().size()<=1000
          &&d.recordedAt()!=null&&d.dueDate()!=null&&d.previousMinor()>0&&d.reason()!=null&&!d.reason().isBlank()
          &&d.requestHash()!=null&&d.requestHash().matches("[0-9a-f]{64}"),"Invalid estimate evidence");
      require(Set.of("ACCEPT","DISMISS").contains(d.action())&&("ACCEPT".equals(d.action())
          ?d.acceptedMinor()!=null&&d.acceptedMinor()>0&&d.acceptedMinor()<=1_000_000_000_000L:d.acceptedMinor()==null),"Invalid estimate decision");
    }
  }
  /** Payload validation is also used before committing a restored archive. */
  public static void validateRecovery(String payload,ObjectMapper json){
    try {validate(json.readValue(payload,Saved.class));}catch(Exception e){throw new IllegalArgumentException("Invalid bill estimate recovery payload");}
  }
  @Transactional(readOnly=true) public View load(String occurrenceId){return preview(new Selection(occurrenceId,List.of(),false));}
  @Transactional(readOnly=true) public View preview(Selection selection){return compute(selection,read());}
  private View compute(Selection selection,Saved saved){
    require(selection!=null&&selection.occurrenceId()!=null&&selection.completeOccurrenceIds()!=null
        &&selection.completeOccurrenceIds().size()<=12&&selection.completeOccurrenceIds().stream().allMatch(Objects::nonNull)
        &&new HashSet<>(selection.completeOccurrenceIds()).size()==selection.completeOccurrenceIds().size(),"Select at most twelve distinct complete bills");
    var basis=commitments.estimateBasis(selection.occurrenceId());var target=basis.occurrence();var rule=basis.rule();
    require("EXPENSE".equals(rule.direction())&&"ESTIMATED".equals(rule.amountType())&&!"ONCE".equals(rule.frequency()),"Choose a recurring estimated expense");
    var account=accounts.findById(rule.accountId()).filter(a->AccessContext.owns(a.ownerId)).orElseThrow(()->new IllegalArgumentException("Source account is unavailable"));
    LocalDate now=today(),from=now.minusYears(1);var samples=new ArrayList<Sample>();int periods=0;
    var allEntries=entries.findByAccountIdOrderByDateAscReferenceAsc(account.id);
    var rows=commitments.upcoming(from,now).stream().filter(o->o.scheduleId().equals(target.scheduleId())
        &&!o.nominalDate().isBefore(basis.regimeFrom())&&o.nominalDate().isBefore(target.nominalDate())).toList();
    for(var o:rows){
      periods++;String exclusion=null;
      var frozen=basis.state().exceptions().stream().filter(e->e.id().equals(o.id())).findFirst().orElse(null);
      if(frozen!=null&&frozen.frozenRule()!=null&&!frozen.frozenRule().equals(rule))exclusion="Different bill terms or cadence";
      else if(!"MATCHED".equals(o.state()))exclusion="No unchanged reviewed full payment match (missing, skipped, pending or changed)";
      else if(allEntries.stream().anyMatch(e->Objects.equals(e.linkedEntryId,o.entryId())&&!"VOID".equals(e.status)))exclusion="Linked refund or reversal: review a manual amount";
      samples.add(new Sample(o.id(),o.entryId(),o.nominalDate(),o.date(),o.actualMinor()==null?0:o.actualMinor(),exclusion==null,exclusion));
    }
    var selected=samples.stream().filter(s->selection.completeOccurrenceIds().contains(s.occurrenceId())).toList();
    require(selected.size()==selection.completeOccurrenceIds().size()&&selected.stream().allMatch(Sample::eligible),"Selected bill evidence is unavailable or changed; refresh the history");
    var warnings=new ArrayList<String>();
    warnings.add("Coverage counts matched scheduled periods, not statement coverage. Missing or skipped periods are not zero usage.");
    warnings.add("Select only complete comparable bills. Partial payments and unlinked credits cannot be inferred; use the manual amount if uncertain.");
    warnings.add("Amount is uncertain; the existing scheduled due date is unchanged. No seasonal or tariff prediction is made.");
    if(samples.stream().anyMatch(s->!s.eligible()))warnings.add("Some periods are excluded. Inspect their reasons before choosing evidence.");
    int interval=switch(rule.frequency()){case "WEEKLY"->7;case "FORTNIGHTLY"->14;default->31;};
    if(target.date().isAfter(now.plusDays(interval)))warnings.add("Distant future bill: historical prices or usage may not apply. Review nearer the due date.");
    if(!basis.regimeFrom().equals(basis.state().schedules().stream().filter(s->s.id().equals(target.scheduleId())).findFirst().orElseThrow().versions().getFirst().from()))warnings.add("Changed terms/cadence: only payments in the target rule regime are comparable.");
    Long suggestion=null,min=null,max=null;String status="UNAVAILABLE";
    if(!selection.completePayments())warnings.add("Confirm the selected payments represent complete comparable bills.");
    else if(selected.size()<3)warnings.add("At least three complete comparable payments are required; keep or edit the manual estimate.");
    else if(selected.stream().map(Sample::period).max(LocalDate::compareTo).orElseThrow().isBefore(now.minusDays(Math.max(90,interval*3))))warnings.add("Selected history is stale for this cadence; use a manual amount.");
    else {
      var amounts=selected.stream().map(Sample::amountMinor).sorted().toList();int n=amounts.size();
      suggestion=n%2==1?amounts.get(n/2):Math.addExact(Math.addExact(amounts.get(n/2-1),amounts.get(n/2)),1)/2;
      min=amounts.getFirst();max=amounts.getLast();status="AVAILABLE";
      if(max>suggestion*2||min*2<suggestion)warnings.add("Wide range/outlier present. The median retains every selected sample; inspect the range and edit if needed.");
    }
    var evidence=new Evidence(selection,basis.state().revision(),account.revision,basis.regimeFrom(),now,periods,
        List.copyOf(samples),suggestion,min,max,status,"Median of selected full payments; even medians rounded half-up to one cent",List.copyOf(warnings));
    var history=new ArrayList<Result>();
    for(var d:saved.decisions())if(d.evidence().selection().occurrenceId().equals(target.id())){
      Long actual="MATCHED".equals(target.state())?target.actualMinor():null;
      history.add(new Result(d,actual,actual!=null&&d.acceptedMinor()!=null?Math.subtractExact(actual,d.acceptedMinor()):null));
    }
    return new View(hash(List.of(evidence,target,saved)),saved.decisions().size(),target.amountMinor(),target.date(),evidence,List.copyOf(history));
  }
  @Transactional public View decide(Save input){
    AccessContext.requireEdit();require(input!=null&&input.selection()!=null,"Estimate decision required");
    var basis=commitments.estimateBasis(input.selection().occurrenceId());
    ledger.lockAccountReferences(List.of(basis.rule().accountId()));
    String id;try{id=UUID.fromString(input.operationId()).toString();}catch(Exception e){throw new IllegalArgumentException("Stable operation ID required");}
    var saved=read();var previous=saved.decisions().stream().filter(d->d.id().equals(id)).findFirst().orElse(null);
    if(previous!=null){require(previous.requestHash().equals(hash(input)),"Operation ID already used with different input");return compute(new Selection(input.selection().occurrenceId(),List.of(),false),saved);}
    require(input.revision()!=null&&input.revision()==saved.decisions().size()&&saved.decisions().size()<100,"Estimate history changed or capacity reached; refresh");
    var view=compute(input.selection(),saved);
    require(Objects.equals(input.fingerprint(),view.fingerprint()),"Bill, evidence or date changed; refresh and review again");
    require(Set.of("ACCEPT","DISMISS").contains(Objects.toString(input.action(),"")),"Choose accept or dismiss");
    require(input.reason()!=null&&!input.reason().isBlank()&&input.reason().strip().length()<=200,"Enter a decision reason up to 200 characters");
    Long amount=null;
    if("ACCEPT".equals(input.action())){
      require("AVAILABLE".equals(view.evidence().status()),"No reliable estimate is available; keep or edit the manual amount");
      amount=LedgerService.money(input.amountEuro());require(amount>0&&amount<=1_000_000_000_000L,"Choose a positive planning amount within the limit");
      var target=basis.occurrence();
      require(!target.date().isBefore(today())&&!target.date().isAfter(today().plusMonths(12))&&"UPCOMING".equals(target.state()),"Choose an unmatched, unskipped future occurrence within twelve months");
      var old=basis.state().exceptions().stream().filter(e->e.id().equals(target.id())).findFirst().orElse(null);
      commitments.exception(new CommitmentService.ExceptionInput(basis.state().revision(),id,input.reason(),target.id(),old==null?null:old.date(),input.amountEuro(),false,null,"OVERRIDE",null));
    }else require(input.amountEuro()==null,"Dismiss does not change the amount");
    var decision=new Decision(id,Instant.now(),input.action(),input.reason().strip(),view.evidence(),view.currentMinor(),view.dueDate(),amount,hash(input));
    var list=new ArrayList<>(saved.decisions());list.add(decision);var next=new Saved(List.copyOf(list));
    var record=records.findById(recordId()).orElseGet(LedgerReviewRecord::new);record.id=recordId();record.ownerId=AccessContext.userId();record.kind="BILL_ESTIMATES";record.revision=list.size();record.payload=encode(next);records.save(record);
    var audit=new LedgerAudit();audit.id=UUID.randomUUID().toString();audit.accountId=AccessContext.publicationId();audit.action="BILL_ESTIMATE";audit.source=decision.reason();audit.recordedAt=decision.recordedAt();audit.beforeJson=encode(saved);audit.afterJson=encode(next);audits.save(audit);
    return compute(new Selection(input.selection().occurrenceId(),List.of(),false),next);
  }
}
