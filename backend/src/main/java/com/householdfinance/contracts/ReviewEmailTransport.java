package com.householdfinance.contracts;

/** Only fixed, generic messages may cross the external delivery boundary. */
interface ReviewEmailTransport {
  enum Result { ACCEPTED, RETRY, FAILED }
  boolean configured();
  Result verification(String address, String code, String key);
  Result reminder(String address, String key);
}

