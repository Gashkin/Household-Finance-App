package com.householdfinance.ledger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

class ImportExpiryTest {
  @Test void shutdownWaitsForExpiryCommitAndRejectsLateSweeps() throws Exception {
    var journal = mock(ImportJournal.class);
    var committing = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var closing = new CountDownLatch(1);
    doAnswer(call -> {
      committing.countDown();
      assertTrue(release.await(10, SECONDS));
      return null;
    }).when(journal).expire();

    try (var context = new AnnotationConfigApplicationContext();
         var pool = Executors.newFixedThreadPool(2)) {
      context.registerBean(ImportJournal.class, () -> journal);
      context.registerBean(ImportExpiry.class);
      context.addApplicationListener(event -> {
        if (event instanceof ContextClosedEvent) closing.countDown();
      });
      context.refresh();
      var expiry = context.getBean(ImportExpiry.class);
      var running = pool.submit(expiry::sweep);
      try {
        assertTrue(committing.await(5, SECONDS));
        var shutdown = pool.submit(context::close);
        assertTrue(closing.await(5, SECONDS));
        assertThrows(TimeoutException.class, () -> shutdown.get(150, TimeUnit.MILLISECONDS));
        release.countDown();
        running.get(5, SECONDS);
        shutdown.get(5, SECONDS);
        expiry.sweep();
        verify(journal, times(1)).expire();
      } finally {
        release.countDown();
      }
    }
  }
}
