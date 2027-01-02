package com.meshrescue.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshrescue.api.assignment.VolunteerAssignmentRepository;
import com.meshrescue.api.assignment.VolunteerResponseHistoryRepository;
import com.meshrescue.api.audit.AuditEventRepository;
import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencySeverity;
import com.meshrescue.api.emergency.EmergencyStatus;
import com.meshrescue.api.responder.ResponderProfileEntity;
import com.meshrescue.api.responder.ResponderProfileRepository;
import com.meshrescue.api.responder.ResponderVerificationStatus;
import com.meshrescue.api.security.JwtTokenService;
import com.meshrescue.api.security.UserEntity;
import com.meshrescue.api.security.UserRepository;
import com.meshrescue.api.security.UserRole;
import com.meshrescue.api.synchronization.EmergencySyncRequest;
import com.meshrescue.api.synchronization.SyncReceiptRepository;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RescueApiIntegrationTest {

    private static final String EPHEMERAL_TEST_JWT_SECRET = generateEphemeralSecret();

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("meshrescue.security.jwt.secret", () -> EPHEMERAL_TEST_JWT_SECRET);
    }

    private static String generateEphemeralSecret() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private EmergencyRecordRepository emergencyRecordRepository;
    @Autowired private VolunteerAssignmentRepository assignmentRepository;
    @Autowired private VolunteerResponseHistoryRepository historyRepository;
    @Autowired private SyncReceiptRepository syncReceiptRepository;
    @Autowired private AuditEventRepository auditEventRepository;
    @Autowired private ResponderProfileRepository responderProfileRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private String citizenToken;
    private String volunteerToken;
    private String adminToken;

    @BeforeEach
    void setUp() {
        historyRepository.deleteAll();
        assignmentRepository.deleteAll();
        auditEventRepository.deleteAll();
        syncReceiptRepository.deleteAll();
        emergencyRecordRepository.deleteAll();
        responderProfileRepository.deleteAll();
        userRepository.deleteAll();

        citizenToken = jwtTokenService.issueToken("citizen-user-1", UserRole.CITIZEN);
        volunteerToken = jwtTokenService.issueToken("volunteer-user-1", UserRole.VOLUNTEER);
        adminToken = jwtTokenService.issueToken("admin-user-1", UserRole.ADMIN);
    }

    @Test
    void healthEndpoint_isPublicAndReportsOfflineFirstPrimary() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("meshrescue-rescue-api"))
                .andExpect(jsonPath("$.offlineFirstPrimary").value(true));
    }

    @Test
    void protectedEndpoints_rejectUnauthenticatedRequestsWith401() throws Exception {
        mockMvc.perform(get("/api/v1/emergencies"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(get("/api/v1/emergencies/{id}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/sync/status/{messageId}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void roleBasedAccess_restrictsEmergencyQueriesToVolunteerAndAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volunteerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray());

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray());
    }

    @Test
    void syncEmergencies_isIdempotentPreservesTrustBoundaryAndSupportsFiltering() throws Exception {
        UUID msgId = UUID.randomUUID();
        EmergencySyncRequest request = new EmergencySyncRequest(
                msgId,
                "device-alpha-01",
                EmergencyCategory.MEDICAL,
                EmergencySeverity.CRITICAL,
                3,
                "Harbor Pier 4",
                37.7749,
                -122.4194,
                "Oxygen supply depleted on upper deck",
                Instant.parse("2026-12-29T10:00:00Z"));

        // 1. First sync succeeds -> 201 ACCEPTED, emergencyStatus stays SAVED_LOCALLY, responderVerified=false
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.outcome").value("ACCEPTED"))
                .andExpect(jsonPath("$.syncStatus").value("SYNCED_TO_GATEWAY"))
                .andExpect(jsonPath("$.emergencyStatus").value(EmergencyStatus.SAVED_LOCALLY.name()))
                .andExpect(jsonPath("$.responderVerified").value(false));

        // 2. Duplicate sync with same (originMessageId, originDeviceId) -> 200 DUPLICATE, still 1 record
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("DUPLICATE"))
                .andExpect(jsonPath("$.syncStatus").value("SYNCED_TO_GATEWAY"))
                .andExpect(jsonPath("$.responderVerified").value(false));

        assertThat(emergencyRecordRepository.count()).isEqualTo(1L);
        assertThat(syncReceiptRepository.count()).isEqualTo(1L);
        assertThat(auditEventRepository.count()).isGreaterThanOrEqualTo(2L);

        // 3. Conflicting sync using same originMessageId from different device -> 409 Conflict
        EmergencySyncRequest conflicting = new EmergencySyncRequest(
                msgId,
                "rogue-device-99",
                EmergencyCategory.MEDICAL,
                EmergencySeverity.CRITICAL,
                3,
                "Harbor Pier 4",
                null,
                null,
                "Spoofed duplicate origin",
                null);
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(conflicting)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        // 4. Sync status endpoint returns gateway receipt
        mockMvc.perform(get("/api/v1/sync/status/{messageId}", msgId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messageId").value(msgId.toString()))
                .andExpect(jsonPath("$.syncStatus").value("SYNCED_TO_GATEWAY"))
                .andExpect(jsonPath("$.responderVerified").value(false));

        // 5. Volunteer filters emergencies and fetches by ID
        UUID emergencyId = emergencyRecordRepository.findAll().getFirst().getId();
        mockMvc.perform(get("/api/v1/emergencies")
                        .param("severity", "CRITICAL")
                        .param("category", "MEDICAL")
                        .param("status", "SAVED_LOCALLY")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volunteerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(emergencyId.toString()))
                .andExpect(jsonPath("$.content[0].responderVerified").value(false));

        mockMvc.perform(get("/api/v1/emergencies/{id}", emergencyId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(emergencyId.toString()));
    }

    @Test
    void invalidSyncPayloadsAndMissingResources_returnStructuredErrorsWithoutStackTraces() throws Exception {
        // Missing required fields & invalid bounds
        String badPayload = """
                {
                  "originMessageId": null,
                  "originDeviceId": "",
                  "category": "MEDICAL",
                  "severity": "CRITICAL",
                  "affectedPeople": 0,
                  "details": ""
                }
                """;
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.validationErrors").isNotEmpty())
                .andExpect(jsonPath("$.message", not(containsString("Exception"))));

        // Malformed JSON
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Partial coordinates (latitude without longitude)
        EmergencySyncRequest partialCoords = new EmergencySyncRequest(
                UUID.randomUUID(),
                "device-alpha-02",
                EmergencyCategory.HAZARD,
                EmergencySeverity.HIGH,
                1,
                "Bridge",
                45.0,
                null,
                "Downed power lines",
                null);
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(partialCoords)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Missing emergency & missing sync status -> 404
        mockMvc.perform(get("/api/v1/emergencies/{id}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volunteerToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        mockMvc.perform(get("/api/v1/sync/status/{messageId}", UUID.randomUUID())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void usersAndResponderProfiles_persistWithBcryptHashAndFlywaySchema() {
        Instant now = Instant.now();
        UUID userId = UUID.randomUUID();
        String hash = passwordEncoder.encode("StrongOfflinePass!2026");

        UserEntity user = userRepository.save(new UserEntity(
                userId,
                "responder@meshrescue.org",
                hash,
                UserRole.VOLUNTEER,
                true,
                now,
                now));
        ResponderProfileEntity profile = responderProfileRepository.save(new ResponderProfileEntity(
                UUID.randomUUID(),
                user.getId(),
                "FIRST_AID,SEARCH_RESCUE",
                true,
                ResponderVerificationStatus.UNVERIFIED,
                now,
                now));

        assertThat(passwordEncoder.matches("StrongOfflinePass!2026", user.getPasswordHash())).isTrue();
        assertThat(responderProfileRepository.findByUserId(userId)).isPresent();
        assertThat(profile.getVerificationStatus()).isEqualTo(ResponderVerificationStatus.UNVERIFIED);
    }
}
