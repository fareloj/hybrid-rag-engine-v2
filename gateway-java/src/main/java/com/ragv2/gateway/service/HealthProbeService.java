package com.ragv2.gateway.service;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.TimeoutProperties;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
public class HealthProbeService {
    private static final ExecutorService PROBE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final AiPythonClient aiPythonClient;
    private final EngineRustClient engineRustClient;
    private final TimeoutProperties timeoutProperties;

    public HealthProbeService(
            AiPythonClient aiPythonClient,
            EngineRustClient engineRustClient,
            TimeoutProperties timeoutProperties
    ) {
        this.aiPythonClient = aiPythonClient;
        this.engineRustClient = engineRustClient;
        this.timeoutProperties = timeoutProperties;
    }

    public Map<String, Object> aiPythonHealth() {
        return probe(aiPythonClient::health);
    }

    public Map<String, Object> engineRustHealth() {
        return probe(engineRustClient::health);
    }

    private Map<String, Object> probe(Supplier<Map<String, Object>> supplier) {
        try {
            Map<String, Object> result = CompletableFuture.supplyAsync(supplier, PROBE_EXECUTOR)
                    .orTimeout(timeoutProperties.healthProbeMs(), TimeUnit.MILLISECONDS)
                    .join();
            return result == null ? Map.of("status", "unreachable") : result;
        } catch (RuntimeException ex) {
            return Map.of("status", "unreachable");
        }
    }
}
