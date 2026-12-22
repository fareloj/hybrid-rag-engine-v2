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
            throw new IllegalArgumentException("rag.chunk-size must be positive.");
        }
        if (chunkOverlap < 0) {
            throw new IllegalArgumentException("rag.chunk-overlap must be zero or positive.");
        }
        if (maxFileBytes <= 0) {
            throw new IllegalArgumentException("rag.max-file-bytes must be positive.");
        }
        if (maxChunksPerDoc <= 0) {
            throw new IllegalArgumentException("rag.max-chunks-per-doc must be positive.");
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
