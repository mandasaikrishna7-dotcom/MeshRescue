package com.meshrescue.api.synchronization;

import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencySeverity;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

public record EmergencySyncRequest(
        @NotNull(message = "originMessageId is required")
        UUID originMessageId,
        @NotBlank(message = "originDeviceId is required")
        @Size(max = 64, message = "originDeviceId must not exceed 64 characters")
        String originDeviceId,
        @NotNull(message = "category is required")
        EmergencyCategory category,
        @NotNull(message = "severity is required")
        EmergencySeverity severity,
        @NotNull(message = "affectedPeople is required")
        @Min(value = 1, message = "affectedPeople must be at least 1")
        @Max(value = 10000, message = "affectedPeople must not exceed 10000")
        Integer affectedPeople,
        @Size(max = 256, message = "locationNote must not exceed 256 characters")
        String locationNote,
        @DecimalMin(value = "-90.0", message = "latitude must be >= -90.0")
        @DecimalMax(value = "90.0", message = "latitude must be <= 90.0")
        Double latitude,
        @DecimalMin(value = "-180.0", message = "longitude must be >= -180.0")
        @DecimalMax(value = "180.0", message = "longitude must be <= 180.0")
        Double longitude,
        @NotBlank(message = "details is required")
        @Size(max = 2000, message = "details must not exceed 2000 characters")
        String details,
        Instant originCreatedAt) {
}
