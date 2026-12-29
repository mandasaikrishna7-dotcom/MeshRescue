package com.meshrescue.api.health;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Clock;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/health")
@Tag(name = "Health", description = "Service availability endpoints")
public class HealthController {

    private final Clock clock;

    public HealthController(Clock clock) {
        this.clock = clock;
    }

    @GetMapping
    @Operation(summary = "Check API health")
    public ResponseEntity<HealthResponse> getHealth() {
        return ResponseEntity.ok(
                new HealthResponse("UP", "meshrescue-rescue-api", true, clock.instant()));
    }
}
