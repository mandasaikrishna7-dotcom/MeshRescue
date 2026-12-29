package com.meshrescue.api.emergency;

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
        Instant updatedAt) {

    public static EmergencyRecordResponse fromEntity(EmergencyRecordEntity entity) {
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
                false,
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}
