package com.meshrescue.api.assignment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "volunteer_response_history")
public class VolunteerResponseHistoryEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "assignment_id", nullable = false, updatable = false)
    private UUID assignmentId;

    @Column(name = "emergency_id", nullable = false, updatable = false)
    private UUID emergencyId;

    @Column(name = "actor_user_id", nullable = false, updatable = false)
    private UUID actorUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status", length = 32)
    private AssignmentStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", nullable = false, length = 32)
    private AssignmentStatus toStatus;

    @Column(name = "note", length = 1000)
    private String note;

    @Column(name = "client_event_id", updatable = false)
    private UUID clientEventId;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "recorded_at", nullable = false, updatable = false)
    private Instant recordedAt;

    protected VolunteerResponseHistoryEntity() {
    }

    public VolunteerResponseHistoryEntity(
            UUID id,
            UUID assignmentId,
            UUID emergencyId,
            UUID actorUserId,
            AssignmentStatus fromStatus,
            AssignmentStatus toStatus,
            String note,
            UUID clientEventId,
            Instant occurredAt,
            Instant recordedAt) {
        this.id = id;
        this.assignmentId = assignmentId;
        this.emergencyId = emergencyId;
        this.actorUserId = actorUserId;
        this.fromStatus = fromStatus;
        this.toStatus = toStatus;
        this.note = note;
        this.clientEventId = clientEventId;
        this.occurredAt = occurredAt;
        this.recordedAt = recordedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getAssignmentId() {
        return assignmentId;
    }

    public UUID getEmergencyId() {
        return emergencyId;
    }

    public UUID getActorUserId() {
        return actorUserId;
    }

    public AssignmentStatus getFromStatus() {
        return fromStatus;
    }

    public AssignmentStatus getToStatus() {
        return toStatus;
    }

    public String getNote() {
        return note;
    }

    public UUID getClientEventId() {
        return clientEventId;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public Instant getRecordedAt() {
        return recordedAt;
    }
}
