package com.meshrescue.api.assignment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public record CreateAssignmentRequest(
        @NotNull(message = "emergencyId is required")
        UUID emergencyId,
        @NotNull(message = "volunteerUserId is required")
        UUID volunteerUserId,
        @Size(max = 1000, message = "notes must not exceed 1000 characters")
        String notes) {
}
