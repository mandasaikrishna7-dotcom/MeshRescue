package com.meshrescue.api.responder;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "responder_profiles")
public class ResponderProfileEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(name = "capabilities", nullable = false, length = 512)
    private String capabilities;

    @Column(name = "availability", nullable = false)
    private boolean availability;

    @Enumerated(EnumType.STRING)
    @Column(name = "verification_status", nullable = false, length = 32)
    private ResponderVerificationStatus verificationStatus;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ResponderProfileEntity() {
    }

    public ResponderProfileEntity(
            UUID id,
            UUID userId,
            String capabilities,
            boolean availability,
            ResponderVerificationStatus verificationStatus,
            Instant createdAt,
            Instant updatedAt) {
        this.id = id;
        this.userId = userId;
        this.capabilities = capabilities;
        this.availability = availability;
        this.verificationStatus = verificationStatus;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getCapabilities() {
        return capabilities;
    }

    public boolean isAvailability() {
        return availability;
    }

    public ResponderVerificationStatus getVerificationStatus() {
        return verificationStatus;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void updateReadiness(boolean availability, String capabilities, Instant updatedAt) {
        this.availability = availability;
        if (capabilities != null) {
            this.capabilities = capabilities;
        }
        this.updatedAt = updatedAt;
    }
}
