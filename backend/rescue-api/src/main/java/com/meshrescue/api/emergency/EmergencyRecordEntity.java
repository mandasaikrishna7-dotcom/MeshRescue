package com.meshrescue.api.emergency;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
        name = "emergency_records",
        uniqueConstraints = {
            @UniqueConstraint(
                    name = "uk_emergency_origin_msg_device",
                    columnNames = {"origin_message_id", "origin_device_id"})
        })
public class EmergencyRecordEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "origin_message_id", nullable = false, updatable = false)
    private UUID originMessageId;

    @Column(name = "origin_device_id", nullable = false, updatable = false, length = 64)
    private String originDeviceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "category", nullable = false, length = 32)
    private EmergencyCategory category;

    @Enumerated(EnumType.STRING)
    @Column(name = "severity", nullable = false, length = 32)
    private EmergencySeverity severity;

    @Column(name = "affected_people", nullable = false)
    private int affectedPeople;

    @Column(name = "location_note", length = 256)
    private String locationNote;

    @Column(name = "latitude")
    private Double latitude;

    @Column(name = "longitude")
    private Double longitude;

    @Column(name = "details", nullable = false, length = 2000)
    private String details;

    @Enumerated(EnumType.STRING)
    @Column(name = "emergency_status", nullable = false, length = 32)
    private EmergencyStatus emergencyStatus;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected EmergencyRecordEntity() {
    }

    public EmergencyRecordEntity(
            UUID id,
            UUID originMessageId,
            String originDeviceId,
            EmergencyCategory category,
            EmergencySeverity severity,
            int affectedPeople,
            String locationNote,
            Double latitude,
            Double longitude,
            String details,
            EmergencyStatus emergencyStatus,
            Instant createdAt,
            Instant updatedAt) {
        this.id = id;
        this.originMessageId = originMessageId;
        this.originDeviceId = originDeviceId;
        this.category = category;
        this.severity = severity;
        this.affectedPeople = affectedPeople;
        this.locationNote = locationNote;
        this.latitude = latitude;
        this.longitude = longitude;
        this.details = details;
        this.emergencyStatus = emergencyStatus;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOriginMessageId() {
        return originMessageId;
    }

    public String getOriginDeviceId() {
        return originDeviceId;
    }

    public EmergencyCategory getCategory() {
        return category;
    }

    public EmergencySeverity getSeverity() {
        return severity;
    }

    public int getAffectedPeople() {
        return affectedPeople;
    }

    public String getLocationNote() {
        return locationNote;
    }

    public Double getLatitude() {
        return latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public String getDetails() {
        return details;
    }

    public EmergencyStatus getEmergencyStatus() {
        return emergencyStatus;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void updateEmergencyStatus(EmergencyStatus nextStatus, Instant updatedAt) {
        this.emergencyStatus = nextStatus;
        this.updatedAt = updatedAt;
    }
}
