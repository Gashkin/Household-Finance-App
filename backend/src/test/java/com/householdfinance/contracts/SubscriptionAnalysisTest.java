package com.householdfinance.contracts;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static com.householdfinance.contracts.ContractReview.*;
import static org.junit.jupiter.api.Assertions.*;

class SubscriptionAnalysisTest {
  static final LocalDate DAY=LocalDate.of(2026,7,1);
  static final DatedEvidence UNKNOWN=new DatedEvidence(Certainty.UNKNOWN,null,null,null);
  static Terms terms(Frequency frequency, Price promo, Price price, DatedEvidence end) {
    return new Terms("Synthetic service","Plan",TermType.ROLLING,DAY.minusYears(1),true,UNKNOWN,UNKNOWN,end,
        UNKNOWN,new DatedEvidence(Certainty.VERIFIED,DAY,"Synthetic billing schedule",null),DAY,null,null,
        frequency,promo,price,null,null,null);
  }
  static SubscriptionAnalysis.Input input(Price fee) {
    return new SubscriptionAnalysis.Input(DAY.minusDays(30),DAY,List.of(),0,null,DAY,DAY.plusMonths(2).minusDays(1),
        DAY.plusMonths(1),new Price("5.00","EUR",DAY.plusMonths(1)),Frequency.MONTHLY,fee,"Owner estimate, not confirmed");
  }
  @Test void recurringAnnualisationUsesExactMoneyAndNotTheHorizonChargeCount() {
    for(var pair:List.of(new Object[]{Frequency.WEEKLY,"520.52"},new Object[]{Frequency.MONTHLY,"120.12"},
        new Object[]{Frequency.QUARTERLY,"40.04"},new Object[]{Frequency.YEARLY,"10.01"})) {
      assertEquals(pair[1],SubscriptionAnalysis.annual(terms((Frequency)pair[0],null,new Price("10.01","EUR",DAY.minusYears(1)),UNKNOWN),DAY).amount());
    }
    assertNull(SubscriptionAnalysis.annual(terms(Frequency.ONE_OFF,null,new Price("10.01","EUR",DAY),UNKNOWN),DAY));
    var end=LocalDate.of(2024,3,31);
    assertEquals(List.of(LocalDate.of(2024,1,31),LocalDate.of(2024,2,29),end),
        SubscriptionAnalysis.occurrences(LocalDate.of(2024,1,31),Frequency.MONTHLY,LocalDate.of(2024,1,1),end));
    assertEquals(13,SubscriptionAnalysis.occurrences(DAY,Frequency.WEEKLY,DAY,DAY.plusDays(90)).size());
  }
  @Test void introductoryZeroRequiresKnownCoverageAndNeverInventsAStandardPrice() {
    var promo=new Price("0.00","EUR",DAY.minusDays(10));
    var price=new Price("12.34","EUR",DAY.plusDays(10));
    var terms=terms(Frequency.MONTHLY,promo,price,UNKNOWN);
    assertEquals("0.00",SubscriptionAnalysis.priceOn(terms,DAY).amount());
    assertEquals("12.34",SubscriptionAnalysis.priceOn(terms,DAY.plusDays(10)).amount());
    assertNull(SubscriptionAnalysis.priceOn(terms(Frequency.MONTHLY,promo,new Price("12.34","EUR",null),UNKNOWN),DAY));
    assertNull(SubscriptionAnalysis.priceOn(terms(Frequency.MONTHLY,null,new Price("12.34","EUR",DAY.plusDays(1)),UNKNOWN),DAY));
    assertNull(SubscriptionAnalysis.priceOn(terms(Frequency.MONTHLY,new Price("0.00","EUR",DAY),new Price("12.34","EUR",DAY),UNKNOWN),DAY));
    var gap=terms(Frequency.MONTHLY,promo,price,new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(3),"Synthetic expiry",null));
    assertEquals("0.00",SubscriptionAnalysis.priceOn(gap,DAY.plusDays(2)).amount());
    assertNull(SubscriptionAnalysis.priceOn(gap,DAY.plusDays(5)));
    assertEquals("12.34",SubscriptionAnalysis.priceOn(gap,DAY.plusDays(10)).amount());
    var overlap=terms(Frequency.MONTHLY,promo,new Price("12.34","EUR",DAY.plusDays(3)),
        new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(10),"Synthetic conflicting expiry",null));
    assertNull(SubscriptionAnalysis.priceOn(overlap,DAY.plusDays(5)));
    assertEquals("12.34",SubscriptionAnalysis.priceOn(overlap,DAY.plusDays(11)).amount());
  }
  @Test void unconfirmedScenarioWorksButUnknownFeeAndMixedCurrencyDoNotBecomeZero() {
    var record=new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(Term.open(terms(Frequency.MONTHLY,null,new Price("10.00","EUR",DAY.minusYears(1)),UNKNOWN))));
    var estimates=SubscriptionAnalysis.scenarios(record,input(new Price("0.00","EUR",null)),DAY);
    assertEquals("20.00",estimates.get(0).cost().amount());
    assertEquals("15.00",estimates.get(1).cost().amount());
    assertEquals("5.00",estimates.get(1).estimatedSaving().amount());
    assertEquals("10.00",estimates.get(2).cost().amount());
    assertNull(SubscriptionAnalysis.scenarios(record,input(null),DAY).get(2).cost());
    assertNull(SubscriptionAnalysis.scenarios(record,input(new Price("0.00","USD",null)),DAY).get(1).cost());
    var unknown=terms(Frequency.MONTHLY,null,new Price("10.00","EUR",null),UNKNOWN);
    assertNull(SubscriptionAnalysis.scenarios(new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(Term.open(unknown))),input(null),DAY).getFirst().cost());
    var replacedSameDay=new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(record.latest(),Term.open(terms(Frequency.MONTHLY,null,new Price("7.00","EUR",DAY.minusYears(1)),UNKNOWN))));
    assertEquals("14.00",SubscriptionAnalysis.scenarios(replacedSameDay,input(null),DAY).getFirst().cost().amount());
  }
  @Test void malformedPeriodsCountsPrecisionAndDuplicateSourcesAreRejected() {
    var good=input(null);
    assertEquals(good,SubscriptionAnalysis.validate(good));
    assertThrows(IllegalArgumentException.class,()->SubscriptionAnalysis.validate(new SubscriptionAnalysis.Input(DAY,DAY.minusDays(1),List.of(),null,null,DAY,DAY,null,null,null,null,null)));
    assertThrows(IllegalArgumentException.class,()->SubscriptionAnalysis.validate(input(new Price("1.001","EUR",null))));
    assertThrows(IllegalArgumentException.class,()->SubscriptionAnalysis.occurrences(null,Frequency.MONTHLY,DAY,DAY));
    var id=java.util.UUID.randomUUID().toString();
    assertThrows(IllegalArgumentException.class,()->SubscriptionAnalysis.validate(new SubscriptionAnalysis.Input(DAY,DAY,List.of(id,id),1,null,DAY,DAY,null,null,null,null,null)));
    assertThrows(IllegalArgumentException.class,()->SubscriptionAnalysis.validate(new SubscriptionAnalysis.Input(DAY,DAY,List.of(),-1,null,DAY,DAY,null,null,null,null,null)));
  }

  @Test void upcomingUnknownPriceChangeAndMissedNoticeDoNotProduceFalseSavings() {
    var current=terms(Frequency.MONTHLY,null,new Price("10.00","EUR",DAY.minusYears(1)),UNKNOWN);
    var change=new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(1),"Synthetic announcement",null);
    var changed=new Terms(current.provider(),current.plan(),current.type(),current.start(),true,UNKNOWN,UNKNOWN,UNKNOWN,
        change,current.nextCharge(),DAY,null,null,current.frequency(),null,current.standardPrice(),null,null,null);
    assertNull(SubscriptionAnalysis.priceOn(changed,DAY.plusDays(2)));
    var late=new Terms(current.provider(),current.plan(),current.type(),current.start(),true,UNKNOWN,
        new DatedEvidence(Certainty.VERIFIED,DAY.minusDays(1),"Synthetic notice",null),UNKNOWN,UNKNOWN,current.nextCharge(),
        DAY,null,null,current.frequency(),null,current.standardPrice(),null,null,null);
    var estimates=SubscriptionAnalysis.scenarios(new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(Term.open(late))),input(new Price("0.00","EUR",null)),DAY);
    assertNotNull(estimates.getFirst().cost());assertNull(estimates.get(2).cost());
    assertTrue(estimates.get(2).reason().contains("deadline"));
    var fixed=new Terms(current.provider(),current.plan(),TermType.FIXED,current.start(),true,
        new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(1),"Synthetic term end",null),UNKNOWN,UNKNOWN,UNKNOWN,
        current.nextCharge(),DAY,null,null,current.frequency(),null,current.standardPrice(),null,null,null);
    assertNull(SubscriptionAnalysis.scenarios(new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(Term.open(fixed))),input(null),DAY).getFirst().cost());
    assertNull(SubscriptionAnalysis.annual(fixed,DAY.plusDays(2)));
  }

  @Test void announcedChangeCannotExtendTheOldPriceUntilALaterStandardStart() {
    var change=new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(5),"Synthetic announcement",null);
    var t=new Terms("Synthetic service","Plan",TermType.ROLLING,DAY.minusMonths(1),true,UNKNOWN,UNKNOWN,UNKNOWN,
        change,new DatedEvidence(Certainty.VERIFIED,DAY.plusDays(6),"Synthetic schedule",null),DAY,null,null,
        Frequency.MONTHLY,new Price("5.00","EUR",DAY.minusMonths(1)),new Price("12.00","EUR",DAY.plusDays(10)),null,null,null);
    assertEquals("5.00",SubscriptionAnalysis.priceOn(t,DAY.plusDays(4)).amount());
    assertNull(SubscriptionAnalysis.priceOn(t,DAY.plusDays(5)));
    assertNull(SubscriptionAnalysis.priceOn(t,DAY.plusDays(6)));
    assertEquals("12.00",SubscriptionAnalysis.priceOn(t,DAY.plusDays(10)).amount());
    var record=new ContractReview.Record("Synthetic",Kind.SUBSCRIPTION,null,List.of(Term.open(t)));
    assertNull(SubscriptionAnalysis.scenarios(record,input(null),DAY).getFirst().cost());
  }
}
