package com.meshrescue.api.synchronization;

import com.meshrescue.api.emergency.EmergencyStatus;
import java.time.Instant;
import java.util.UUID;

public record SyncStatusResponse(
        UUID messageId,
        String originDeviceId,
        SyncStatus syncStatus,
        UUID emergencyId,
        EmergencyStatus emergencyStatus,
        boolean responderVerified,
        Instant receivedAt,
        Instant processedAt) {
}
