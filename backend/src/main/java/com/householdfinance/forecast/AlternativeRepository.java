package com.householdfinance.forecast;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AlternativeRepository extends JpaRepository<AlternativeEntity, String> {
    List<AlternativeEntity> findAllByOwnerIdOrderByNameAsc(String ownerId);
}
