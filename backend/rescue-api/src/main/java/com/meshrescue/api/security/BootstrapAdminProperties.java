package com.meshrescue.api.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "meshrescue.security.bootstrap-admin")
public record BootstrapAdminProperties(
        String email,
        String password) {
}
