package com.meshrescue.api.security;

import java.time.Instant;
import java.util.UUID;

public record AuthTokenResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        Instant expiresAt,
        UUID userId,
        String email,
        UserRole role) {
}
