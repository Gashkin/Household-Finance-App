package com.householdfinance.ledger;

import com.householdfinance.access.AccessContext;
import com.householdfinance.access.AccessService;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reconcile existing inboxes after downtime, even without any email configuration. */
@Component
class MoneyRiskCatchUp {
  private final JdbcTemplate jdbc;
  private final MoneyRiskInbox inbox;
  private final AccessService users;
  private final TransactionTemplate tx;

  MoneyRiskCatchUp(JdbcTemplate jdbc, MoneyRiskInbox inbox, AccessService users,
      PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.inbox = inbox;
    this.users = users;
    this.tx = new TransactionTemplate(transactions);
  }

  @EventListener(ApplicationReadyEvent.class)
  @Scheduled(cron = "0 0 0 * * *", zone = "Europe/Dublin")
  public void run() {
    var owners = jdbc.queryForList("""
        SELECT OWNER_ID FROM LEDGER_REVIEW_RECORDS WHERE KIND='MONEY_RISKS'
        """, String.class);
    var previous = AccessContext.actor();
    for (String id : owners) {
      try {
        tx.executeWithoutResult(ignored -> {
          var user = users.user(id);
          var actor = user == null ? null : users.active(id, user.revision());
          if (actor == null || !actor.reads()) return;
          AccessContext.enter(actor);
          inbox.current();
        });
      } catch (RuntimeException failure) {
        // Do not leak identity or source details, or break startup for other households.
        LoggerFactory.getLogger(MoneyRiskCatchUp.class).warn("Risk refresh failed. Retry in Money risks.");
      } finally {
        if (previous == null) AccessContext.clear();
        else AccessContext.enter(previous);
      }
    }
  }
}
