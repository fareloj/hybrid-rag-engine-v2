package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag.limits")
public record LimitsProperties(
        int maxQueryChars,
        int maxJsonBytes,
        int maxIngestJsonBytes,
        int maxDocIds,
        int maxConcurrentIngests,
        int rateLimitQueryPerMinute,
        int rateLimitIngestPerMinute,
        int rateLimitAuthFailuresPerMinute
) {
    @ConstructorBinding
    public LimitsProperties {
        if (maxQueryChars <= 0) {
            maxQueryChars = 4000;
        }
        if (maxJsonBytes <= 0) {
            maxJsonBytes = 65536;
        }
        if (maxIngestJsonBytes <= 0) {
            maxIngestJsonBytes = 21 * 1024 * 1024;
        }
        if (maxDocIds <= 0) {
            maxDocIds = 100;
        }
        if (maxConcurrentIngests <= 0) {
            maxConcurrentIngests = 1;
        }
        if (rateLimitQueryPerMinute <= 0) {
            rateLimitQueryPerMinute = 60;
        }
        if (rateLimitIngestPerMinute <= 0) {
            rateLimitIngestPerMinute = 10;
        }
        if (rateLimitAuthFailuresPerMinute <= 0) {
            rateLimitAuthFailuresPerMinute = 30;
        }
    }

    public LimitsProperties() {
        this(0, 0, 0, 0, 0, 0, 0, 0);
    }
}
