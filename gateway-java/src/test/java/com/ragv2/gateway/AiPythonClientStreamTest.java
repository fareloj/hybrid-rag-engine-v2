package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.controller.StreamClientDisconnectedException;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiPythonClientStreamTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private MockWebServer server;
    private AiPythonClient client;

    private static final class RecordingHandler implements AiPythonClient.StreamHandler {
        final List<String> deltas = new ArrayList<>();
        final List<String> doneModels = new ArrayList<>();
        final List<Map<String, Object>> doneUsages = new ArrayList<>();

        @Override
        public void onDelta(String text) {
            deltas.add(text);
        }

        @Override
        public void onDone(String model, Map<String, Object> usage) {
            doneModels.add(model);
            doneUsages.add(usage);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new AiPythonClient(RestClient.builder().baseUrl(server.url("/").toString()).build());
    }

    @AfterEach
    void tearDown() throws Exception {
        MDC.remove("request_id");
        server.shutdown();
    }

    private static MockResponse sse(String body) {
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(body);
    }

    private static List<Dtos.GenerateChunk> chunks() {
        return List.of(new Dtos.GenerateChunk(1, "doc.md", "Some context."));
    }

    @Test
    void parsesDeltaAndDoneEventsAndSendsExpectedRequest() throws Exception {
        server.enqueue(sse("""
                data: {"type":"delta","text":"Hello"}

                data: {"type":"delta","text":" world"}

                data: {"type":"done","model":"demo-extractive","usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}

                """));
        RecordingHandler handler = new RecordingHandler();
        client.streamGenerate("What is it?", chunks(), handler);

        assertThat(handler.deltas).containsExactly("Hello", " world");
        assertThat(handler.doneModels).containsExactly("demo-extractive");
        assertThat(handler.doneUsages).hasSize(1);
        assertThat(handler.doneUsages.get(0))
                .containsEntry("prompt_tokens", 1)
                .containsEntry("completion_tokens", 2)
                .containsEntry("total_tokens", 3);

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/generate/stream");
        assertThat(request.getHeader("Content-Type")).startsWith("application/json");
        assertThat(request.getHeader("Accept")).isEqualTo("text/event-stream");
        assertThat(request.getHeader("X-Request-Id")).isNull();
        JsonNode json = MAPPER.readTree(request.getBody().readString(StandardCharsets.UTF_8));
        assertThat(json.path("question").asText()).isEqualTo("What is it?");
        assertThat(json.path("chunks")).hasSize(1);
        assertThat(json.path("chunks").get(0).path("citation_id").asInt()).isEqualTo(1);
        assertThat(json.path("chunks").get(0).path("filename").asText()).isEqualTo("doc.md");
        assertThat(json.path("chunks").get(0).path("text").asText()).isEqualTo("Some context.");
    }

    @Test
    void propagatesRequestIdFromMdcWhenPresent() throws Exception {
        MDC.put("request_id", "req-stream-hdr");
        server.enqueue(sse("data: {\"type\":\"done\",\"model\":null,\"usage\":null}\n\n"));
        RecordingHandler handler = new RecordingHandler();
        client.streamGenerate("q", chunks(), handler);

        RecordedRequest request = server.takeRequest();
        assertThat(request.getHeader("X-Request-Id")).isEqualTo("req-stream-hdr");
        assertThat(handler.doneModels).containsExactly((String) null);
        assertThat(handler.doneUsages).containsExactly((Map<String, Object>) null);
    }

    @Test
    void callsDoneExactlyOnceWhenUpstreamSendsDuplicateDone() {
        server.enqueue(sse("""
                data: {"type":"delta","text":"A"}

                data: {"type":"done","model":"m","usage":null}

                data: {"type":"done","model":"second","usage":null}

                """));
        RecordingHandler handler = new RecordingHandler();
        client.streamGenerate("q", chunks(), handler);
        assertThat(handler.deltas).containsExactly("A");
        assertThat(handler.doneModels).containsExactly("m");
    }

    @Test
    void malformedJsonShapeAndUnknownTypeYield502WithoutDone() {
        List<String> badBodies = List.of(
                "data: {broken}\n\n",
                "data: []\n\n",
                "data: {\"type\":\"delta\",\"text\":123}\n\n",
                "data: {\"type\":\"unknown\"}\n\n",
                "data: {\"type\":\"done\",\"model\":123}\n\n",
                "data: {\"type\":\"done\",\"usage\":[]}\n\n",
                "data: {\"type\":\"error\",\"status\":\"bad\",\"message\":\"x\"}\n\n",
                "data: {\"type\":\"error\",\"status\":500,\"message\":123}\n\n"
        );
        for (String body : badBodies) {
            server.enqueue(sse(body));
            RecordingHandler handler = new RecordingHandler();
            assertThatThrownBy(() -> client.streamGenerate("q", chunks(), handler))
                    .as("body=%s", body)
                    .isInstanceOf(UpstreamServiceException.class)
                    .satisfies(ex -> {
                        UpstreamServiceException upstream = (UpstreamServiceException) ex;
                        assertThat(upstream.getStatusCode()).isEqualTo(502);
                        assertThat(upstream.getDetail())
                                .isEqualTo("Streaming generation API returned malformed data.");
                    });
            assertThat(handler.doneModels).isEmpty();
        }
    }

    @Test
    void errorEventThrowsUpstreamExceptionWithStatusAndMessageAfterDeltas() {
        server.enqueue(sse("""
                data: {"type":"delta","text":"partial"}

                data: {"type":"error","status":429,"message":"Rate limited upstream."}

                """));
        RecordingHandler handler = new RecordingHandler();
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), handler))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(429);
                    assertThat(upstream.getDetail()).isEqualTo("Rate limited upstream.");
                });
        assertThat(handler.deltas).containsExactly("partial");
        assertThat(handler.doneModels).isEmpty();
    }

    @Test
    void errorEventWithoutStatusDefaultsTo502() {
        server.enqueue(sse("data: {\"type\":\"error\",\"message\":\"Failed upstream.\"}\n\n"));
        RecordingHandler handler = new RecordingHandler();
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), handler))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(502);
                    assertThat(upstream.getDetail()).isEqualTo("Failed upstream.");
                });
    }

    @Test
    void non2xxJsonDetailIsTranslatedDirectlyWithUpstreamStatus() {
        server.enqueue(new MockResponse()
                .setResponseCode(503)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"detail\":\"AI service is overloaded.\"}"));
        RecordingHandler handler = new RecordingHandler();
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), handler))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(503);
                    assertThat(upstream.getDetail()).isEqualTo("AI service is overloaded.");
                    assertThat(upstream.getService()).isEqualTo("ai-python");
                });
        assertThat(handler.doneModels).isEmpty();
    }

    @Test
    void non2xxPlainTextAndStatusFallbackAreTranslatedDirectly() {
        server.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 502 Bad Gateway")
                .setBody("plain upstream failure"));
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), new RecordingHandler()))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(502);
                    assertThat(upstream.getDetail()).isEqualTo("plain upstream failure");
                });

        server.enqueue(new MockResponse()
                .setStatus("HTTP/1.1 503 Service Unavailable")
                .setBody(""));
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), new RecordingHandler()))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(503);
                    assertThat(upstream.getDetail()).isEqualTo("Service Unavailable");
                });
    }

    @Test
    void non2xxBodyReadIsBounded() {
        StringBuilder huge = new StringBuilder("{\"detail\":\"");
        huge.append("x".repeat(80 * 1024)).append("\"}");
        server.enqueue(new MockResponse()
                .setResponseCode(500)
                .setBody(huge.toString()));
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), new RecordingHandler()))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(500);
                    assertThat(upstream.getDetail().length()).isLessThanOrEqualTo(64 * 1024 + 64);
                });
    }

    @Test
    void eofWithoutDoneThrows502EndedUnexpectedly() {
        server.enqueue(sse("data: {\"type\":\"delta\",\"text\":\"partial\"}\n\n"));
        RecordingHandler handler = new RecordingHandler();
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), handler))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(502);
                    assertThat(upstream.getDetail()).isEqualTo("Streaming generation API ended unexpectedly.");
                });
        assertThat(handler.deltas).containsExactly("partial");
        assertThat(handler.doneModels).isEmpty();
    }

    @Test
    void connectRefusedIsTranslatedToSanitized502UpstreamError() throws Exception {
        MockWebServer dead = new MockWebServer();
        dead.start();
        String baseUrl = dead.url("/").toString();
        dead.shutdown();
        AiPythonClient deadClient =
                new AiPythonClient(RestClient.builder().baseUrl(baseUrl).build());
        RecordingHandler handler = new RecordingHandler();

        assertThatThrownBy(() -> deadClient.streamGenerate("q", chunks(), handler))
                .isInstanceOf(UpstreamServiceException.class)
                .satisfies(ex -> {
                    UpstreamServiceException upstream = (UpstreamServiceException) ex;
                    assertThat(upstream.getStatusCode()).isEqualTo(502);
                    assertThat(upstream.getDetail())
                            .isEqualTo("Streaming generation service is unavailable.");
                    assertThat(upstream.getMessage())
                            .doesNotContain("http://")
                            .doesNotContain("127.0.0.1")
                            .doesNotContain("Connection refused");
                });
        assertThat(handler.doneModels).isEmpty();
    }

    @Test
    void closeFailureAfterDoneStillCompletesSuccessfully() {
        byte[] sse = ("data: {\"type\":\"delta\",\"text\":\"A\"}\n\n"
                + "data: {\"type\":\"done\",\"model\":\"m\",\"usage\":null}\n\n")
                .getBytes(StandardCharsets.UTF_8);
        org.springframework.http.client.ClientHttpRequestFactory factory = (uri, httpMethod) ->
                new org.springframework.http.client.ClientHttpRequest() {
                    private final org.springframework.http.HttpHeaders headers =
                            new org.springframework.http.HttpHeaders();
                    private final java.io.ByteArrayOutputStream body =
                            new java.io.ByteArrayOutputStream();

                    @Override
                    public org.springframework.http.HttpMethod getMethod() {
                        return httpMethod;
                    }

                    @Override
                    public java.net.URI getURI() {
                        return uri;
                    }

                    @Override
                    public java.util.Map<String, Object> getAttributes() {
                        return new LinkedHashMap<>();
                    }

                    @Override
                    public org.springframework.http.HttpHeaders getHeaders() {
                        return headers;
                    }

                    @Override
                    public java.io.OutputStream getBody() {
                        return body;
                    }

                    @Override
                    public org.springframework.http.client.ClientHttpResponse execute() {
                        return new org.springframework.http.client.ClientHttpResponse() {
                            @Override
                            public org.springframework.http.HttpStatusCode getStatusCode() {
                                return org.springframework.http.HttpStatus.OK;
                            }

                            @Override
                            public String getStatusText() {
                                return "OK";
                            }

                            @Override
                            public org.springframework.http.HttpHeaders getHeaders() {
                                org.springframework.http.HttpHeaders responseHeaders =
                                        new org.springframework.http.HttpHeaders();
                                responseHeaders.setContentType(
                                        org.springframework.http.MediaType.TEXT_EVENT_STREAM);
                                return responseHeaders;
                            }

                            @Override
                            public java.io.InputStream getBody() {
                                return new java.io.ByteArrayInputStream(sse) {
                                    @Override
                                    public void close() throws java.io.IOException {
                                        throw new java.io.IOException("close failed");
                                    }
                                };
                            }

                            @Override
                            public void close() {
                            }
                        };
                    }
                };
        AiPythonClient closingClient = new AiPythonClient(
                RestClient.builder().requestFactory(factory).build());
        RecordingHandler handler = new RecordingHandler();
        closingClient.streamGenerate("q", chunks(), handler);

        assertThat(handler.deltas).containsExactly("A");
        assertThat(handler.doneModels).containsExactly("m");
        assertThat(handler.doneUsages).containsExactly((Map<String, Object>) null);
    }

    @Test
    void handlerDisconnectAndRuntimeExceptionsPropagateUnchanged() {
        StreamClientDisconnectedException disconnect = new StreamClientDisconnectedException("client closed");
        server.enqueue(sse("data: {\"type\":\"delta\",\"text\":\"A\"}\n\n"));
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), new AiPythonClient.StreamHandler() {
            @Override
            public void onDelta(String text) {
                throw disconnect;
            }

            @Override
            public void onDone(String model, Map<String, Object> usage) {
                throw new AssertionError("done must not run");
            }
        })).isSameAs(disconnect);

        IllegalStateException runtime = new IllegalStateException("handler failure");
        server.enqueue(sse("data: {\"type\":\"done\",\"model\":\"m\",\"usage\":null}\n\n"));
        assertThatThrownBy(() -> client.streamGenerate("q", chunks(), new AiPythonClient.StreamHandler() {
            @Override
            public void onDelta(String text) {
                throw new AssertionError("delta must not run");
            }

            @Override
            public void onDone(String model, Map<String, Object> usage) {
                throw runtime;
            }
        })).isSameAs(runtime);
    }

    @Test
    void ignoresBlankAndOtherLinesAndParsesUsageMap() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", 2);
        usage.put("completion_tokens", 3);
        usage.put("total_tokens", 5);
        server.enqueue(sse("""
                : comment
                event: message

                data: {"type":"done","model":"m","usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}

                """));
        RecordingHandler handler = new RecordingHandler();
        client.streamGenerate("q", chunks(), handler);
        assertThat(handler.doneModels).containsExactly("m");
        assertThat(handler.doneUsages).containsExactly(usage);
    }
}
