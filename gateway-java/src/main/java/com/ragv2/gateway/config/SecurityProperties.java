package com.ragv2.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

@ConfigurationProperties(prefix = "rag.security")
public record SecurityProperties(
        String authMode,
        String apiKey,
        String apiKeyPrevious,
        String exposure,
        String allowedHosts
) {
    public static final String DEFAULT_AUTH_MODE = "auto";
    public static final String DEFAULT_EXPOSURE = "public";
    public static final String DEFAULT_ALLOWED_HOSTS =
            "localhost,127.0.0.1,[::1],gateway-java,host.docker.internal";

    private static final Logger LOG = LoggerFactory.getLogger(SecurityProperties.class);
    private static final Set<String> VALID_AUTH_MODES = Set.of("auto", "api_key", "off");
    private static final Set<String> LOOPBACK_EXPOSURES =
            Set.of("127.0.0.1", "localhost", "::1", "[::1]", "local");

    @ConstructorBinding
    public SecurityProperties {
        String mode = authMode == null || authMode.isBlank()
                ? DEFAULT_AUTH_MODE
                : authMode.trim().toLowerCase(Locale.ROOT);
        if (!VALID_AUTH_MODES.contains(mode)) {
            throw new IllegalArgumentException(
                    "Invalid RAG_AUTH_MODE. Allowed values: auto, api_key, off."
            );
        }
        authMode = mode;

        exposure = exposure == null || exposure.isBlank()
                ? DEFAULT_EXPOSURE
                : exposure.trim().toLowerCase(Locale.ROOT);
        apiKey = normalizeKey(apiKey, "RAG_API_KEY");
        apiKeyPrevious = normalizeKey(apiKeyPrevious, "RAG_API_KEY_PREVIOUS");
        allowedHosts = allowedHosts == null || allowedHosts.isBlank()
                ? DEFAULT_ALLOWED_HOSTS
                : allowedHosts.trim();

        boolean local = LOOPBACK_EXPOSURES.contains(exposure);
        switch (mode) {
            case "off" -> LOG.warn(
                    "RAG_AUTH_MODE=off: authentication is disabled. Use only for trusted development environments."
            );
            case "api_key" -> {
                if (apiKey == null) {
                    throw new IllegalStateException(
                            "RAG_API_KEY is required when RAG_AUTH_MODE=api_key."
                    );
                }
            }
            default -> {
                if (!local && apiKey == null) {
                    throw new IllegalStateException(
                            "RAG_API_KEY is required when RAG_EXPOSURE=public. "
                                    + "Set RAG_EXPOSURE=local only for loopback-only development."
                    );
                }
            }
        }
    }

    private static String normalizeKey(String raw, String name) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.length() < 32 || raw.length() > 256) {
            throw new IllegalArgumentException(name + " must be between 32 and 256 characters long.");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalArgumentException(name + " must not contain whitespace or control characters.");
            }
        }
        return raw;
    }

    public String effectiveAuthMode() {
        return authMode;
    }

    public boolean isAuthDisabled() {
        return "off".equals(authMode);
    }

    public boolean isLocalExposure() {
        return exposure != null && LOOPBACK_EXPOSURES.contains(exposure);
    }

    public boolean hasAnyKey() {
        return apiKey != null || apiKeyPrevious != null;
    }

    public boolean isAuthRequired() {
        if (isAuthDisabled()) {
            return false;
        }
        if ("api_key".equals(authMode)) {
            return true;
        }
        return isLocalExposure() ? hasAnyKey() : true;
    }

    public Set<String> allowedHostSet() {
        if (allowedHosts == null || allowedHosts.isBlank()) {
            return Set.of();
        }
        Set<String> hosts = new LinkedHashSet<>();
        for (String part : allowedHosts.split(",")) {
            String normalized = part.trim().toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty()) {
                hosts.add(normalized);
            }
        }
        return Collections.unmodifiableSet(hosts);
    }
}
