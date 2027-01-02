package com.meshrescue.api.assignment;

import java.time.Instant;
import java.util.UUID;

public record EmergencyAssignmentSummaryResponse(
        UUID assignmentId,
        UUID volunteerUserId,
        String volunteerEmail,
        AssignmentStatus assignmentStatus,
        boolean responderVerified,
        Instant assignedAt,
        Instant updatedAt) {
}
