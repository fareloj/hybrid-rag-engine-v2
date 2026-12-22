package com.ragv2.gateway.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class ReadinessService {
    public record ReadinessResult(String status, List<String> reasons) {}

    private static final ExecutorService READINESS_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final HealthProbeService healthProbeService;

    public ReadinessService(HealthProbeService healthProbeService) {
        this.healthProbeService = healthProbeService;
    }

    public ReadinessResult readiness() {
        CompletableFuture<Map<String, Object>> aiFuture =
                CompletableFuture.supplyAsync(healthProbeService::aiPythonHealth, READINESS_EXECUTOR);
        CompletableFuture<Map<String, Object>> rustFuture =
                CompletableFuture.supplyAsync(healthProbeService::engineRustHealth, READINESS_EXECUTOR);
        Map<String, Object> aiPython = aiFuture.join();
        Map<String, Object> engineRust = rustFuture.join();

        List<String> reasons = new ArrayList<>();
        boolean aiReachable = isReachable(aiPython);
        boolean rustReachable = isReachable(engineRust);
        if (!aiReachable) {
            reasons.add("ai_python_unreachable");
        }
        if (!rustReachable) {
            reasons.add("engine_rust_unreachable");
        }
        if (aiReachable) {
            boolean unknownMode = false;
            String embeddingMode = stringValue(aiPython.get("embedding_mode"));
            String generationMode = stringValue(aiPython.get("generation_mode"));
            if (isKnownEmbeddingMode(embeddingMode)) {
                if (isCloudMode(embeddingMode)
                        && !Boolean.TRUE.equals(aiPython.get("embedding_api_key_configured"))) {
                    reasons.add("embedding_provider_config_missing");
                }
            } else {
                unknownMode = true;
            }
            if (isKnownGenerationMode(generationMode)) {
                if (isCloudMode(generationMode)
                        && !Boolean.TRUE.equals(aiPython.get("llm_api_key_configured"))) {
                    reasons.add("generation_provider_config_missing");
                }
            } else {
                unknownMode = true;
            }
            if (unknownMode) {
                reasons.add("provider_config_unknown");
            }
        }
        return new ReadinessResult(reasons.isEmpty() ? "ready" : "not_ready", List.copyOf(reasons));
    }

    private static boolean isReachable(Map<String, Object> health) {
        return health != null && "ok".equals(health.get("status"));
    }

    private static String stringValue(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static boolean isCloudMode(String mode) {
        return "cloud".equals(mode) || "external".equals(mode);
    }

    private static boolean isKnownEmbeddingMode(String mode) {
        return "demo".equals(mode) || "cloud".equals(mode) || "external".equals(mode) || "ollama".equals(mode);
    }

    private static boolean isKnownGenerationMode(String mode) {
        return "demo".equals(mode) || "cloud".equals(mode) || "external".equals(mode);
    }
}
