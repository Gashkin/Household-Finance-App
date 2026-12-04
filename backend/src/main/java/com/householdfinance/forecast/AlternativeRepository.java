package com.householdfinance.forecast;

import java.util.List;
import org.springframework.data.jpa.repository.*;
import org.springframework.transaction.annotation.Transactional;

public interface AlternativeRepository extends JpaRepository<AlternativeEntity, String> {
    List<AlternativeEntity> findAllByOwnerIdOrderByNameAsc(String ownerId);

    @Modifying
    @Transactional
    @Query(value = """
        INSERT INTO forecast_alternatives (id, owner_id, name, basis, revision, payload, fingerprint)
        VALUES (:id, :ownerId, :name, :basis, 1, :payload, :fingerprint)
        """, nativeQuery = true)
    void insertNew(String id, String ownerId, String name, String basis, String payload, String fingerprint);

    @Modifying(clearAutomatically = true)
    @Transactional
    @Query("""
        UPDATE AlternativeEntity a SET a.name = :name, a.payload = :payload,
            a.fingerprint = :fingerprint, a.revision = a.revision + 1
        WHERE a.id = :id AND a.ownerId = :ownerId AND a.revision = :expected
        """)
    int updateAtRevision(String id, String ownerId, long expected, String name, String payload, String fingerprint);

    @Modifying(clearAutomatically = true)
    @Transactional
    @Query("DELETE FROM AlternativeEntity a WHERE a.id = :id AND a.ownerId = :ownerId AND a.revision = :expected")
    int deleteAtRevision(String id, String ownerId, long expected);
}
