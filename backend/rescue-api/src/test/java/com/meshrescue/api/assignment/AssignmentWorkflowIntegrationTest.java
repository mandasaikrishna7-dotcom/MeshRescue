package com.meshrescue.api.assignment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshrescue.api.audit.AuditEventRepository;
import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencySeverity;
import com.meshrescue.api.responder.ResponderProfileRepository;
import com.meshrescue.api.security.CreateUserRequest;
import com.meshrescue.api.security.LoginRequest;
import com.meshrescue.api.security.RegisterRequest;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AssignmentWorkflowIntegrationTest {

    private static final String EPHEMERAL_SECRET = generateSecret();
    private static final String ADMIN_EMAIL = "assign-admin@meshrescue.org";
    private static final String ADMIN_PASSWORD = "AdminAssignPass!2027";

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("meshrescue.security.jwt.secret", () -> EPHEMERAL_SECRET);
        registry.add("meshrescue.security.bootstrap-admin.email", () -> ADMIN_EMAIL);
        registry.add("meshrescue.security.bootstrap-admin.password", () -> ADMIN_PASSWORD);
    }

    private static String generateSecret() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private VolunteerResponseHistoryRepository historyRepository;
    @Autowired private VolunteerAssignmentRepository assignmentRepository;
    @Autowired private AuditEventRepository auditEventRepository;
    @Autowired private SyncReceiptRepository syncReceiptRepository;
    @Autowired private EmergencyRecordRepository emergencyRecordRepository;
    @Autowired private ResponderProfileRepository responderProfileRepository;
    @Autowired private UserRepository userRepository;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        historyRepository.deleteAll();
        assignmentRepository.deleteAll();
        auditEventRepository.deleteAll();
        syncReceiptRepository.deleteAll();
        emergencyRecordRepository.deleteAll();
        responderProfileRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> !ADMIN_EMAIL.equalsIgnoreCase(u.getEmail()))
                .forEach(userRepository::delete);

        MvcResult adminLogin = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(ADMIN_EMAIL, ADMIN_PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        adminToken = objectMapper.readTree(adminLogin.getResponse().getContentAsString())
                .get("accessToken").asText();
    }

    @Test
    void fullAssignmentAcceptProgressResolveAndCitizenTrackingWorkflow() throws Exception {
        // 1. Register citizen & sync SOS emergency
        MvcResult citReg = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new RegisterRequest("cit-assign@meshrescue.org", "CitizenPass!2027"))))
                .andExpect(status().isCreated())
                .andReturn();
        String citizenJwt = objectMapper.readTree(citReg.getResponse().getContentAsString())
                .get("accessToken").asText();

        UUID originMsgId = UUID.randomUUID();
        MvcResult syncRes = mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new EmergencySyncRequest(
                                originMsgId,
                                "dev-citizen-001",
                                EmergencyCategory.MEDICAL,
                                EmergencySeverity.CRITICAL,
                                2,
                                "South Harbor",
                                null,
                                null,
                                "Cardiac emergency near pier",
                                Instant.parse("2027-01-02T09:00:00Z")))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID emergencyId = UUID.fromString(
                objectMapper.readTree(syncRes.getResponse().getContentAsString()).get("emergencyId").asText());

        // 2. Admin provisions two volunteers; vol1 stays unavailable initially, vol2 becomes available
        UUID vol1Id = createUser("vol1@meshrescue.org", "VolunteerPass!1", UserRole.VOLUNTEER);
        UUID vol2Id = createUser("vol2@meshrescue.org", "VolunteerPass!2", UserRole.VOLUNTEER);
        String vol1Jwt = login("vol1@meshrescue.org", "VolunteerPass!1");
        String vol2Jwt = login("vol2@meshrescue.org", "VolunteerPass!2");

        // Admin cannot assign unavailable vol1 -> 409 Conflict
        mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, vol1Id, "Attempt unavailable"))))
                .andExpect(status().isConflict());

        // Citizen and Volunteer cannot assign volunteers -> 403 Forbidden
        mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, vol2Id, "Unauthorized"))))
                .andExpect(status().isForbidden());

        // Vol2 marks self available
        mockMvc.perform(put("/api/v1/volunteers/me/availability")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new UpdateVolunteerAvailabilityRequest(true, "First Aid,Triage"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true));

        // Admin assigns available vol2 -> 201 Created
        MvcResult assignRes = mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, vol2Id, "Closest ambulance unit"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assignmentStatus").value("ASSIGNED"))
                .andExpect(jsonPath("$.volunteerEmail").value("vol2@meshrescue.org"))
                .andReturn();
        UUID assignmentId = UUID.fromString(
                objectMapper.readTree(assignRes.getResponse().getContentAsString()).get("id").asText());

        // Duplicate assignment attempt prevented -> 409 Conflict
        mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, vol2Id, "Duplicate"))))
                .andExpect(status().isConflict());

        // Other volunteer (vol1) cannot respond to vol2's assignment -> 403 Forbidden
        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.ACCEPTED, "Hijack", UUID.randomUUID(), null))))
                .andExpect(status().isForbidden());

        // Vol2 cannot skip directly from ASSIGNED -> EN_ROUTE -> 409 Conflict
        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.EN_ROUTE, "Skip", UUID.randomUUID(), null))))
                .andExpect(status().isConflict());

        // Vol2 sees assignment on /api/v1/assignments/me
        mockMvc.perform(get("/api/v1/assignments/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(assignmentId.toString()))
                .andExpect(jsonPath("$[0].emergency.locationNote").value("South Harbor"));

        // Vol2 transitions: ACCEPTED -> EN_ROUTE -> ARRIVED -> RESOLVED (including offline idempotent retry)
        UUID acceptEventId = UUID.randomUUID();
        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.ACCEPTED, "Heading out", acceptEventId, Instant.now()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignmentStatus").value("ACCEPTED"))
                .andExpect(jsonPath("$.emergency.emergencyStatus").value("ACKNOWLEDGED"));

        // Idempotent replay with same clientEventId returns 200 without duplicating history
        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.ACCEPTED, "Heading out", acceptEventId, Instant.now()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.history.length()").value(2));

        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.EN_ROUTE, "On highway", UUID.randomUUID(), null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignmentStatus").value("EN_ROUTE"))
                .andExpect(jsonPath("$.emergency.emergencyStatus").value("IN_PROGRESS"));

        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.ARRIVED, "On scene", UUID.randomUUID(), null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignmentStatus").value("ARRIVED"))
                .andExpect(jsonPath("$.emergency.emergencyStatus").value("IN_PROGRESS"));

        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + vol2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.RESOLVED, "Patient stabilized", UUID.randomUUID(), null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignmentStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.emergency.emergencyStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.history.length()").value(5));

        // Citizen checks /api/v1/sync/status/{originMessageId} and sees assigned volunteer & response status
        mockMvc.perform(get("/api/v1/sync/status/{msgId}", originMsgId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.emergencyStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.assignmentStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.assignedVolunteerEmail").value("vol2@meshrescue.org"))
                .andExpect(jsonPath("$.responseHistory.length()").value(5));

        // Admin views emergency detail with activeAssignment summary
        mockMvc.perform(get("/api/v1/emergencies/{id}", emergencyId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.emergencyStatus").value("RESOLVED"))
                .andExpect(jsonPath("$.activeAssignment.volunteerEmail").value("vol2@meshrescue.org"))
                .andExpect(jsonPath("$.activeAssignment.assignmentStatus").value("RESOLVED"));

        assertThat(historyRepository.count()).isEqualTo(5L);
    }

    @Test
    void rejectionFreesEmergencyForReassignmentByAdmin() throws Exception {
        String citJwt = registerCitizen("cit-reject@meshrescue.org", "CitizenPass!2027");
        UUID msgId = UUID.randomUUID();
        MvcResult syncRes = mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new EmergencySyncRequest(
                                msgId, "dev-cit-2", EmergencyCategory.RESCUE, EmergencySeverity.HIGH, 1,
                                "Tunnel Exit", null, null, "Blocked exit", null))))
                .andReturn();
        UUID emergencyId = UUID.fromString(
                objectMapper.readTree(syncRes.getResponse().getContentAsString()).get("emergencyId").asText());

        UUID volAId = createUser("vola@meshrescue.org", "VolunteerPass!A", UserRole.VOLUNTEER);
        UUID volBId = createUser("volb@meshrescue.org", "VolunteerPass!B", UserRole.VOLUNTEER);
        String volAJwt = login("vola@meshrescue.org", "VolunteerPass!A");
        String volBJwt = login("volb@meshrescue.org", "VolunteerPass!B");

        mockMvc.perform(put("/api/v1/volunteers/me/availability")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateVolunteerAvailabilityRequest(true, "Rescue"))))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/volunteers/me/availability")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volBJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpdateVolunteerAvailabilityRequest(true, "Rescue"))))
                .andExpect(status().isOk());

        MvcResult assignARes = mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, volAId, "First dispatch"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID assignAId = UUID.fromString(
                objectMapper.readTree(assignARes.getResponse().getContentAsString()).get("id").asText());

        // VolA rejects assignment -> REJECTED clears active lock
        mockMvc.perform(post("/api/v1/assignments/{id}/respond", assignAId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new VolunteerRespondRequest(AssignmentStatus.REJECTED, "Out of fuel", UUID.randomUUID(), null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.assignmentStatus").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("Out of fuel"));

        // Admin reassigns to VolB cleanly
        mockMvc.perform(post("/api/v1/assignments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateAssignmentRequest(emergencyId, volBId, "Reassigned dispatch"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.volunteerEmail").value("volb@meshrescue.org"))
                .andExpect(jsonPath("$.assignmentStatus").value("ASSIGNED"));
    }

    private UUID createUser(String email, String password, UserRole role) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/auth/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateUserRequest(email, password, role))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
        return UUID.fromString(node.get("userId").asText());
    }

    private String registerCitizen(String email, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new RegisterRequest(email, password))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private String login(String email, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(email, password))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }
}
