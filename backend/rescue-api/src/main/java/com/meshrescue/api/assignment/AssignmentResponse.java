package com.meshrescue.api.assignment;

import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencySeverity;
import com.meshrescue.api.emergency.EmergencyStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record AssignmentResponse(
        UUID id,
        UUID emergencyId,
        UUID volunteerUserId,
        String volunteerEmail,
        UUID assignedByUserId,
        AssignmentStatus assignmentStatus,
        boolean responderVerified,
        String notes,
        String rejectionReason,
        Instant assignedAt,
        Instant respondedAt,
        Instant updatedAt,
        AssignedEmergencyDetails emergency,
        List<ResponseHistoryItemResponse> history) {

    public record AssignedEmergencyDetails(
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
    }
}
