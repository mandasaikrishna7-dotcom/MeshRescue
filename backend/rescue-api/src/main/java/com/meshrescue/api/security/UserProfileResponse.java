package com.meshrescue.api.security;

import java.util.UUID;

public record UserProfileResponse(
        UUID userId,
        String email,
        UserRole role,
        boolean enabled) {
}
