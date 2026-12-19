package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag.metrics")
public record MetricsProperties(
        boolean enabled,
        String token
) {
    @ConstructorBinding
    public MetricsProperties {
        token = token == null ? "" : token.trim();
        if (!token.isEmpty()) {
            if (token.length() < 16 || token.length() > 256) {
                throw new IllegalArgumentException(
                        "RAG_METRICS_TOKEN must be between 16 and 256 characters long.");
            }
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                    throw new IllegalArgumentException(
                            "RAG_METRICS_TOKEN must not contain whitespace or control characters.");
                }
            }
        }
    }

    @Override
    public String toString() {
        // Never include raw token material (secret).
        return "MetricsProperties[enabled=" + enabled
                + ", tokenPresent=" + (token != null && !token.isEmpty()) + "]";
    }
}
