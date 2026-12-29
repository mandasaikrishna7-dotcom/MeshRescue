package com.meshrescue.api.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "meshrescue.security.jwt")
public record JwtProperties(
        String secret,
        long expirationSeconds,
        String issuer) {
}
