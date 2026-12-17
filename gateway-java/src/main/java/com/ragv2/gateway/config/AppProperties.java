package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "rag")
public record AppProperties(
        String aiPythonUrl,
        String engineRustUrl,
        int chunkSize,
        int chunkOverlap,
        long maxFileBytes
) {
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
    }
}
