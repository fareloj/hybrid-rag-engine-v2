package com.ragv2.gateway.config;

import com.ragv2.gateway.security.ApiKeyRegistry;
import org.springframework.stereotype.Component;

@Component
public class SecurityStartupValidator {

    public SecurityStartupValidator(SecurityProperties security, ApiKeyRegistry registry) {
        validate(security, registry);
    }

    public static void validate(SecurityProperties security, ApiKeyRegistry registry) {
        if (registry != null && registry.hasAnyKey()) {
            return;
        }
        if ("api_key".equals(security.effectiveAuthMode())) {
            throw new IllegalStateException("RAG_API_KEY is required when RAG_AUTH_MODE=api_key.");
        }
        if (!security.isAuthDisabled() && !security.isLocalExposure()) {
            throw new IllegalStateException(
                    "RAG_API_KEY is required when RAG_EXPOSURE=public. "
                            + "Set RAG_EXPOSURE=local only for loopback-only development.");
        }
    }
}
