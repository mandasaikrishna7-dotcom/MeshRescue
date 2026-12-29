package com.meshrescue.api.synchronization;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/sync")
@Tag(name = "Synchronization", description = "Idempotent emergency synchronization endpoints")
public class SyncController {

    private final SyncService syncService;

    public SyncController(SyncService syncService) {
        this.syncService = syncService;
    }

    @PostMapping("/emergencies")
    @Operation(summary = "Synchronize an emergency message idempotently")
    public ResponseEntity<EmergencySyncResponse> synchronizeEmergency(
            @Valid @RequestBody EmergencySyncRequest request,
            Authentication authentication) {
        String actorId = authentication == null ? "unknown" : authentication.getName();
        EmergencySyncResponse response = syncService.synchronizeEmergency(request, actorId);
        HttpStatus status = response.outcome() == SyncOutcome.ACCEPTED
                ? HttpStatus.CREATED
                : HttpStatus.OK;
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/status/{messageId}")
    @Operation(summary = "Get gateway synchronization state for a message ID")
    public ResponseEntity<SyncStatusResponse> getSyncStatus(@PathVariable UUID messageId) {
        return ResponseEntity.ok(syncService.getSyncStatus(messageId));
    }
}
