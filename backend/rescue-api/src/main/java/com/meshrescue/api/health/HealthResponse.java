package com.meshrescue.api.health;

import java.time.Instant;

public record HealthResponse(
        String status,
        String service,
        boolean offlineFirstPrimary,
        Instant timestamp) {
}
