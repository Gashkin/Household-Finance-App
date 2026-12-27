package com.householdfinance.ledger;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Stop new sweeps and drain the current transaction before persistence shuts down. */
@Component
final class ImportExpiry {
  private final ImportJournal journal;
  private boolean stopped;

  ImportExpiry(ImportJournal journal) {
    this.journal = journal;
  }

  @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
  synchronized void sweep() {
    // The lock must span the transactional proxy, including the backup check at commit.
    if (!stopped) journal.expire();
  }

  @EventListener(ContextClosedEvent.class)
  synchronized void stop() {
    stopped = true;
  }
}
