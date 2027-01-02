package com.meshrescue.api.assignment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/volunteers")
@Tag(name = "Volunteers", description = "Volunteer availability and responder lookup")
public class VolunteerController {

    private final AssignmentService assignmentService;

    public VolunteerController(AssignmentService assignmentService) {
        this.assignmentService = assignmentService;
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "List provisioned volunteers and their availability (ADMIN only)")
    public ResponseEntity<List<VolunteerSummaryResponse>> listVolunteers() {
        return ResponseEntity.ok(assignmentService.listVolunteers());
    }

    @GetMapping("/me")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Get current volunteer profile and availability")
    public ResponseEntity<VolunteerSummaryResponse> getMyProfile(Authentication authentication) {
        return ResponseEntity.ok(assignmentService.getMyVolunteerProfile(requireActorUuid(authentication)));
    }

    @PutMapping("/me/availability")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Update authenticated volunteer availability and capabilities")
    public ResponseEntity<VolunteerSummaryResponse> updateAvailability(
            @Valid @RequestBody UpdateVolunteerAvailabilityRequest request,
            Authentication authentication) {
        return ResponseEntity.ok(
                assignmentService.updateMyAvailability(requireActorUuid(authentication), request));
    }

    private static UUID requireActorUuid(Authentication authentication) {
        if (authentication == null || authentication.getName() == null) {
            throw new AccessDeniedException("Authenticated user ID required");
        }
        try {
            return UUID.fromString(authentication.getName());
        } catch (IllegalArgumentException ex) {
            throw new AccessDeniedException("Principal must represent a provisioned user UUID");
        }
    }
}
