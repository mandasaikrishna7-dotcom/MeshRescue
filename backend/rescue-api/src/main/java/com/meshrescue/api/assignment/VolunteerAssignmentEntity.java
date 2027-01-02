package com.meshrescue.api.assignment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "volunteer_assignments")
public class VolunteerAssignmentEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "emergency_id", nullable = false, updatable = false)
    private UUID emergencyId;

    @Column(name = "active_emergency_id", unique = true)
    private UUID activeEmergencyId;

    @Column(name = "volunteer_user_id", nullable = false, updatable = false)
    private UUID volunteerUserId;

    @Column(name = "assigned_by_user_id", nullable = false, updatable = false)
    private UUID assignedByUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "assignment_status", nullable = false, length = 32)
    private AssignmentStatus assignmentStatus;

    @Column(name = "notes", length = 1000)
    private String notes;

    @Column(name = "rejection_reason", length = 512)
    private String rejectionReason;

    @Column(name = "assigned_at", nullable = false, updatable = false)
    private Instant assignedAt;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    protected VolunteerAssignmentEntity() {
    }

    public VolunteerAssignmentEntity(
            UUID id,
            UUID emergencyId,
            UUID volunteerUserId,
            UUID assignedByUserId,
            String notes,
            Instant assignedAt) {
        this.id = id;
        this.emergencyId = emergencyId;
        this.activeEmergencyId = emergencyId;
        this.volunteerUserId = volunteerUserId;
        this.assignedByUserId = assignedByUserId;
        this.assignmentStatus = AssignmentStatus.ASSIGNED;
        this.notes = notes;
        this.assignedAt = assignedAt;
        this.updatedAt = assignedAt;
    }

    public void applyTransition(AssignmentStatus nextStatus, String note, Instant timestamp) {
        this.assignmentStatus = nextStatus;
        if (this.respondedAt == null) {
            this.respondedAt = timestamp;
        }
        if (nextStatus == AssignmentStatus.REJECTED && note != null && !note.isBlank()) {
            this.rejectionReason = note.length() > 512 ? note.substring(0, 512) : note;
        }
        if (nextStatus.isTerminal()) {
            this.activeEmergencyId = null;
        }
        this.updatedAt = timestamp;
    }

    public UUID getId() {
        return id;
    }

    public UUID getEmergencyId() {
        return emergencyId;
    }

    public UUID getActiveEmergencyId() {
        return activeEmergencyId;
    }

    public UUID getVolunteerUserId() {
        return volunteerUserId;
    }

    public UUID getAssignedByUserId() {
        return assignedByUserId;
    }

    public AssignmentStatus getAssignmentStatus() {
        return assignmentStatus;
    }

    public String getNotes() {
        return notes;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
