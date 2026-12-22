package com.ragv2.gateway;

import com.ragv2.gateway.service.HealthProbeService;
import com.ragv2.gateway.service.ReadinessService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReadinessServiceTest {

    private static Map<String, Object> aiHealth(
            String embeddingMode, boolean embeddingKey,
            String generationMode, boolean llmKey) {
        return Map.of(
                "status", "ok",
                "embedding_mode", embeddingMode,
                "embedding_api_key_configured", embeddingKey,
                "generation_mode", generationMode,
                "llm_api_key_configured", llmKey
        );
    }

    private static Map<String, Object> rustOk() {
        return Map.of("status", "ok", "document_count", 1, "chunk_count", 1);
    }

    @Test
    void demoModeIsReady() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.aiPythonHealth()).thenReturn(aiHealth("demo", false, "demo", false));
        when(probe.engineRustHealth()).thenReturn(rustOk());

        ReadinessService.ReadinessResult result = new ReadinessService(probe).readiness();

        assertThat(result.status()).isEqualTo("ready");
        assertThat(result.reasons()).isEmpty();
    }

    @Test
    void ollamaEmbeddingAndDemoGenerationIsReady() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.aiPythonHealth()).thenReturn(aiHealth("ollama", false, "demo", false));
        when(probe.engineRustHealth()).thenReturn(rustOk());

        ReadinessService.ReadinessResult result = new ReadinessService(probe).readiness();

        assertThat(result.status()).isEqualTo("ready");
        assertThat(result.reasons()).isEmpty();
    }

    @Test
    void cloudModesRequirePerCapabilityKeysInDeterministicOrder() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.engineRustHealth()).thenReturn(rustOk());
        when(probe.aiPythonHealth()).thenReturn(aiHealth("cloud", false, "cloud", false));

        ReadinessService.ReadinessResult bothMissing = new ReadinessService(probe).readiness();
        assertThat(bothMissing.status()).isEqualTo("not_ready");
        assertThat(bothMissing.reasons()).containsExactly(
                "embedding_provider_config_missing",
                "generation_provider_config_missing"
        );

        when(probe.aiPythonHealth()).thenReturn(aiHealth("cloud", false, "cloud", true));
        assertThat(new ReadinessService(probe).readiness().reasons())
                .containsExactly("embedding_provider_config_missing");

        when(probe.aiPythonHealth()).thenReturn(aiHealth("cloud", true, "external", false));
        assertThat(new ReadinessService(probe).readiness().reasons())
                .containsExactly("generation_provider_config_missing");
    }

    @Test
    void unknownModeIsReportedOnceAndUnreachableSuppressesProviderReasons() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.engineRustHealth()).thenReturn(rustOk());
        when(probe.aiPythonHealth()).thenReturn(aiHealth("mystery", false, "mystery", false));

        assertThat(new ReadinessService(probe).readiness().reasons())
                .containsExactly("provider_config_unknown");

        when(probe.aiPythonHealth()).thenReturn(Map.of("status", "unreachable"));
        assertThat(new ReadinessService(probe).readiness().reasons())
                .containsExactly("ai_python_unreachable");
    }

    @Test
    void unreachableServicesAreAggregatedInOrder() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.aiPythonHealth()).thenReturn(Map.of("status", "unreachable"));
        when(probe.engineRustHealth()).thenReturn(Map.of("status", "unreachable"));

        ReadinessService.ReadinessResult result = new ReadinessService(probe).readiness();

        assertThat(result.status()).isEqualTo("not_ready");
        assertThat(result.reasons()).containsExactly("ai_python_unreachable", "engine_rust_unreachable");
    }

    @Test
    void probesRunInParallel() {
        HealthProbeService probe = mock(HealthProbeService.class);
        when(probe.aiPythonHealth()).thenAnswer(invocation -> {
            Thread.sleep(400);
            return aiHealth("demo", false, "demo", false);
        });
        when(probe.engineRustHealth()).thenAnswer(invocation -> {
            Thread.sleep(400);
            return rustOk();
        });

        long start = System.nanoTime();
        ReadinessService.ReadinessResult result = new ReadinessService(probe).readiness();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(result.status()).isEqualTo("ready");
        assertThat(elapsedMs).isLessThan(750);
    }
}
