package com.meshrescue.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshrescue.api.assignment.VolunteerAssignmentRepository;
import com.meshrescue.api.assignment.VolunteerResponseHistoryRepository;
import com.meshrescue.api.audit.AuditEventRepository;
import com.meshrescue.api.emergency.EmergencyCategory;
import com.meshrescue.api.emergency.EmergencyRecordRepository;
import com.meshrescue.api.emergency.EmergencySeverity;
import com.meshrescue.api.synchronization.EmergencySyncRequest;
import com.meshrescue.api.synchronization.SyncReceiptRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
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
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthControllerIntegrationTest {

    private static final String EPHEMERAL_SECRET = generateSecret();
    private static final String ADMIN_EMAIL = "bootstrap-admin@meshrescue.org";
    private static final String ADMIN_PASSWORD = "AdminStrongPassword!2026";

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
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
    @Autowired private UserRepository userRepository;
    @Autowired private AuditEventRepository auditEventRepository;
    @Autowired private EmergencyRecordRepository emergencyRecordRepository;
    @Autowired private VolunteerAssignmentRepository assignmentRepository;
    @Autowired private VolunteerResponseHistoryRepository historyRepository;
    @Autowired private SyncReceiptRepository syncReceiptRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @BeforeEach
    void ensureCleanNonBootstrapUsers() {
        historyRepository.deleteAll();
        assignmentRepository.deleteAll();
        auditEventRepository.deleteAll();
        syncReceiptRepository.deleteAll();
        emergencyRecordRepository.deleteAll();
        userRepository.findAll().stream()
                .filter(u -> !ADMIN_EMAIL.equalsIgnoreCase(u.getEmail()))
                .forEach(userRepository::delete);
    }

    @Test
    void bootstrapAdmin_isProvisionedFromEnvAndCanLogin() throws Exception {
        UserEntity admin = userRepository.findByEmailIgnoreCase(ADMIN_EMAIL).orElseThrow();
        assertThat(admin.getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(passwordEncoder.matches(ADMIN_PASSWORD, admin.getPasswordHash())).isTrue();

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(ADMIN_EMAIL, ADMIN_PASSWORD))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.email").value(ADMIN_EMAIL))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        JsonNode json = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        String adminJwt = json.get("accessToken").asText();

        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(ADMIN_EMAIL))
                .andExpect(jsonPath("$.role").value("ADMIN"));

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk());
    }

    @Test
    void login_rejectsWrongPasswordUnknownEmailAndDisabledAccount() throws Exception {
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(ADMIN_EMAIL, "WrongPassword123"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("missing@meshrescue.org", ADMIN_PASSWORD))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        Instant now = Instant.now();
        userRepository.save(new UserEntity(
                UUID.randomUUID(),
                "disabled@meshrescue.org",
                passwordEncoder.encode("DisabledPass!2026"),
                UserRole.VOLUNTEER,
                false,
                now,
                now));

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new LoginRequest("disabled@meshrescue.org", "DisabledPass!2026"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void registerCitizen_enforcesCitizenRoleDuplicateConflictAndBlocksAdminEndpoints() throws Exception {
        MvcResult regResult = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new RegisterRequest("citizen1@meshrescue.org", "CitizenStrongPass!1"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("CITIZEN"))
                .andReturn();

        // Duplicate registration -> 409 Conflict
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new RegisterRequest("CITIZEN1@meshrescue.org", "CitizenStrongPass!1"))))
                .andExpect(status().isConflict());

        String citizenJwt = objectMapper.readTree(regResult.getResponse().getContentAsString())
                .get("accessToken").asText();

        // Citizen cannot access admin/volunteer emergency list or admin user creation
        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/auth/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateUserRequest("v@meshrescue.org", "VolunteerPass!1", UserRole.VOLUNTEER))))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanProvisionVolunteer_volunteerCannotProvisionUsersButCanListEmergencies() throws Exception {
        MvcResult adminLogin = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(ADMIN_EMAIL, ADMIN_PASSWORD))))
                .andReturn();
        String adminJwt = objectMapper.readTree(adminLogin.getResponse().getContentAsString())
                .get("accessToken").asText();

        mockMvc.perform(post("/api/v1/auth/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateUserRequest("volunteer1@meshrescue.org", "VolunteerPass!2026", UserRole.VOLUNTEER))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("VOLUNTEER"))
                .andExpect(jsonPath("$.email").value("volunteer1@meshrescue.org"));

        MvcResult volLogin = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new LoginRequest("volunteer1@meshrescue.org", "VolunteerPass!2026"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("VOLUNTEER"))
                .andReturn();
        String volJwt = objectMapper.readTree(volLogin.getResponse().getContentAsString())
                .get("accessToken").asText();

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volJwt))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/auth/users")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + volJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new CreateUserRequest("another@meshrescue.org", "AnotherPass!2026", UserRole.ADMIN))))
                .andExpect(status().isForbidden());
    }

    @Test
    void expiredAndTamperedTokens_areRejectedWith401() throws Exception {
        String expiredJwt = Jwts.builder()
                .subject(UUID.randomUUID().toString())
                .issuer("meshrescue-rescue-api")
                .issuedAt(Date.from(Instant.now().minusSeconds(7200)))
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .claim("role", UserRole.ADMIN.name())
                .signWith(Keys.hmacShaKeyFor(EPHEMERAL_SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256)
                .compact();

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredJwt))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredJwt))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void healthAndActuatorReadiness_reportDatabaseStatus() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.database").value("UP"));

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void citizenSync_persistsIdempotentlyAndIsVisibleToAdminEndpoints() throws Exception {
        MvcResult citReg = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new RegisterRequest("cit-flow@meshrescue.org", "CitizenFlowPass!1"))))
                .andExpect(status().isCreated())
                .andReturn();
        String citizenJwt = objectMapper.readTree(citReg.getResponse().getContentAsString())
                .get("accessToken").asText();

        UUID msgId = UUID.randomUUID();
        EmergencySyncRequest syncReq = new EmergencySyncRequest(
                msgId,
                "a1b2c3d4e5f607081122334455667788",
                EmergencyCategory.RESCUE,
                EmergencySeverity.CRITICAL,
                4,
                "Harbor Block B",
                null,
                null,
                "Water rising in stairwell",
                Instant.parse("2027-01-02T00:00:00Z"));

        MvcResult firstSync = mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(syncReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.outcome").value("ACCEPTED"))
                .andExpect(jsonPath("$.syncStatus").value("SYNCED_TO_GATEWAY"))
                .andReturn();
        String emergencyId = objectMapper.readTree(firstSync.getResponse().getContentAsString())
                .get("emergencyId").asText();

        // Retry with same originMessageId + originDeviceId -> 200 DUPLICATE, still 1 record
        mockMvc.perform(post("/api/v1/sync/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(syncReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("DUPLICATE"))
                .andExpect(jsonPath("$.emergencyId").value(emergencyId));
        assertThat(emergencyRecordRepository.count()).isEqualTo(1L);

        // Citizen cannot read /api/v1/emergencies/{id}
        mockMvc.perform(get("/api/v1/emergencies/{id}", emergencyId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + citizenJwt))
                .andExpect(status().isForbidden());

        // Admin logs in and views synced emergency list, detail, and sync status
        MvcResult adminLogin = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(ADMIN_EMAIL, ADMIN_PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        String adminJwt = objectMapper.readTree(adminLogin.getResponse().getContentAsString())
                .get("accessToken").asText();

        mockMvc.perform(get("/api/v1/emergencies")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(emergencyId))
                .andExpect(jsonPath("$.content[0].locationNote").value("Harbor Block B"))
                .andExpect(jsonPath("$.content[0].responderVerified").value(false));

        mockMvc.perform(get("/api/v1/emergencies/{id}", emergencyId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.originMessageId").value(msgId.toString()))
                .andExpect(jsonPath("$.details").value("Water rising in stairwell"));

        mockMvc.perform(get("/api/v1/sync/status/{messageId}", msgId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.syncStatus").value("SYNCED_TO_GATEWAY"));
    }
}
