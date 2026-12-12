package com.householdfinance.contracts;

import java.time.Duration;
import java.time.Instant;

/** Only fixed, generic messages may cross the external delivery boundary. */
interface ReviewEmailTransport {
  int MAX_ATTEMPTS = 8;
  enum Result { ACCEPTED, RETRY, FAILED }
  boolean configured();
  Result verification(String address, String code, String key);
  Result reminder(String address, String key);
  Result riskReminder(String address, String key);

  static boolean expired(Instant first, Instant now) {
    return now.isBefore(first) || !now.isBefore(first.plus(Duration.ofHours(12)));
  }

  static Instant retryAt(Instant now, int previousAttempts) {
    return now.plusSeconds(Math.min(3600, 60L << previousAttempts));
  }
}
