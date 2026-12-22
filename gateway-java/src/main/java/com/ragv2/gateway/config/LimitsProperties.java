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
            throw new IllegalArgumentException("rag.limits.max-query-chars must be positive.");
        }
        if (maxJsonBytes <= 0) {
            throw new IllegalArgumentException("rag.limits.max-json-bytes must be positive.");
        }
        if (maxIngestJsonBytes <= 0) {
            throw new IllegalArgumentException("rag.limits.max-ingest-json-bytes must be positive.");
        }
        if (maxDocIds <= 0) {
            throw new IllegalArgumentException("rag.limits.max-doc-ids must be positive.");
        }
        if (maxConcurrentIngests <= 0) {
            throw new IllegalArgumentException("rag.limits.max-concurrent-ingests must be positive.");
        }
        if (rateLimitQueryPerMinute < 0) {
            throw new IllegalArgumentException(
                    "rag.limits.rate-limit-query-per-minute must be zero or positive (0 disables query rate limiting).");
        }
        if (rateLimitIngestPerMinute < 0) {
            throw new IllegalArgumentException(
                    "rag.limits.rate-limit-ingest-per-minute must be zero or positive (0 disables ingest rate limiting).");
        }
        if (rateLimitAuthFailuresPerMinute < 1) {
            throw new IllegalArgumentException(
                    "rag.limits.rate-limit-auth-failures-per-minute must be at least 1 (unlimited auth failures are not allowed).");
        }
    }

    public LimitsProperties() {
        this(4000, 65536, 22020096, 100, 1, 60, 10, 30);
    }
}
