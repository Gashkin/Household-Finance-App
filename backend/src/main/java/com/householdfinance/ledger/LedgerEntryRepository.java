package com.householdfinance.ledger;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Pageable;

public interface LedgerEntryRepository
    extends org.springframework.data.jpa.repository.JpaRepository<LedgerEntry, String> {
  long countByAccountId(String accountId);
  java.util.List<LedgerEntry> findByAccountIdOrderByDateAscReferenceAsc(String accountId);

  List<LedgerEntry> findByAccountIdInAndDateBetweenAndStatusNotOrderByDateAscIdAsc(
      Collection<String> accountIds, LocalDate from, LocalDate to, String excludedStatus, Pageable page);

  List<LedgerEntry> findByLinkedEntryIdAndAccountIdOrderByDateAscIdAsc(String linkedEntryId, String accountId);

  List<LedgerEntry> findByIdInAndAccountIdIn(Collection<String> ids, Collection<String> accountIds);

  java.util.Optional<LedgerEntry> findByAccountIdAndReference(String accountId, String reference);
}
