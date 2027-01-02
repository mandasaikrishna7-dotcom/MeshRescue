package com.meshrescue.api.assignment;

import java.time.Instant;
import java.util.UUID;

public record ResponseHistoryItemResponse(
        UUID id,
        AssignmentStatus fromStatus,
        AssignmentStatus toStatus,
        String note,
        UUID actorUserId,
        Instant occurredAt,
        Instant recordedAt) {
}
