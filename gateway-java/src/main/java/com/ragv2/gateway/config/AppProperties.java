package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag")
public record AppProperties(
        String aiPythonUrl,
        String engineRustUrl,
        int chunkSize,
        int chunkOverlap,
        long maxFileBytes,
        int maxChunksPerDoc
) {
    @ConstructorBinding
    public AppProperties {
        if (aiPythonUrl == null || aiPythonUrl.isBlank()) {
            aiPythonUrl = "http://localhost:8001";
        }
        if (engineRustUrl == null || engineRustUrl.isBlank()) {
            engineRustUrl = "http://localhost:8002";
        }
        if (chunkSize <= 0) {
            chunkSize = 800;
        }
        if (chunkOverlap < 0) {
            chunkOverlap = 120;
        }
        if (maxFileBytes <= 0) {
            maxFileBytes = 20L * 1024 * 1024;
        }
        if (maxChunksPerDoc <= 0) {
            maxChunksPerDoc = 1000;
        }
    }

    public AppProperties(
            String aiPythonUrl,
            String engineRustUrl,
            int chunkSize,
            int chunkOverlap,
            long maxFileBytes
    ) {
        this(aiPythonUrl, engineRustUrl, chunkSize, chunkOverlap, maxFileBytes, 1000);
    }
}
