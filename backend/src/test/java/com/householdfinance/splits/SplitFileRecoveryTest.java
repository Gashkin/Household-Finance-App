package com.householdfinance.splits;

import com.householdfinance.HouseholdFinanceApplication;
import com.householdfinance.access.AccessService;
import com.householdfinance.access.OwnerFixture;
import com.householdfinance.ledger.ActivityReviewService;
import com.householdfinance.ledger.LedgerService;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static com.householdfinance.splits.SplitRules.*;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OwnerFixture.class)
class SplitFileRecoveryTest {
    @TempDir Path directory;

    private ConfigurableApplicationContext open() {
        return new SpringApplicationBuilder(HouseholdFinanceApplication.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url=jdbc:h2:file:" + directory.resolve("shared-expenses") + ";DB_CLOSE_ON_EXIT=FALSE",
                "--workspace.password=synthetic-shared-expense-password", "--spring.main.banner-mode=off",
                "--logging.level.root=ERROR");
    }

    private static String uuid() { return UUID.randomUUID().toString(); }

    @Test void splitAndManualSettlementSurviveApplicationRestart() {
        String split = uuid(), participant = uuid();
        String operation = uuid();
        LocalDate day = LocalDate.of(2026,1,15);
        String note = "Synthetic restart evidence";
        Command payment = new Command(split,1L,operation,Action.SETTLE,null,null,null,null,
                participant,1_000L,day,note,null,null);
        try (var app = open()) {
            app.getBean(AccessService.class).ensureOwner();
            var ledger = app.getBean(LedgerService.class);
            var reviews = app.getBean(ActivityReviewService.class);
            var splits = app.getBean(SplitService.class);
            String account = ledger.create(new LedgerService.AccountInput("Synthetic cash","CASH",day,"500.00",note)).id();
            var category = reviews.category(null,new ActivityReviewService.CategoryInput(null,"Synthetic spending",null,
                    false,"0.00",null,note));
            var recorded = ledger.manual(account,new LedgerService.Manual(0L,
                    new LedgerService.Row("File fixture",day,"Synthetic expense","-100.01","BOOKED","ACTIVITY"),note,true));
            var entry = ledger.activity(account).getFirst();
            reviews.classify(entry.id,new ActivityReviewService.Classification(
                    recorded.revision(),category.id(),"CONFIRMED",note,false));
            splits.save(new Command(split,0L,uuid(),Action.PROPOSE,"Synthetic expense",
                    splits.workspace().purchases().getFirst().ref(),Division.EQUAL,
                    List.of(new Pick(uuid(),"owner",null,null),new Pick(participant,null,"External guest",null)),
                    null,null,null,null,null,null));
            splits.save(payment);
        }
        try (var app = open()) {
            var splits = app.getBean(SplitService.class);
            splits.save(payment);
            var recovered = splits.workspace().expenses().getFirst();
            assertEquals(split,recovered.id());
            assertEquals(2,recovered.revision());
            assertEquals(2,recovered.history().size());
            assertEquals(4000,recovered.shares().get(1).outstandingMinor());
            assertEquals(operation,recovered.settlements().getFirst().id());
        }
    }
}
