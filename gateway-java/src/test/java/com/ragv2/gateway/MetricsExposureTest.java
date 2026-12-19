package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@AutoConfigureObservability(metrics = true)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:metrics_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class MetricsExposureTest {
    private static final String SECRET_DOC_ID = "secret-doc-metrics-123";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private GatewayMetrics gatewayMetrics;

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private String scrapeMetrics() throws Exception {
        MvcResult result = mockMvc.perform(get("/metrics"))
                .andExpect(status().isOk())
                .andReturn();
        return result.getResponse().getContentAsString();
    }

    @Test
    void metricsEndpointExposesAlertReferencedNamesAndLabels() throws Exception {
        when(orchestrator.health()).thenReturn(Map.of("status", "ok"));
        // Record one of each custom series, then make an HTTP request so the
        // Micrometer http_server_requests series exist with route labels.
        gatewayMetrics.recordIngestOutcome(true, new Dtos.IngestTimings(1, 2, 3, 4, 10), 10);
        gatewayMetrics.recordQueryStages(1L, 2L, 3L);
        gatewayMetrics.recordUpstreamFailure("ai-python");
        gatewayMetrics.recordUpstreamFailure("engine-rust");
        gatewayMetrics.recordRateLimitRejection(RateLimitService.Category.QUERY);
        gatewayMetrics.recordJobOutcome("succeeded");
        gatewayMetrics.recordJobOutcome("failed");

        mockMvc.perform(get("/v1/health")).andExpect(status().isOk());
        MvcResult metrics = mockMvc.perform(get("/metrics"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/plain"))
                .andReturn();
        String body = metrics.getResponse().getContentAsString();
        String contentType = metrics.getResponse().getContentType();
        assertThat(contentType).contains("text/plain").contains("version=0.0.4");

        // Every metric+label referenced by ops/monitoring/alerts.yml (Task 7)
        // must appear in this live exposition.
        assertThat(body).contains("http_server_requests_seconds_count");
        assertThat(body).contains("status=\"200\"");
        assertThat(body).contains("uri=\"/v1/health\"");
        assertThat(body).contains("http_server_requests_seconds_bucket");
        assertThat(body).contains("le=");
        assertThat(body).contains("rag_ingest_jobs_queued");
        assertThat(body).contains("rag_ingest_jobs_running");
        assertThat(body).contains("rag_ingest_jobs_total");
        assertThat(body).contains("outcome=\"failed\"");
        assertThat(body).contains("outcome=\"succeeded\"");
        assertThat(body).contains("rag_upstream_failures_total");
        assertThat(body).contains("service=\"ai-python\"");
        assertThat(body).contains("service=\"engine-rust\"");
        assertThat(body).contains("rag_ingest_requests_total");
        assertThat(body).contains("rag_ingest_stage_seconds_count");
        assertThat(body).contains("stage=\"parse\"");
        assertThat(body).contains("stage=\"total\"");
        assertThat(body).contains("rag_query_stage_seconds_count");
        assertThat(body).contains("stage=\"embed\"");
        assertThat(body).contains("rag_rate_limit_rejections_total");
        assertThat(body).contains("category=\"query\"");
    }

    @Test
    void actuatorPrometheusPathIsNotExposed() throws Exception {
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isNotFound());
    }

    @Test
    void managementBasePathDoesNotShadowUiRoot() throws Exception {
        // MockMvc does not resolve the static welcome page, so assert the
        // real servlet container (already started on a random port) serves it.
        java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://localhost:" + port + "/")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Hybrid RAG Engine v2");
    }

    @Test
    void syncIngestWithSecretDocIdDoesNotLeakDocIdIntoMetrics() throws Exception {
        Dtos.DocumentRecord document = new Dtos.DocumentRecord(
                SECRET_DOC_ID, "notes.md", "text/markdown", 12L, "ready", 1, null, Instant.now());
        Dtos.IngestResponse response = new Dtos.IngestResponse(
                document, new Dtos.IngestTimings(1, 2, 3, 4, 10));
        when(orchestrator.ingestWithDocId(
                anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new RagOrchestrator.IngestOutcome(response, true));

        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"hello metrics\",\"filename\":\"notes.md\","
                                + "\"doc_id\":\"" + SECRET_DOC_ID + "\"}"))
                .andExpect(status().isCreated());

        String body = scrapeMetrics();
        assertThat(body).contains("rag_ingest_requests_total");
        assertThat(body).doesNotContain(SECRET_DOC_ID);
    }
}
