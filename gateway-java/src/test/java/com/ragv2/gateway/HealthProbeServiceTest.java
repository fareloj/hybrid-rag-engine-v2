package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.TimeoutProperties;
import com.ragv2.gateway.service.HealthProbeService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthProbeServiceTest {

    @Test
    void returnsRawHealthMapWithinProbeBudget() {
        AiPythonClient ai = mock(AiPythonClient.class);
        EngineRustClient rust = mock(EngineRustClient.class);
        when(ai.health()).thenReturn(Map.of("status", "ok", "generation_mode", "demo"));
        when(rust.health()).thenReturn(Map.of("status", "ok", "document_count", 2));

        HealthProbeService service = new HealthProbeService(
                ai, rust, new TimeoutProperties(1000, 1000, 200, 2000));

        assertThat(service.aiPythonHealth())
                .containsEntry("status", "ok")
                .containsEntry("generation_mode", "demo");
        assertThat(service.engineRustHealth())
                .containsEntry("status", "ok")
                .containsEntry("document_count", 2);
    }

    @Test
    void slowProbeReturnsUnreachableWithinBudget() {
        AiPythonClient ai = mock(AiPythonClient.class);
        EngineRustClient rust = mock(EngineRustClient.class);
        when(ai.health()).thenAnswer(invocation -> {
            Thread.sleep(600);
            return Map.of("status", "ok");
        });

        HealthProbeService service = new HealthProbeService(
                ai, rust, new TimeoutProperties(1000, 1000, 50, 2000));
        long start = System.nanoTime();
        Map<String, Object> result = service.aiPythonHealth();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(result).containsEntry("status", "unreachable");
        assertThat(elapsedMs).isLessThan(800);
    }

    @Test
    void exceptionReturnsUnreachable() {
        AiPythonClient ai = mock(AiPythonClient.class);
        EngineRustClient rust = mock(EngineRustClient.class);
        when(rust.health()).thenThrow(new RuntimeException("down"));

        HealthProbeService service = new HealthProbeService(
                ai, rust, new TimeoutProperties(1000, 1000, 200, 2000));

        assertThat(service.engineRustHealth()).containsEntry("status", "unreachable");
    }
}
