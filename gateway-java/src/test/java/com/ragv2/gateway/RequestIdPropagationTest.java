package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdPropagationTest {
    private static final String SENTINEL_KEY = "sk-gateway-key-never-to-engine-1234567890";
    private MockWebServer aiServer;
    private MockWebServer engineServer;
    private AiPythonClient aiClient;
    private EngineRustClient engineClient;

    @BeforeEach
    void setUp() throws Exception {
        MDC.clear();
        aiServer = new MockWebServer();
        engineServer = new MockWebServer();
        aiServer.start();
        engineServer.start();
        aiClient = new AiPythonClient(
                RestClient.builder().baseUrl(aiServer.url("/").toString()).build());
        engineClient = new EngineRustClient(
                RestClient.builder().baseUrl(engineServer.url("/").toString()).build());
    }

    @AfterEach
    void tearDown() throws Exception {
        MDC.clear();
        aiServer.shutdown();
        engineServer.shutdown();
    }

    private static MockResponse json(String body) {
        return new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }

    private static void enqueueAiPython(AiPythonClient client, MockWebServer server) {
        server.enqueue(json("{\"status\":\"ok\"}"));
        server.enqueue(json("{\"filename\":\"a.txt\",\"text\":\"hello\",\"char_count\":5,\"page_count\":null}"));
        server.enqueue(json("{\"vectors\":[[0.1,0.2]],\"model\":\"m\",\"dim\":2}"));
        server.enqueue(json("{\"answer\":\"a\",\"model\":\"m\",\"usage\":null}"));
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"type\":\"done\",\"model\":\"m\",\"usage\":null}\n\n"));
    }

    private void callAllAiPython() {
        aiClient.health();
        aiClient.parse("a.txt", "hello".getBytes(StandardCharsets.UTF_8));
        aiClient.embed(List.of("hello"));
        aiClient.generate("q", List.of(new Dtos.GenerateChunk(1, "a.txt", "ctx")));
        aiClient.streamGenerate("q", List.of(new Dtos.GenerateChunk(1, "a.txt", "ctx")),
                new AiPythonClient.StreamHandler() {
                    @Override
                    public void onDelta(String text) {
                    }

                    @Override
                    public void onDone(String model, Map<String, Object> usage) {
                    }
                });
    }

    private static void enqueueEngineRust(MockWebServer server) {
        server.enqueue(json("{\"status\":\"ok\"}"));
        server.enqueue(json("{\"chunks\":[]}"));
        server.enqueue(json("{\"doc_id\":\"d\",\"indexed_chunks\":0,\"total_chunks\":0,\"dim\":1}"));
        server.enqueue(json("{\"results\":[]}"));
        server.enqueue(json("{\"doc_id\":\"d\",\"removed_chunks\":0}"));
    }

    private void callAllEngineRust() {
        engineClient.health();
        engineClient.chunk(new Dtos.ChunkRequest("d", "text", 800, 120));
        engineClient.index(new Dtos.IndexRequest("tenant", "d", "a.txt", 1, List.of()));
        engineClient.search(new Dtos.SearchRequest("tenant", "q", null, 5, "bm25", null));
        engineClient.deleteDocument("tenant", "d");
    }

    private static void assertSingleRequestIdHeader(RecordedRequest request, String expected) {
        assertThat(request.getHeaders().values("X-Request-Id"))
                .as("X-Request-Id must be sent exactly once")
                .containsExactly(expected);
    }

    @Test
    void aiPythonClientPropagatesMdcRequestIdOnEveryCallIncludingStreaming() throws Exception {
        MDC.put("request_id", "req-123");
        enqueueAiPython(aiClient, aiServer);
        callAllAiPython();

        for (int i = 0; i < 5; i++) {
            RecordedRequest request = aiServer.takeRequest();
            assertSingleRequestIdHeader(request, "req-123");
        }
    }

    @Test
    void engineRustClientPropagatesMdcRequestIdOnEveryCallAndNeverSendsGatewayKeys() throws Exception {
        MDC.put("request_id", "req-123");
        enqueueEngineRust(engineServer);
        callAllEngineRust();

        for (int i = 0; i < 5; i++) {
            RecordedRequest request = engineServer.takeRequest();
            assertSingleRequestIdHeader(request, "req-123");
            assertThat(request.getHeader("Authorization")).isNull();
            assertThat(request.getHeader("X-API-Key")).isNull();
            assertThat(request.getHeader("api-key")).isNull();
            String headers = request.getHeaders().toString();
            assertThat(headers).doesNotContain(SENTINEL_KEY).doesNotContain("Bearer");
            String body = request.getBody().readString(StandardCharsets.UTF_8);
            assertThat(body).doesNotContain(SENTINEL_KEY);
        }
    }

    @Test
    void clientsOmitRequestIdHeaderWhenMdcIsMissingOrBlank() throws Exception {
        enqueueAiPython(aiClient, aiServer);
        callAllAiPython();
        for (int i = 0; i < 5; i++) {
            assertThat(aiServer.takeRequest().getHeader("X-Request-Id")).isNull();
        }

        enqueueEngineRust(engineServer);
        callAllEngineRust();
        for (int i = 0; i < 5; i++) {
            assertThat(engineServer.takeRequest().getHeader("X-Request-Id")).isNull();
        }

        MDC.put("request_id", "   ");
        enqueueAiPython(aiClient, aiServer);
        enqueueEngineRust(engineServer);
        aiClient.health();
        engineClient.health();
        assertThat(aiServer.takeRequest().getHeader("X-Request-Id")).isNull();
        assertThat(engineServer.takeRequest().getHeader("X-Request-Id")).isNull();
    }
}
