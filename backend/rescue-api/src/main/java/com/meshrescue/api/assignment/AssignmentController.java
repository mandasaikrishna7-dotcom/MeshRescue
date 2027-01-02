package com.meshrescue.api.assignment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/assignments")
@Tag(name = "Assignments", description = "Emergency volunteer assignment and response lifecycle")
public class AssignmentController {

    private final AssignmentService assignmentService;

    public AssignmentController(AssignmentService assignmentService) {
        this.assignmentService = assignmentService;
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Assign an available volunteer to an emergency (ADMIN only)")
    public ResponseEntity<AssignmentResponse> assignVolunteer(
            @Valid @RequestBody CreateAssignmentRequest request,
            Authentication authentication) {
        UUID adminId = requireActorUuid(authentication);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(assignmentService.assignVolunteer(request, adminId));
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "List all volunteer assignments (ADMIN only)")
    public ResponseEntity<List<AssignmentResponse>> listAllAssignments() {
        return ResponseEntity.ok(assignmentService.listAllAssignments());
    }

    @GetMapping("/me")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "List emergencies assigned to the authenticated volunteer")
    public ResponseEntity<List<AssignmentResponse>> listMyAssignments(Authentication authentication) {
        UUID actorId = requireActorUuid(authentication);
        return ResponseEntity.ok(assignmentService.listAssignmentsForVolunteer(actorId));
    }

    @GetMapping("/{assignmentId}")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Get assignment details and response history")
    public ResponseEntity<AssignmentResponse> getAssignment(
            @PathVariable UUID assignmentId,
            Authentication authentication) {
        UUID actorId = requireActorUuid(authentication);
        boolean isAdmin = authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return ResponseEntity.ok(assignmentService.getAssignmentById(assignmentId, actorId, isAdmin));
    }

    @PostMapping("/{assignmentId}/respond")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Accept, reject, or advance status of an assigned emergency")
    public ResponseEntity<AssignmentResponse> respond(
            @PathVariable UUID assignmentId,
            @Valid @RequestBody VolunteerRespondRequest request,
            Authentication authentication) {
        UUID volunteerId = requireActorUuid(authentication);
        return ResponseEntity.ok(assignmentService.respondToAssignment(assignmentId, request, volunteerId));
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
