package com.meshrescue.api.security;

import com.meshrescue.api.audit.AuditService;
import com.meshrescue.api.common.AuthenticationFailedException;
import com.meshrescue.api.common.ConflictException;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final JwtProperties jwtProperties;
    private final AuditService auditService;
    private final Clock clock;
    private final String dummyBcryptHash;

    public AuthService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtTokenService jwtTokenService,
            JwtProperties jwtProperties,
            AuditService auditService,
            Clock clock) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.jwtProperties = jwtProperties;
        this.auditService = auditService;
        this.clock = clock;
        this.dummyBcryptHash = passwordEncoder.encode("meshrescue-timing-mitigation-placeholder");
    }

    @Transactional
    public AuthTokenResponse login(LoginRequest request) {
        String normalizedEmail = normalizeEmail(request.email());
        UserEntity user = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);

        if (user == null) {
            passwordEncoder.matches(request.password(), dummyBcryptHash);
            auditService.recordEvent("anonymous", "AUTH_LOGIN_FAILED", "user", normalizedEmail);
            throw new AuthenticationFailedException("Invalid email or password");
        }

        boolean passwordMatches = passwordEncoder.matches(request.password(), user.getPasswordHash());
        if (!passwordMatches || !user.isEnabled()) {
            auditService.recordEvent(user.getId().toString(), "AUTH_LOGIN_FAILED", "user", user.getId().toString());
            throw new AuthenticationFailedException("Invalid email or password");
        }

        auditService.recordEvent(user.getId().toString(), "AUTH_LOGIN_SUCCESS", "user", user.getId().toString());
        return issueTokenForUser(user);
    }

    @Transactional
    public AuthTokenResponse registerCitizen(RegisterRequest request) {
        String normalizedEmail = normalizeEmail(request.email());
        if (userRepository.findByEmailIgnoreCase(normalizedEmail).isPresent()) {
            throw new ConflictException("An account with this email is already registered");
        }

        Instant now = clock.instant();
        UserEntity created = userRepository.save(new UserEntity(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                UserRole.CITIZEN,
                true,
                now,
                now));

        auditService.recordEvent(created.getId().toString(), "AUTH_CITIZEN_REGISTERED", "user", created.getId().toString());
        return issueTokenForUser(created);
    }

    @Transactional
    public UserProfileResponse createUser(CreateUserRequest request, String actorId) {
        String normalizedEmail = normalizeEmail(request.email());
        if (userRepository.findByEmailIgnoreCase(normalizedEmail).isPresent()) {
            throw new ConflictException("An account with this email already exists");
        }

        Instant now = clock.instant();
        UserEntity created = userRepository.save(new UserEntity(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(request.password()),
                request.role(),
                true,
                now,
                now));

        auditService.recordEvent(actorId, "ADMIN_USER_CREATED", "user", created.getId().toString());
        return new UserProfileResponse(created.getId(), created.getEmail(), created.getRole(), created.isEnabled());
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getCurrentUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AuthenticationFailedException("Authentication required");
        }
        String subject = authentication.getName();
        try {
            UUID userId = UUID.fromString(subject);
            UserEntity user = userRepository.findById(userId)
                    .orElseThrow(() -> new AuthenticationFailedException("Authenticated account no longer exists"));
            if (!user.isEnabled()) {
                throw new AuthenticationFailedException("Authenticated account is disabled");
            }
            return new UserProfileResponse(user.getId(), user.getEmail(), user.getRole(), user.isEnabled());
        } catch (IllegalArgumentException notUuid) {
            UserRole role = authentication.getAuthorities().stream()
                    .map(GrantedAuthority::getAuthority)
                    .filter(a -> a.startsWith("ROLE_"))
                    .map(a -> UserRole.valueOf(a.substring("ROLE_".length())))
                    .findFirst()
                    .orElse(UserRole.CITIZEN);
            return new UserProfileResponse(null, subject, role, true);
        }
    }

    private AuthTokenResponse issueTokenForUser(UserEntity user) {
        long expiresIn = Math.max(60L, jwtProperties.expirationSeconds());
        Instant expiresAt = clock.instant().plusSeconds(expiresIn);
        String token = jwtTokenService.issueToken(user.getId().toString(), user.getRole());
        return new AuthTokenResponse(
                token,
                "Bearer",
                expiresIn,
                expiresAt,
                user.getId(),
                user.getEmail(),
                user.getRole());
    }

    private static String normalizeEmail(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
