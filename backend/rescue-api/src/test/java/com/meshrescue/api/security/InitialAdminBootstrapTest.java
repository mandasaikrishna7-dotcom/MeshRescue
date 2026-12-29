package com.meshrescue.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.meshrescue.api.audit.AuditService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class InitialAdminBootstrapTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-29T18:00:00Z"), ZoneOffset.UTC);

    @Test
    void skipsWhenNeitherEmailNorPasswordIsSet() {
        UserRepository repo = mock(UserRepository.class);
        AuditService audit = mock(AuditService.class);
        InitialAdminBootstrap runner = new InitialAdminBootstrap(
                new BootstrapAdminProperties("", ""),
                repo,
                new BCryptPasswordEncoder(),
                audit,
                clock);

        runner.run(null);

        verifyNoInteractions(repo);
        verifyNoInteractions(audit);
    }

    @Test
    void failsFastWhenOnlyOneBootstrapPropertyIsProvidedOrPasswordTooShort() {
        UserRepository repo = mock(UserRepository.class);
        AuditService audit = mock(AuditService.class);

        InitialAdminBootstrap partial = new InitialAdminBootstrap(
                new BootstrapAdminProperties("admin@meshrescue.org", ""),
                repo,
                new BCryptPasswordEncoder(),
                audit,
                clock);
        assertThatThrownBy(() -> partial.run(null))
                .isInstanceOf(IllegalStateException.class);

        InitialAdminBootstrap weak = new InitialAdminBootstrap(
                new BootstrapAdminProperties("admin@meshrescue.org", "short"),
                repo,
                new BCryptPasswordEncoder(),
                audit,
                clock);
        assertThatThrownBy(() -> weak.run(null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void isIdempotentWhenAdminAlreadyExists() {
        UserRepository repo = mock(UserRepository.class);
        AuditService audit = mock(AuditService.class);
        when(repo.findByEmailIgnoreCase("admin@meshrescue.org"))
                .thenReturn(Optional.of(mock(UserEntity.class)));

        InitialAdminBootstrap runner = new InitialAdminBootstrap(
                new BootstrapAdminProperties("admin@meshrescue.org", "StrongAdminPass!2026"),
                repo,
                new BCryptPasswordEncoder(),
                audit,
                clock);

        runner.run(null);

        assertThat(repo).isNotNull();
        verifyNoInteractions(audit);
    }
}
