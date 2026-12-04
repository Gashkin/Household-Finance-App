package com.householdfinance.contracts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import com.householdfinance.ledger.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static com.householdfinance.contracts.ContractReview.*;

/** Inputs are durable; totals and review tokens are always recomputed under current access. */
@Service
public class SubscriptionAnalysis {
  public record Input(LocalDate from, LocalDate to, List<String> transactionIds, Integer uses,
      String usageNote, LocalDate horizonStart, LocalDate horizonEnd, LocalDate changeDate,
      Price alternative, Frequency alternativeFrequency, Price fee, String assumption) {}
  record Request(Long revision, Input input) {}
  record Reviewed(Long revision, Input input, String fingerprint, Decision decision, String choice, String evidence) {}
  record Row(String id, String accountId, String account, LocalDate date, String description, String spend) {}
  record Total(String amount, String currency) {}
  record Scenario(String choice, Total cost, Total estimatedSaving, String reason) {}
  record History(String termId, LocalDate recordedOn, Terms terms) {}
  record View(long revision, Input input, List<Row> eligible, Integer selectedCount, Integer charges,
      Integer refunds, Total actual, Total perUse, Total annualRunRate, List<Scenario> scenarios,
      List<History> history, List<String> warnings, String fingerprint) {}
  private final ContractStore store;
  private final ContractAlerts clock;
  private final LedgerAccountRepository accounts;
  private final LedgerEntryRepository entries;
  private final ContractsService lifecycle;
  private final ObjectMapper json;

  SubscriptionAnalysis(ContractStore store, ContractAlerts clock, LedgerAccountRepository accounts,
      LedgerEntryRepository entries, ContractsService lifecycle, ObjectMapper json) {
    this.store=store; this.clock=clock; this.accounts=accounts; this.entries=entries;
    this.lifecycle=lifecycle; this.json=json;
  }

  @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.SERIALIZABLE)
  public View load(String id) {
    var saved=subscription(id);
    return compute(saved, AccessContext.owns(saved.owner()) ? saved.record().analysis() : null);
  }

  @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.SERIALIZABLE)
  public View export(String id) {
    var v=load(id);
    var selected=v.input()==null ? List.<Row>of() : v.eligible().stream()
        .filter(row -> v.input().transactionIds().contains(row.id())).toList();
    return new View(v.revision(),v.input(),selected,v.selectedCount(),v.charges(),v.refunds(),v.actual(),
        v.perUse(),v.annualRunRate(),v.scenarios(),v.history(),v.warnings(),v.fingerprint());
  }

  @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.SERIALIZABLE)
  public View preview(String id, Request request) {
    var saved=owned(id, request.revision(), false);
    require(request.input()!=null && request.input().horizonStart()!=null && !request.input().horizonStart().isBefore(clock.today()),"Comparison horizon must start today or later");
    return compute(saved, validate(request.input()));
  }

  @Transactional
  public View save(String id, Request request) {
    var saved=owned(id, request.revision(), true);
    var input=validate(request.input());
    var view=compute(saved,input);
    require(view.warnings().stream().noneMatch(w -> w.startsWith("Selected evidence changed")),
        "Selected evidence changed. Reload and select accessible confirmed activity.");
    var old=saved.record();
    store.replace(saved,saved.shared(),new ContractReview.Record(old.name(),old.kind(),old.assessment(),old.terms(),input));
    return compute(subscription(id),input);
  }

  @Transactional(isolation=org.springframework.transaction.annotation.Isolation.SERIALIZABLE)
  public ContractsService.Detail decide(String id, Reviewed request) {
    var saved=owned(id,request.revision(),true);
    var input=validate(request.input());
    require(!input.horizonStart().isBefore(clock.today()),"Comparison is dated. Choose a current horizon.");
    var view=compute(saved,input);
    if(!Objects.equals(view.fingerprint(),request.fingerprint()))
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Analysis sources changed. Recalculate before saving a decision.");
    require(request.decision()!=null && Set.of("KEEP","DOWNGRADE","CANCEL").contains(Objects.toString(request.choice(),"")),
        "Choose a comparison and an explicit lifecycle decision");
    require(view.warnings().stream().noneMatch(w -> w.startsWith("Selected evidence changed")),"Selected evidence changed. Recalculate.");
    var scenario=view.scenarios().stream().filter(s -> s.choice().equals(request.choice())).findFirst().orElseThrow();
    var estimatedCost=scenario.cost()==null ? "unavailable" : scenario.cost().amount()+" "+scenario.cost().currency();
    var evidence="Cost comparison "+request.choice()+"; "+input.horizonStart()+" to "+input.horizonEnd()
        +"; estimated cost "+estimatedCost+"; not provider confirmation. Assumptions: "
        +Objects.toString(input.assumption(),"none")+". "+Objects.toString(text(request.evidence(),250),"");
    var comparison=new Comparison(request.choice(),input.horizonStart(),input.horizonEnd(),input.changeDate(),
        input.alternative(),input.alternativeFrequency(),input.fee(),input.assumption(),saved.record().terms().stream()
            .map(term -> new ComparisonBasis(term.id(),term.terms().withReferences(null),term.confirmation())).toList());
    return lifecycle.decideCompared(id,saved.record().latest().id(),new ContractsService.DecisionInput(
        saved.revision(),request.decision(),clock.today(),evidence),comparison);
  }

  private ContractStore.Saved subscription(String id) {
    var saved=ContractsService.visible(store,id);
    require(saved.record().kind()==Kind.SUBSCRIPTION,"Cost and value analysis requires a subscription");
    return saved;
  }
  private ContractStore.Saved owned(String id, Long revision, boolean edit) {
    if(edit) AccessContext.requireEdit(); else AccessContext.requireRead();
    var saved=subscription(id);
    if(!AccessContext.owns(saved.owner())) AccessService.forbidden();
    if(revision==null || revision!=saved.revision())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Contract changed. Reload before analysing.");
    return saved;
  }

  public static Input validate(Input i) {
    require(i!=null,"Choose analysis dates");
    period(i.from(),i.to()); period(i.horizonStart(),i.horizonEnd()); date(i.changeDate());
    require(i.transactionIds()!=null && i.transactionIds().size()<=500,"Select at most 500 activity rows");
    require(new HashSet<>(i.transactionIds()).size()==i.transactionIds().size(),"Duplicate selected activity");
    i.transactionIds().forEach(ContractReview::uuid);
    require(i.uses()==null || i.uses()>=0 && i.uses()<=1_000_000,"Reported uses must be a whole non-negative count");
    require(i.changeDate()==null || !i.changeDate().isBefore(i.horizonStart()) && !i.changeDate().isAfter(i.horizonEnd()),
        "Change date must be within the comparison horizon");
    validPrice(i.alternative()); validPrice(i.fee());
    require(i.alternative()==null || i.alternativeFrequency()!=null,"Choose the alternative frequency");
    return new Input(i.from(),i.to(),List.copyOf(i.transactionIds()),i.uses(),text(i.usageNote(),500),
        i.horizonStart(),i.horizonEnd(),i.changeDate(),i.alternative(),i.alternativeFrequency(),i.fee(),text(i.assumption(),400));
  }
  private static void period(LocalDate from,LocalDate to) {
    date(from); date(to);
    require(from!=null && to!=null && !to.isBefore(from) && ChronoUnit.DAYS.between(from,to)<=365,
        "Choose an ordered period of at most 366 days");
  }
  private static void validPrice(Price p) {
    if(p==null)return;
    Currency c;
    try{c=Currency.getInstance(Objects.toString(p.currency(),""));}catch(Exception e){throw new IllegalArgumentException("Choose a valid currency");}
    require(p.amount()!=null && p.amount().matches("[0-9]{1,9}([.][0-9]{1,4})?")
        && new BigDecimal(p.amount()).scale()<=c.getDefaultFractionDigits(),"Invalid price precision or amount");
    date(p.effectiveFrom());
  }

  private View compute(ContractStore.Saved saved,Input input) {
    boolean owner=AccessContext.owns(saved.owner());
    var record=saved.record(); var today=clock.today();
    var term=record.asOf(today);
    var warnings=new ArrayList<String>();
    warnings.add("Recorded spend covers only explicitly selected confirmed activity; missing history is not zero spend. Ledger amounts are EUR; no currency conversion.");
    var history=new ArrayList<History>();
    for(var t:record.terms()) {
      for(var r:t.revisions()) history.add(new History(t.id(),r.recordedOn(),r.previous().withReferences(null)));
      history.add(new History(t.id(),null,t.terms().withReferences(null)));
    }
    var runRate=record.status(today)==Status.ACTIVE ? annual(term.terms(),today) : null;
    if(input==null || !owner) return new View(saved.revision(),null,List.of(),null,null,null,null,null,runRate,
        List.of(),List.copyOf(history),List.of("Private charge evidence and dated usage are available only to the subscription owner."),null);
    input=validate(input);
    require(!input.to().isAfter(today),"Actual-spend period cannot end in the future");
    if(input.horizonStart().isBefore(today)) warnings.add("Saved comparison horizon is dated. Select today or later and recalculate before recording a decision.");
    var accountMap=new HashMap<String,LedgerAccount>();
    for(var a:accounts.findAll()) if(AccessContext.owns(a.ownerId)) accountMap.put(a.id,a);
    var eligible=new ArrayList<Row>();
    var sourceRows=new HashMap<String,LedgerEntry>();
    for(var a:accountMap.values()) for(var e:entries.findByAccountIdOrderByDateAscReferenceAsc(a.id)) {
      if(eligible(e,input)) {
        sourceRows.put(e.id,e);
        eligible.add(new Row(e.id,a.id,a.name,e.date,e.description,BigDecimal.valueOf(e.amountMinor,2).negate().toPlainString()));
      }
    }
    eligible.sort(Comparator.comparing(Row::date).thenComparing(Row::id));
    var selected=new ArrayList<Row>(); int debits=0,refunds=0; BigDecimal actual=BigDecimal.ZERO;
    boolean complete=!input.transactionIds().isEmpty();
    var fingerprints=new ArrayList<String>();
    for(var id:input.transactionIds()) {
      var row=eligible.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
      if(row==null){complete=false; fingerprints.add(id+":unavailable"); continue;}
      selected.add(row); actual=actual.add(new BigDecimal(row.spend()));
      if(new BigDecimal(row.spend()).signum()<0)refunds++;else debits++;
      var e=sourceRows.get(id); var a=accountMap.get(e.accountId);
      fingerprints.add(row+"|"+e.source+"|"+e.reference+"|"+a.revision+"|"+a.ownerId);
    }
    if(selected.size()!=input.transactionIds().size()) warnings.add("Selected evidence changed or is inaccessible. Actual spend and cost per use are unavailable; reselect evidence.");
    if(input.transactionIds().isEmpty())warnings.add("No charge evidence selected. Actual spend is unavailable.");
    var actualTotal=complete ? new Total(actual.toPlainString(),"EUR") : null;
    var perUse=complete && input.uses()!=null && input.uses()>0
        ? new Total(actual.divide(BigDecimal.valueOf(input.uses()),2,RoundingMode.HALF_UP).toPlainString(),"EUR") : null;
    if(input.uses()!=null && input.uses()==0)warnings.add("Zero reported uses: recorded spend per reported use is undefined.");
    var scenarios=scenarios(record,input,today);
    var token=digest(saved.revision()+"|"+AccessContext.actor()+"|"+today+"|"+encode(input)+"|"+fingerprints);
    return new View(saved.revision(),input,List.copyOf(eligible),input.transactionIds().size(),debits,refunds,
        actualTotal,perUse,runRate,scenarios,List.copyOf(history),List.copyOf(warnings),token);
  }
  private static boolean eligible(LedgerEntry e,Input i) {
    return e.date!=null && !e.date.isBefore(i.from()) && !e.date.isAfter(i.to()) && "BOOKED".equals(e.status)
        && "CONFIRMED".equals(e.reviewState) && "ACTIVITY".equals(e.kind) && e.linkType==null && e.amountMinor!=0;
  }

  static Total annual(Terms t,LocalDate day) {
    if(t.type()==TermType.FIXED && t.termEnd().certainty()!=Certainty.UNKNOWN && day.isAfter(t.termEnd().date()))return null;
    var p=priceOn(t,day); if(p==null || t.frequency()==null)return null;
    int multiplier=switch(t.frequency()){case WEEKLY->52;case MONTHLY->12;case QUARTERLY->4;case YEARLY->1;case ONE_OFF->0;};
    return multiplier==0 ? null : new Total(new BigDecimal(p.amount()).multiply(BigDecimal.valueOf(multiplier)).toPlainString(),p.currency());
  }
  static Price priceOn(Terms t,LocalDate day) {
    if(day.isBefore(t.start()))return null;
    var promo=t.promotionalPrice(); var standard=t.standardPrice();
    LocalDate standardFrom=standard==null ? null : standard.effectiveFrom();
    if(t.priceChange().certainty()!=Certainty.UNKNOWN && !day.isBefore(t.priceChange().date())
        && (standardFrom==null || standardFrom.isBefore(t.priceChange().date()) || day.isBefore(standardFrom))) return null;
    if(promo!=null && standardFrom==null && t.promotion().certainty()==Certainty.VERIFIED)
      standardFrom=t.promotion().date().plusDays(1);
    if(promo!=null && promo.effectiveFrom()!=null && standardFrom!=null && !promo.effectiveFrom().isBefore(standardFrom))return null;
    if(promo!=null && t.promotion().certainty()!=Certainty.UNKNOWN && standardFrom!=null) {
      var promoEnd=t.promotion().date();
      if(day.isAfter(promoEnd) && day.isBefore(standardFrom))return null;
      if(!day.isBefore(standardFrom) && !day.isAfter(promoEnd))return null;
    }
    if(standard!=null && standardFrom!=null && !day.isBefore(standardFrom))return standard;
    if(promo!=null) {
      if(promo.effectiveFrom()==null || day.isBefore(promo.effectiveFrom()) || standardFrom==null)return null;
      return day.isBefore(standardFrom) ? promo : null;
    }
    if(t.priceChange().certainty()!=Certainty.UNKNOWN && !day.isBefore(t.priceChange().date()) && standardFrom==null)return null;
    return standard!=null && standardFrom!=null && !day.isBefore(standardFrom) ? standard : null;
  }
  static List<LocalDate> occurrences(LocalDate anchor,Frequency frequency,LocalDate from,LocalDate to) {
    require(anchor!=null && frequency!=null,"A next-charge date and frequency are required");
    var dates=new ArrayList<LocalDate>();
    long start=switch(frequency) {
      case WEEKLY -> Math.max(0,ChronoUnit.DAYS.between(anchor,from)/7-1);
      case MONTHLY -> Math.max(0,ChronoUnit.MONTHS.between(anchor,from)-1);
      case QUARTERLY -> Math.max(0,ChronoUnit.MONTHS.between(anchor,from)/3-1);
      case YEARLY -> Math.max(0,ChronoUnit.YEARS.between(anchor,from)-1);
      case ONE_OFF -> 0;
    };
    for(long n=start;n<start+400;n++) {
      LocalDate d;
      try{d=switch(frequency){case WEEKLY->anchor.plusWeeks(n);case MONTHLY->anchor.plusMonths(n);case QUARTERLY->anchor.plusMonths(n*3);case YEARLY->anchor.plusYears(n);case ONE_OFF->anchor;};}
      catch(java.time.DateTimeException e){break;}
      if(d.isAfter(to))break;
      if(!d.isBefore(from))dates.add(d);
      if(frequency==Frequency.ONE_OFF)break;
    }
    return List.copyOf(dates);
  }
  private record Charge(LocalDate day,Price price) {}
  private static List<Charge> scheduled(ContractReview.Record record,LocalDate from,LocalDate to) {
    var result=new ArrayList<Charge>();
    for(int index=0;index<record.terms().size();index++) {
      var t=record.terms().get(index);
      var terms=t.terms();
      var end=to;
      if(index+1<record.terms().size()) {
        var nextStart=record.terms().get(index+1).terms().start();
        if(!nextStart.isAfter(end))end=nextStart.minusDays(1);
      }
      if(t.confirmation()!=null && t.confirmation().outcome()==Outcome.CANCELLED && !t.confirmation().effective().isAfter(end))end=t.confirmation().effective().minusDays(1);
      var begin=from.isAfter(terms.start()) ? from : terms.start();
      if(end.isBefore(begin))continue;
      require(terms.type()!=TermType.FIXED || terms.termEnd().certainty()==Certainty.UNKNOWN
          || !end.isAfter(terms.termEnd().date()),"Forecast extends beyond a fixed term; replacement price and term coverage are unknown");
      require(terms.nextCharge().certainty()!=Certainty.UNKNOWN && terms.nextCharge().date()!=null && !terms.nextCharge().date().isBefore(terms.start()),"Next-charge date is missing or precedes the term");
      for(var date:occurrences(terms.nextCharge().date(),terms.frequency(),begin,end)) {
        var p=priceOn(terms,date); require(p!=null,"Price or promotional coverage is unknown for a scheduled charge");
        result.add(new Charge(date,p));
      }
    }
    return result;
  }
  private static Total sum(List<Charge> charges,String emptyCurrency) {
    var currencies=new HashSet<String>(); BigDecimal amount=BigDecimal.ZERO;
    for(var c:charges){currencies.add(c.price().currency());amount=amount.add(new BigDecimal(c.price().amount()));}
    require(currencies.size()<=1,"Mixed-currency forecast: no conversion is supported");
    var currency=currencies.isEmpty() ? emptyCurrency : currencies.iterator().next();
    require(currency!=null,"Currency is unknown");
    return new Total(amount.toPlainString(),currency);
  }
  static List<Scenario> scenarios(ContractReview.Record record,Input i,LocalDate today) {
    List<Charge> charges;
    Total keep;
    try {
      charges=scheduled(record,i.horizonStart(),i.horizonEnd());
      var current=record.asOf(i.horizonStart()).terms(); var p=priceOn(current,i.horizonStart());
      keep=sum(charges,p==null?null:p.currency());
    }catch(IllegalArgumentException e){return List.of(new Scenario("KEEP",null,null,e.getMessage()),new Scenario("DOWNGRADE",null,null,e.getMessage()),new Scenario("CANCEL",null,null,e.getMessage()));}
    var result=new ArrayList<Scenario>(); result.add(new Scenario("KEEP",keep,new Total("0",keep.currency()),"Estimated scheduled charges; annualised run-rate is a different measure."));
    for(var choice:List.of("DOWNGRADE","CANCEL")) {
      try {
        require(i.changeDate()!=null,"Choose an assumed effective change date");
        require(i.assumption()!=null && !i.assumption().isBlank(),"Describe the scenario assumptions and their source");
        var notice=record.asOf(i.changeDate()).terms().notice();
        require(notice.certainty()!=Certainty.VERIFIED || !notice.date().isBefore(today),"Verified notice deadline has passed; this assumed change date is not established as feasible");
        require(i.fee()!=null,"Exit/change fee is unknown; explicitly enter zero when assuming no fee");
        require(i.fee().effectiveFrom()==null || !i.fee().effectiveFrom().isAfter(i.changeDate()),"The entered fee is not effective on the assumed change date");
        var revised=new ArrayList<>(charges.stream().filter(c -> c.day().isBefore(i.changeDate())).toList());
        revised.add(new Charge(i.changeDate(),i.fee()));
        if(choice.equals("DOWNGRADE")) {
          require(i.alternative()!=null && i.alternativeFrequency()!=null,"Enter an alternative recurring price and frequency");
          require(i.alternative().effectiveFrom()!=null && i.alternative().effectiveFrom().equals(i.changeDate()),"Alternative price must start on the assumed change date");
          for(var day:occurrences(i.changeDate(),i.alternativeFrequency(),i.changeDate(),i.horizonEnd()))revised.add(new Charge(day,i.alternative()));
        }
        var cost=sum(revised,keep.currency());
        require(cost.currency().equals(keep.currency()),"Scenario and current prices use different currencies");
        result.add(new Scenario(choice,cost,new Total(new BigDecimal(keep.amount()).subtract(new BigDecimal(cost.amount())).toPlainString(),keep.currency()),"Estimate using owner assumptions; fees are charged once on the change date. Alternative billing starts on that date. Not realised savings or provider confirmation."));
      }catch(IllegalArgumentException e){result.add(new Scenario(choice,null,null,e.getMessage()));}
    }
    return List.copyOf(result);
  }
  private String encode(Object input){try{return json.writeValueAsString(input);}catch(Exception e){throw new IllegalStateException(e);}}
  private static String digest(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}

  public static List<String> recoveryReferences(String payload,ObjectMapper json) {
    try { var record=json.readValue(payload,ContractReview.Record.class);
      return record.analysis()==null ? List.of() : record.analysis().transactionIds();
    }catch(Exception e){throw new IllegalArgumentException("Invalid subscription analysis references in backup");}
  }

  static void validateComparison(Comparison c) {
    require(c!=null && Set.of("KEEP","DOWNGRADE","CANCEL").contains(Objects.toString(c.choice(),"")),"Invalid compared choice");
    validate(new Input(c.horizonStart(),c.horizonEnd(),List.of(),null,null,c.horizonStart(),c.horizonEnd(),
        c.changeDate(),c.alternative(),c.alternativeFrequency(),c.fee(),c.assumptions()));
    require(c.basis()!=null && !c.basis().isEmpty(),"Compared decision needs its price basis");
    for(var basis:c.basis()) {
      require(basis!=null,"Invalid comparison basis"); uuid(basis.termId());
      var terms=ContractReview.validate(basis.terms());
      require(terms.references()==null,"A comparison must not include private source references");
      if(basis.confirmation()!=null) {
        var confirmation=basis.confirmation(); date(confirmation.date()); date(confirmation.effective());
        require(confirmation.outcome()!=null && confirmation.date()!=null && confirmation.effective()!=null
            && !confirmation.effective().isBefore(terms.start()),"Invalid comparison outcome basis");
        required(confirmation.evidence(),1000,"Provider evidence");
      }
    }
  }

  /** Called before backup inserts; source visibility is rechecked during every analysis read. */
  public static void validateRecovery(String payload,ObjectMapper json) {
    try {
      var uses=json.readTree(payload).path("analysis").path("uses");
      require(uses.isMissingNode() || uses.isNull() || uses.isIntegralNumber(),"Reported usage must be a whole count");
      var record=json.readValue(payload,ContractReview.Record.class);
      if(record.analysis()!=null) {
        require(record.kind()==Kind.SUBSCRIPTION,"Analysis requires a subscription"); validate(record.analysis());
      }
      for(var term:record.terms()) for(var decision:term.decisions()) if(decision.comparison()!=null) {
        require(record.kind()==Kind.SUBSCRIPTION,"Compared decision requires a subscription");
        validateComparison(decision.comparison());
      }
    }catch(Exception e){throw new IllegalArgumentException("Invalid subscription analysis in backup");}
  }
}
