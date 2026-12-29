package com.meshrescue.api.health;

import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/v1/health")
@Tag(name = "Health", description = "Service and database availability endpoints")
public class HealthController {

    private final Clock clock;
    private final JdbcTemplate jdbcTemplate;

    public HealthController(Clock clock, JdbcTemplate jdbcTemplate) {
        this.clock = clock;
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping
    @Operation(summary = "Check API and database readiness")
    public ResponseEntity<HealthResponse> getHealth() {
        boolean dbReady = isDatabaseReady();
        String dbState = dbReady ? "UP" : "DOWN";
        String overall = dbReady ? "UP" : "DEGRADED";
        HealthResponse body = new HealthResponse(
                overall,
                "meshrescue-rescue-api",
                true,
                dbState,
                clock.instant());
        return ResponseEntity
                .status(dbReady ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(body);
    }

    private boolean isDatabaseReady() {
        try {
            Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return result != null && result == 1;
        } catch (Exception ex) {
            return false;
        }
    }
}
