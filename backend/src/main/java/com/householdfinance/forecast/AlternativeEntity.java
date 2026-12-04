package com.householdfinance.forecast;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

@Entity
@Table(name = "forecast_alternatives")
public class AlternativeEntity {
    @Id @Column(length = 36)
    public String id;

    @Column(name = "owner_id", nullable = false, length = 36)
    public String ownerId;

    @Column(nullable = false, length = 80)
    public String name;

    @Column(nullable = false, length = 8)
    public String basis;

    @Column(nullable = false)
    public long revision;

    @Lob @Column(nullable = false)
    public String payload;

    @Column(nullable = false, length = 64)
    public String fingerprint;
}
