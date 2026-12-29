package com.meshrescue.api.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

@Service
public class JwtTokenService {

    private static final int MIN_SECRET_BYTES = 32;
    private static final String ROLE_CLAIM = "role";

    private final JwtProperties properties;
    private final Clock clock;

    public JwtTokenService(JwtProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public String issueToken(String subjectId, UserRole role) {
        SecretKey key = requireSigningKey();
        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(Math.max(60L, properties.expirationSeconds()));
        return Jwts.builder()
                .subject(subjectId)
                .issuer(properties.issuer())
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiresAt))
                .claim(ROLE_CLAIM, role.name())
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    public Optional<AuthenticatedPrincipal> parseAndValidate(String token) {
        if (token == null || token.isBlank() || !hasConfiguredSecret()) {
            return Optional.empty();
        }
        try {
            SecretKey key = requireSigningKey();
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(properties.issuer())
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            String subject = claims.getSubject();
            String rawRole = claims.get(ROLE_CLAIM, String.class);
            if (subject == null || subject.isBlank() || rawRole == null || rawRole.isBlank()) {
                return Optional.empty();
            }
            UserRole role = UserRole.valueOf(rawRole);
            return Optional.of(new AuthenticatedPrincipal(subject, role));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private boolean hasConfiguredSecret() {
        String raw = properties.secret();
        return raw != null && raw.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES;
    }

    private SecretKey requireSigningKey() {
        String raw = properties.secret();
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("MESHRESCUE_JWT_SECRET is not configured");
        }
        byte[] keyBytes = raw.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("MESHRESCUE_JWT_SECRET must be at least 32 bytes");
        }
        return Keys.hmacShaKeyFor(keyBytes);
    }

    public record AuthenticatedPrincipal(String subjectId, UserRole role) {
    }
}
