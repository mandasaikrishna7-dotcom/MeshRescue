package com.meshrescue.api.security;

import com.meshrescue.api.audit.AuditService;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class InitialAdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(InitialAdminBootstrap.class);
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final BootstrapAdminProperties properties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final Clock clock;

    public InitialAdminBootstrap(
            BootstrapAdminProperties properties,
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            AuditService auditService,
            Clock clock) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String rawEmail = properties.email();
        String rawPassword = properties.password();
        boolean hasEmail = rawEmail != null && !rawEmail.isBlank();
        boolean hasPassword = rawPassword != null && !rawPassword.isBlank();

        if (!hasEmail && !hasPassword) {
            log.info("Initial admin bootstrap skipped: bootstrap-admin env vars not set.");
            return;
        }
        if (!hasEmail || !hasPassword) {
            throw new IllegalStateException(
                    "Both MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL and MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD must be provided together.");
        }
        if (rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException(
                    "MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }

        String normalizedEmail = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (userRepository.findByEmailIgnoreCase(normalizedEmail).isPresent()) {
            log.info("Initial admin bootstrap skipped: user already provisioned.");
            return;
        }

        Instant now = clock.instant();
        UserEntity admin = userRepository.save(new UserEntity(
                UUID.randomUUID(),
                normalizedEmail,
                passwordEncoder.encode(rawPassword),
                UserRole.ADMIN,
                true,
                now,
                now));
        auditService.recordEvent("system", "ADMIN_BOOTSTRAPPED", "user", admin.getId().toString());
        log.info("Initial ADMIN account provisioned via environment configuration.");
    }
}
