package com.meshrescue.api.emergency;

import com.meshrescue.api.assignment.AssignmentResponse;
import com.meshrescue.api.assignment.AssignmentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/emergencies")
@Validated
@Tag(name = "Emergencies", description = "Authorized responder and administrator emergency queries")
public class EmergencyController {

    private final EmergencyService emergencyService;
    private final AssignmentService assignmentService;

    public EmergencyController(
            EmergencyService emergencyService,
            AssignmentService assignmentService) {
        this.emergencyService = emergencyService;
        this.assignmentService = assignmentService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "List paginated emergency records with optional filters")
    public ResponseEntity<PagedEmergencyResponse> listEmergencies(
            @RequestParam(required = false) EmergencySeverity severity,
            @RequestParam(required = false) EmergencyCategory category,
            @RequestParam(required = false) EmergencyStatus status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            Authentication authentication) {
        String actorId = authentication == null ? "unknown" : authentication.getName();
        return ResponseEntity.ok(
                emergencyService.listEmergencies(severity, category, status, page, size, actorId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Fetch a single emergency record by ID")
    public ResponseEntity<EmergencyRecordResponse> getEmergency(
            @PathVariable UUID id,
            Authentication authentication) {
        String actorId = authentication == null ? "unknown" : authentication.getName();
        return ResponseEntity.ok(emergencyService.getEmergencyById(id, actorId));
    }

    @GetMapping("/{id}/assignment")
    @PreAuthorize("hasAnyRole('VOLUNTEER', 'ADMIN')")
    @Operation(summary = "Fetch the latest volunteer assignment and response history for an emergency")
    public ResponseEntity<AssignmentResponse> getLatestAssignment(@PathVariable UUID id) {
        return ResponseEntity.of(assignmentService.findLatestForEmergency(id));
    }
}
