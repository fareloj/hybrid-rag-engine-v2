package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.controller.AuthFilter;
import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.controller.V1Controller;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiKeyRegistry;
import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import com.ragv2.gateway.service.IngestJobService;
import com.ragv2.gateway.service.RagOrchestrator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M5/M4 wiring tests: metrics are asserted through the real
 * orchestrator/filter/controller paths with an injected
 * {@link GatewayMetrics} backed by a {@link SimpleMeterRegistry}, never by
 * calling {@code record*} methods directly.
 */
class MetricsWiringTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String API_KEY = "wiring-key-0123456789abcdef0123456789";

    private SimpleMeterRegistry registry;
    private GatewayMetrics metrics;
    private AiPythonClient aiClient;
    private EngineRustClient rustClient;
    private RagOrchestrator orchestrator;
    private V1Controller v1Controller;

    @SuppressWarnings("unchecked")
    private static ObjectProvider<IngestJobService> noJobsProvider() {
        ObjectProvider<IngestJobService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new GatewayMetrics(registry, noJobsProvider());
        aiClient = mock(AiPythonClient.class);
        rustClient = mock(EngineRustClient.class);
        AppProperties props = new AppProperties(null, null, 800, 120, 20L * 1024 * 1024);
        orchestrator = new RagOrchestrator(props, null, aiClient, rustClient, metrics);
        LimitsProperties limits = new LimitsProperties();
        v1Controller = new V1Controller(
                orchestrator, props, limits, new IngestConcurrencyGuard(limits),
                mock(IngestJobService.class), MAPPER, metrics);
    }

    private Dtos.SearchHit hit() {
        return new Dtos.SearchHit("doc-1#chunk-0", "doc-1", "notes.md", 0, "hello world", 1.0, 0.5, 0.5);
    }

    private void stubEmbedAndSearch(boolean withHit) {
        when(aiClient.embed(anyList())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "embed-model", 2));
        when(rustClient.search(any())).thenReturn(new Dtos.SearchResponse(
                withHit ? List.of(hit()) : List.of()));
    }

    private long timerCount(String stage) {
        var timer = registry.find("rag.query.stage").tag("stage", stage).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void realOrchestratorSyncQueryRecordsAllStageTimers() {
        stubEmbedAndSearch(true);
        when(aiClient.generate(anyString(), anyList())).thenReturn(
                new Dtos.GenerateResponse("the answer", "text-model", null));

        Dtos.QueryResponse response = orchestrator.query("default",
                new Dtos.QueryRequest("question?", 5, "hybrid", null));

        assertThat(response.answer()).isEqualTo("the answer");
        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(1);
    }

    @Test
    void realOrchestratorSyncZeroHitRecordsGenerateTimer() {
        stubEmbedAndSearch(false);

        Dtos.QueryResponse response = orchestrator.query("default",
                new Dtos.QueryRequest("question?", 5, "hybrid", null));

        assertThat(response.answer()).isEqualTo(RagOrchestrator.NO_HITS_ANSWER);
        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(1);
    }

    @Test
    void realOrchestratorStreamAnswerRecordsGenerateTimerOnCompletion() {
        stubEmbedAndSearch(true);
        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve("default",
                new Dtos.QueryRequest("question?", 5, "hybrid", null));
        orchestrator.recordRetrievalStages(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(2);
            handler.onDelta("chunk");
            handler.onDone("text-model", null);
            return null;
        }).when(aiClient).streamGenerate(anyString(), anyList(), any());

        orchestrator.streamAnswer(retrieval, new AiPythonClient.StreamHandler() {
            @Override public void onDelta(String text) { }
            @Override public void onDone(String model, Map<String, Object> usage) { }
        });

        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(1);
    }

    @Test
    void realOrchestratorStreamAnswerRecordsGenerateTimerOnError() {
        stubEmbedAndSearch(true);
        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve("default",
                new Dtos.QueryRequest("question?", 5, "hybrid", null));
        orchestrator.recordRetrievalStages(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(2);
            handler.onDelta("partial");
            throw new com.ragv2.gateway.model.UpstreamServiceException(502, "ai-python", "down");
        }).when(aiClient).streamGenerate(anyString(), anyList(), any());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> orchestrator.streamAnswer(
                retrieval, new AiPythonClient.StreamHandler() {
                    @Override public void onDelta(String text) { }
                    @Override public void onDone(String model, Map<String, Object> usage) { }
                }))
                .isInstanceOf(com.ragv2.gateway.model.UpstreamServiceException.class);

        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(1);
    }

    private StreamingResponseBody streamBody(String json, MockHttpServletRequest request) throws Exception {
        ResponseEntity<?> response = v1Controller.query(MAPPER.readTree(json), request);
        assertThat(response.getBody()).isInstanceOf(StreamingResponseBody.class);
        return (StreamingResponseBody) response.getBody();
    }

    @Test
    void v1StreamRecordsRetrievalStagesExactlyOnceForNormalAndZeroHit() throws Exception {
        // Normal (non-zero-hit) stream.
        stubEmbedAndSearch(true);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(2);
            handler.onDelta("hello");
            handler.onDone("text-model", null);
            return null;
        }).when(aiClient).streamGenerate(anyString(), anyList(), any());
        StreamingResponseBody body = streamBody(
                "{\"question\":\"q?\",\"stream\":true}", new MockHttpServletRequest());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        body.writeTo(out);
        assertThat(out.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("hello");
        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(1);

        // Zero-hit stream: embed/search exactly once more, no generate timer.
        stubEmbedAndSearch(false);
        StreamingResponseBody zeroBody = streamBody(
                "{\"question\":\"q?\",\"stream\":true}", new MockHttpServletRequest());
        ByteArrayOutputStream zeroOut = new ByteArrayOutputStream();
        zeroBody.writeTo(zeroOut);
        assertThat(zeroOut.toString(java.nio.charset.StandardCharsets.UTF_8))
                .contains(RagOrchestrator.NO_HITS_ANSWER);
        assertThat(timerCount("embed")).isEqualTo(2);
        assertThat(timerCount("search")).isEqualTo(2);
        assertThat(timerCount("generate")).isEqualTo(1);
    }

    @Test
    void v1StreamEarlyDisconnectOnFirstWriteStillRecordsRetrievalStages() throws Exception {
        stubEmbedAndSearch(true);
        StreamingResponseBody body = streamBody(
                "{\"question\":\"q?\",\"stream\":true}", new MockHttpServletRequest());
        OutputStream disconnected = new OutputStream() {
            @Override public void write(int b) throws IOException {
                throw new IOException("client disconnected");
            }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("client disconnected");
            }
        };

        body.writeTo(disconnected);

        // Retrieval stages were recorded before the first SSE write; the
        // generate stage never started, so it stays absent.
        assertThat(timerCount("embed")).isEqualTo(1);
        assertThat(timerCount("search")).isEqualTo(1);
        assertThat(timerCount("generate")).isEqualTo(0);
    }

    private double rejectionCount(String category) {
        var counter = registry.find("rag.rate.limit.rejections").tag("category", category).counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    void allowedAuthFailureDoesNotCountButDeniedAuthFailureCountsOnce() throws Exception {
        SecurityProperties security = new SecurityProperties(
                "api_key", API_KEY, null, "public", null);
        ApiKeyRegistry apiRegistry = new ApiKeyRegistry(new ApiKeysProperties("", ""), security);
        LimitsProperties limits = new LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, 1);
        RateLimitService rateLimit = new RateLimitService(limits, MAPPER, System::nanoTime, metrics);
        AuthFilter auth = new AuthFilter(security, apiRegistry, rateLimit, MAPPER);

        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/v1/query");
        first.setRemoteAddr("198.51.100.9");
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        auth.doFilter(first, firstResponse, (req, res) -> { });
        assertThat(firstResponse.getStatus()).isEqualTo(401);
        assertThat(rejectionCount("auth_failure")).isEqualTo(0.0);

        MockHttpServletRequest second = new MockHttpServletRequest("POST", "/v1/query");
        second.setRemoteAddr("198.51.100.9");
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        auth.doFilter(second, secondResponse, (req, res) -> { });
        assertThat(secondResponse.getStatus()).isEqualTo(429);
        assertThat(rejectionCount("auth_failure")).isEqualTo(1.0);
    }

    @Test
    void rateLimitFilterDenialIncrementsRejectionOnce() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 65536, 22020096, 100, 1, 1, 10, 30);
        RateLimitService rateLimit = new RateLimitService(limits, MAPPER, System::nanoTime, metrics);

        for (int attempt = 0; attempt < 2; attempt++) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/query");
            request.setRemoteAddr("198.51.100.10");
            request.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-alpha", "tenant-a",
                            Set.of(com.ragv2.gateway.security.ApiRole.QUERY), true));
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean[] chained = {false};
            rateLimit.doFilter(request, response, (req, res) -> chained[0] = true);
            if (attempt == 0) {
                assertThat(chained[0]).isTrue();
                assertThat(rejectionCount("query")).isEqualTo(0.0);
            } else {
                assertThat(chained[0]).isFalse();
                assertThat(response.getStatus()).isEqualTo(429);
            }
        }
        assertThat(rejectionCount("query")).isEqualTo(1.0);
    }
}
