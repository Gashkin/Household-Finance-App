package com.householdfinance.ledger;
public interface LedgerReviewRepository extends org.springframework.data.jpa.repository.JpaRepository<LedgerReviewRecord,String> {
  java.util.List<LedgerReviewRecord> findByKind(String kind);
}
