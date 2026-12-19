package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag.jobs")
public record JobProperties(
        int workers,
        int queueCapacity,
        int retentionHours,
        long cleanupIntervalMs
) {
    @ConstructorBinding
    public JobProperties {
        if (workers < 1 || workers > 8) {
            throw new IllegalArgumentException("rag.jobs.workers must be between 1 and 8.");
        }
        if (queueCapacity < 1 || queueCapacity > 1000) {
            throw new IllegalArgumentException("rag.jobs.queue-capacity must be between 1 and 1000.");
        }
        if (retentionHours < 1) {
            throw new IllegalArgumentException("rag.jobs.retention-hours must be at least 1.");
        }
        if (cleanupIntervalMs < 1000) {
            throw new IllegalArgumentException("rag.jobs.cleanup-interval-ms must be at least 1000.");
        }
    }

    public JobProperties() {
        this(1, 16, 168, 3600000L);
    }
}
