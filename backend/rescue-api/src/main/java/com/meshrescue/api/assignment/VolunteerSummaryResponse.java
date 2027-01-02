package com.meshrescue.api.assignment;

import com.meshrescue.api.responder.ResponderVerificationStatus;
import java.time.Instant;
import java.util.UUID;

public record VolunteerSummaryResponse(
        UUID userId,
        String email,
        boolean enabled,
        boolean available,
        String capabilities,
        ResponderVerificationStatus verificationStatus,
        long activeAssignmentCount,
        Instant updatedAt) {
}
