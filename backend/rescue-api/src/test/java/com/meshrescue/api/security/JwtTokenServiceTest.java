package com.meshrescue.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class JwtTokenServiceTest {

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void issueAndValidateToken_succeedsForValidTokenAndRejectsTamperedOrExpired() {
        String secret = randomSecret();
        Instant now = Instant.parse("2026-12-29T12:00:00Z");
        JwtTokenService issuer = new JwtTokenService(
                new JwtProperties(secret, 300L, "meshrescue-rescue-api"),
                Clock.fixed(now, ZoneOffset.UTC));

        String token = issuer.issueToken("user-123", UserRole.VOLUNTEER);
        JwtTokenService.AuthenticatedPrincipal principal = issuer.parseAndValidate(token).orElseThrow();
        assertThat(principal.subjectId()).isEqualTo("user-123");
        assertThat(principal.role()).isEqualTo(UserRole.VOLUNTEER);

        assertThat(issuer.parseAndValidate(token + "tamper")).isEmpty();

        JwtTokenService futureClockVerifier = new JwtTokenService(
                new JwtProperties(secret, 300L, "meshrescue-rescue-api"),
                Clock.fixed(now.plusSeconds(600), ZoneOffset.UTC));
        assertThat(futureClockVerifier.parseAndValidate(token)).isEmpty();
    }

    @Test
    void missingOrWeakSecret_failsClosed() {
        JwtTokenService unconfigured = new JwtTokenService(
                new JwtProperties("", 300L, "meshrescue-rescue-api"),
                Clock.systemUTC());
        assertThatThrownBy(() -> unconfigured.issueToken("user-1", UserRole.CITIZEN))
                .isInstanceOf(IllegalStateException.class);
        assertThat(unconfigured.parseAndValidate("any.jwt.token")).isEmpty();
    }
}
