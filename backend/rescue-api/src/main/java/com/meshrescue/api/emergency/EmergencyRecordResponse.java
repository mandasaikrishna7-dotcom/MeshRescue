package com.meshrescue.api.emergency;

import com.meshrescue.api.assignment.EmergencyAssignmentSummaryResponse;
import java.time.Instant;
import java.util.UUID;

public record EmergencyRecordResponse(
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
        boolean responderVerified,
        Instant createdAt,
        Instant updatedAt,
        EmergencyAssignmentSummaryResponse activeAssignment) {

    public static EmergencyRecordResponse fromEntity(EmergencyRecordEntity entity) {
        return fromEntity(entity, null);
    }

    public static EmergencyRecordResponse fromEntity(
            EmergencyRecordEntity entity,
            EmergencyAssignmentSummaryResponse assignment) {
        boolean verified = assignment != null && assignment.responderVerified();
        return new EmergencyRecordResponse(
                entity.getId(),
                entity.getOriginMessageId(),
                entity.getOriginDeviceId(),
                entity.getCategory(),
                entity.getSeverity(),
                entity.getAffectedPeople(),
                entity.getLocationNote(),
                entity.getLatitude(),
                entity.getLongitude(),
                entity.getDetails(),
                entity.getEmergencyStatus(),
                verified,
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                assignment);
    }
}
