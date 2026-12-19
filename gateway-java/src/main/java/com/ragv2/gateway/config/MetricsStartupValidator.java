package com.ragv2.gateway.config;

import org.springframework.stereotype.Component;

@Component
public class MetricsStartupValidator {

    public MetricsStartupValidator(MetricsProperties metrics, SecurityProperties security) {
        validate(metrics, security);
    }

    public static void validate(MetricsProperties metrics, SecurityProperties security) {
        if (metrics == null || security == null) {
            return;
        }
        String token = metrics.token() == null ? "" : metrics.token();
        if (metrics.enabled() && !security.isLocalExposure() && token.isBlank()) {
            throw new IllegalStateException(
                    "RAG_METRICS_TOKEN is required when metrics are enabled "
                            + "and RAG_EXPOSURE is not local.");
        }
    }
}
