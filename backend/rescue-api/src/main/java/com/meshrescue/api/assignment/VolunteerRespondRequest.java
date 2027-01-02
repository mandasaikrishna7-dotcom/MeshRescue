package com.meshrescue.api.assignment;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

public record VolunteerRespondRequest(
        @NotNull(message = "status is required")
        AssignmentStatus status,
        @Size(max = 1000, message = "note must not exceed 1000 characters")
        String note,
        UUID clientEventId,
        Instant occurredAt) {
}
