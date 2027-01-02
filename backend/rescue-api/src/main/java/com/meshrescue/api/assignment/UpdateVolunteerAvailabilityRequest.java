package com.meshrescue.api.assignment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record UpdateVolunteerAvailabilityRequest(
        @NotNull(message = "available is required")
        Boolean available,
        @Size(max = 512, message = "capabilities must not exceed 512 characters")
        String capabilities) {
}
