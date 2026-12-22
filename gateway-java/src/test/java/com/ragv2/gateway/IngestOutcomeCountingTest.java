package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.controller.ApiController;
import com.ragv2.gateway.controller.V1Controller;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import com.ragv2.gateway.service.IngestJobService;
import com.ragv2.gateway.service.RagOrchestrator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M2 regression: every sync ingest outcome (success or failure, including
 * validation failures before the orchestrator and legacy IOException from
 * reading the upload) increments rag.ingest.requests exactly once, with no
 * double counting between outer entry-point and inner ingest recording.
 */
class IngestOutcomeCountingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SimpleMeterRegistry registry;
    private GatewayMetrics metrics;
    private RagOrchestrator orchestrator;
    private V1Controller v1Controller;
    private ApiController apiController;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        ObjectProvider<IngestJobService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        metrics = new GatewayMetrics(registry, provider);
        orchestrator = mock(RagOrchestrator.class);
        LimitsProperties limits = new LimitsProperties();
        v1Controller = new V1Controller(
                orchestrator,
                new AppProperties(null, null, 800, 120, 20L * 1024 * 1024),
                limits,
                new IngestConcurrencyGuard(limits),
                mock(IngestJobService.class),
                MAPPER,
                metrics);
        apiController = new ApiController(orchestrator, metrics);
    }

    private double counter(String outcome) {
        var counter = registry.find("rag.ingest.requests").tag("outcome", outcome).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private Dtos.IngestResponse ingestResponse() {
        Dtos.DocumentRecord document = new Dtos.DocumentRecord(
                "doc-1", "notes.md", "text/markdown", 12L, "ready", 1, null, Instant.now());
        return new Dtos.IngestResponse(document, new Dtos.IngestTimings(1, 2, 3, 4, 10));
    }

    @Test
    void v1SuccessCountsExactlyOnce() throws Exception {
        when(orchestrator.ingestWithDocId(anyString(), any(), any(), any(), any(), any()))
                .thenReturn(new RagOrchestrator.IngestOutcome(ingestResponse(), true));
        var body = MAPPER.readTree("{\"text\":\"hello\",\"filename\":\"notes.md\",\"doc_id\":\"doc-1\"}");

        var response = v1Controller.ingestJson(body, new MockHttpServletRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(counter("success")).isEqualTo(1.0);
        assertThat(counter("failure")).isEqualTo(0.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "parse").timer()).isNotNull();
    }

    @Test
    void v1ValidationFailureCountsFailureExactlyOnce() throws Exception {
        var body = MAPPER.readTree("{}");

        assertThatThrownBy(() -> v1Controller.ingestJson(body, new MockHttpServletRequest()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(counter("failure")).isEqualTo(1.0);
        assertThat(counter("success")).isEqualTo(0.0);
    }

    @Test
    void v1OrchestratorFailureIsNotDoubleCountedByOuterWrapper() throws Exception {
        when(orchestrator.ingestWithDocId(anyString(), any(), any(), any(), any(), any()))
                .thenThrow(new UpstreamServiceException(502, "ai-python", "down"));
        var body = MAPPER.readTree("{\"text\":\"hello\",\"filename\":\"notes.md\",\"doc_id\":\"doc-1\"}");

        assertThatThrownBy(() -> v1Controller.ingestJson(body, new MockHttpServletRequest()))
                .isInstanceOf(UpstreamServiceException.class);

        assertThat(counter("failure")).isEqualTo(1.0);
        assertThat(counter("success")).isEqualTo(0.0);
    }

    private MultipartFile multipartFile(byte[] bytes) throws IOException {
        MultipartFile file = mock(MultipartFile.class);
        when(file.getOriginalFilename()).thenReturn("notes.md");
        when(file.getContentType()).thenReturn("text/markdown");
        when(file.getBytes()).thenReturn(bytes);
        return file;
    }

    @Test
    void legacySuccessCountsExactlyOnce() throws Exception {
        when(orchestrator.ingest(anyString(), any(), any(), any()))
                .thenReturn(ingestResponse());

        var response = apiController.uploadDocument(
                multipartFile("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new MockHttpServletRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(counter("success")).isEqualTo(1.0);
        assertThat(counter("failure")).isEqualTo(0.0);
    }

    @Test
    void legacyIOExceptionCountsFailureExactlyOnce() throws Exception {
        MultipartFile file = mock(MultipartFile.class);
        when(file.getOriginalFilename()).thenReturn("notes.md");
        when(file.getContentType()).thenReturn("text/markdown");
        when(file.getBytes()).thenThrow(new IOException("read failed"));

        assertThatThrownBy(() -> apiController.uploadDocument(file, new MockHttpServletRequest()))
                .isInstanceOf(IOException.class);

        assertThat(counter("failure")).isEqualTo(1.0);
        assertThat(counter("success")).isEqualTo(0.0);
    }

    @Test
    void legacyRuntimeFailureCountsExactlyOnce() throws Exception {
        when(orchestrator.ingest(anyString(), any(), any(), any()))
                .thenThrow(new UpstreamServiceException(503, "ai-python", "down"));

        assertThatThrownBy(() -> apiController.uploadDocument(
                multipartFile("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                new MockHttpServletRequest()))
                .isInstanceOf(UpstreamServiceException.class);

        assertThat(counter("failure")).isEqualTo(1.0);
        assertThat(counter("success")).isEqualTo(0.0);
    }
}
