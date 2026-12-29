package com.meshrescue.api.synchronization;

import com.meshrescue.api.emergency.EmergencyStatus;
import java.time.Instant;
import java.util.UUID;

public record EmergencySyncResponse(
        SyncOutcome outcome,
        UUID messageId,
        String originDeviceId,
        UUID emergencyId,
        SyncStatus syncStatus,
        EmergencyStatus emergencyStatus,
        boolean responderVerified,
        String trustNotice,
        Instant receivedAt,
        Instant processedAt,
        String message) {
}
