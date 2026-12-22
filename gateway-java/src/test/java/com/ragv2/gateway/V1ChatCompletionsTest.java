package com.ragv2.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.controller.OpenAiController;
import com.ragv2.gateway.controller.ProblemDetails;
import com.ragv2.gateway.controller.RequestContextFilter;
import com.ragv2.gateway.controller.StreamClientDisconnectedException;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_chat_completions_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=["
                + "{\"name\":\"admin\",\"key\":\"admin-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"read\",\"key\":\"read-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"read\"]},"
                + "{\"name\":\"query\",\"key\":\"query-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"query\"]}"
                + "]",
        "rag.limits.max-query-chars=500",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1ChatCompletionsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String READ = "read-key-0123456789abcdef0123456789abcdef";
    private static final String QUERY = "query-key-0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OpenAiController openAiController;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private static String chatBody(String suffix) {
        return "{\"messages\":[{\"role\":\"system\",\"content\":\"sys\"},"
                + "{\"role\":\"user\",\"content\":\"first question\"},"
                + "{\"role\":\"assistant\",\"content\":\"earlier reply\"},"
                + "{\"role\":\"user\",\"content\":\"What is the warranty?\"}]" + suffix + "}";
    }

    private static Map<String, Object> usage() {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", 5);
        usage.put("completion_tokens", 7);
        usage.put("total_tokens", 12);
        return usage;
    }

    private static RagOrchestrator.RetrievalResult retrievalWithHit() {
        Dtos.SearchHit hit = new Dtos.SearchHit(
                "doc-a#chunk-0", "doc-a", "faq.md", 0, "Warranty: 12 months.", 0.9, 0.8, 0.7);
        return new RagOrchestrator.RetrievalResult(
                "What is the warranty?",
                "hybrid",
                List.of(hit),
                List.of(new Dtos.SourceCitation(
                        1, "doc-a", "faq.md", 0, 0.9, 0.8, 0.7, "Warranty: 12 months.")),
                3L,
                4L
        );
    }

    private static RagOrchestrator.RetrievalResult retrievalWithoutHits() {
        return new RagOrchestrator.RetrievalResult(
                "What is the warranty?", "hybrid", List.of(), List.of(), 3L, 4L);
    }

    private static List<JsonNode> parseChatSse(String body) throws Exception {
        String[] parts = body.split("\n\n");
        List<JsonNode> chunks = new ArrayList<>();
        assertThat(parts[parts.length - 1]).isEqualTo("data: [DONE]");
        for (int i = 0; i < parts.length - 1; i++) {
            assertThat(parts[i]).startsWith("data: ");
            chunks.add(MAPPER.readTree(parts[i].substring("data: ".length())));
        }
        return chunks;
    }

    private static void assertOpenAiEnvelope(
            MvcResult result, int status, String type, String code, String message) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        JsonNode root = MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(root.fieldNames()).toIterable().containsExactly("error");
        JsonNode error = root.path("error");
        assertThat(error.path("message").asText()).isEqualTo(message);
        assertThat(error.path("type").asText()).isEqualTo(type);
        assertThat(error.has("param")).isTrue();
        assertThat(error.path("param").isNull()).isTrue();
        assertThat(error.path("code").asText()).isEqualTo(code);
    }

    @Test
    void nonStreamReturnsOpenAiChatCompletionShapeWithUsageAndResolvedModel() throws Exception {
        Dtos.QueryResponse response = new Dtos.QueryResponse(
                "Warranty is 12 months [1].",
                "generated-model",
                "hybrid",
                List.of(),
                new Dtos.QueryTimings(1, 2, 3, 6)
        );
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(response, usage()));

        MvcResult result = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-chat-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\"")))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-chat-1"))
                .andExpect(jsonPath("$.id").value(org.hamcrest.Matchers.matchesPattern("chatcmpl-[0-9a-f-]{36}")))
                .andExpect(jsonPath("$.object").value("chat.completion"))
                .andExpect(jsonPath("$.created").isNumber())
                .andExpect(jsonPath("$.model").value("generated-model"))
                .andExpect(jsonPath("$.choices.length()").value(1))
                .andExpect(jsonPath("$.choices[0].index").value(0))
                .andExpect(jsonPath("$.choices[0].message.role").value("assistant"))
                .andExpect(jsonPath("$.choices[0].message.content").value("Warranty is 12 months [1]."))
                .andExpect(jsonPath("$.choices[0].finish_reason").value("stop"))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(5))
                .andExpect(jsonPath("$.usage.completion_tokens").value(7))
                .andExpect(jsonPath("$.usage.total_tokens").value(12))
                .andReturn();

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("first question")
                .doesNotContain("earlier reply")
                .doesNotContain("tenant-a");

        ArgumentCaptor<Dtos.QueryRequest> captor = ArgumentCaptor.forClass(Dtos.QueryRequest.class);
        verify(orchestrator).queryWithUsage(eq("tenant-a"), captor.capture());
        assertThat(captor.getValue().question()).isEqualTo("What is the warranty?");
        assertThat(captor.getValue().topK()).isNull();
        assertThat(captor.getValue().mode()).isNull();
        assertThat(captor.getValue().docIds()).isNull();
        verify(orchestrator, never()).retrieve(anyString(), any());
    }

    @Test
    void nonStreamModelFallbackAndUsageOmission() throws Exception {
        Dtos.QueryResponse requestedFallback = new Dtos.QueryResponse(
                "Answer", "   ", "hybrid", List.of(), new Dtos.QueryTimings(1, 1, 1, 3));
        Dtos.QueryResponse ragv2Fallback = new Dtos.QueryResponse(
                "Answer", null, "hybrid", List.of(), new Dtos.QueryTimings(1, 1, 1, 3));
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(requestedFallback, null))
                .thenReturn(new RagOrchestrator.QueryOutcome(ragv2Fallback, Map.of()));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("requested-model"))
                .andExpect(jsonPath("$.usage").doesNotExist());

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("ragv2"))
                .andExpect(jsonPath("$.usage").doesNotExist());
    }

    @Test
    void nonStreamZeroHitsFallbackContentMapsAndErrorsUseOpenAiEnvelope() throws Exception {
        Dtos.QueryResponse fallback = new Dtos.QueryResponse(
                RagOrchestrator.NO_HITS_ANSWER, null, "hybrid", List.of(),
                new Dtos.QueryTimings(1, 1, 0, 2));
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(fallback, null));
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.choices[0].message.content").value(RagOrchestrator.NO_HITS_ANSWER))
                .andExpect(jsonPath("$.choices[0].finish_reason").value("stop"));

        MvcResult validation = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"tools\":[]}"))
                .andReturn();
        assertOpenAiEnvelope(validation, 400, "invalid_request_error", "validation_error",
                "Field 'tools' is not supported.");

        MvcResult tooLong = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\""
                                + "x".repeat(501) + "\"}]}"))
                .andReturn();
        assertOpenAiEnvelope(tooLong, 400, "invalid_request_error", "validation_error",
                "Question exceeds maximum length of 500 characters.");

        MvcResult badJson = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken"))
                .andReturn();
        assertOpenAiEnvelope(badJson, 400, "invalid_request_error", "validation_error",
                "Malformed request body.");

        MvcResult missingAuth = mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andReturn();
        assertOpenAiEnvelope(missingAuth, 401, "invalid_request_error", "unauthorized",
                "Authentication required.");

        MvcResult readOnly = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + READ)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andReturn();
        assertOpenAiEnvelope(readOnly, 403, "invalid_request_error", "forbidden",
                "API key lacks required permission 'query'.");

        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenThrow(new UpstreamServiceException(502, "ai-python", "raw secret detail"));
        MvcResult upstream = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andReturn();
        assertOpenAiEnvelope(upstream, 502, "server_error", "upstream_unavailable",
                "Upstream service returned an error.");
        assertThat(upstream.getResponse().getContentAsString()).doesNotContain("raw secret detail");
    }

    @Test
    void streamingChatEmitsOpenAiChunkSequenceWithRequestedModelAndMdc() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        AtomicReference<String> mdcInside = new AtomicReference<>();
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            mdcInside.set(MDC.get("request_id"));
            handler.onDelta("Warranty ");
            handler.onDelta("is 12 months [1].");
            handler.onDone("upstream-model", usage());
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-chat-stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(header().string("X-Request-Id", "req-chat-stream"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<JsonNode> chunks = parseChatSse(body);
        assertThat(chunks).hasSize(4);
        String id = chunks.get(0).path("id").asText();
        long created = chunks.get(0).path("created").asLong();
        for (JsonNode chunk : chunks) {
            assertThat(chunk.path("id").asText()).isEqualTo(id);
            assertThat(chunk.path("object").asText()).isEqualTo("chat.completion.chunk");
            assertThat(chunk.path("created").asLong()).isEqualTo(created);
            assertThat(chunk.path("model").asText()).isEqualTo("requested-model");
            assertThat(chunk.path("choices")).hasSize(1);
            assertThat(chunk.path("choices").get(0).path("index").asInt()).isZero();
        }
        JsonNode roleDelta = chunks.get(0).path("choices").get(0).path("delta");
        assertThat(roleDelta.fieldNames()).toIterable().containsExactly("role");
        assertThat(roleDelta.path("role").asText()).isEqualTo("assistant");
        assertThat(chunks.get(0).path("choices").get(0).has("finish_reason")).isTrue();
        assertThat(chunks.get(0).path("choices").get(0).path("finish_reason").isNull()).isTrue();
        assertThat(chunks.get(0).has("usage")).isFalse();

        assertThat(chunks.get(1).path("choices").get(0).path("delta").fieldNames()).toIterable()
                .containsExactly("content");
        assertThat(chunks.get(1).path("choices").get(0).path("delta").path("content").asText())
                .isEqualTo("Warranty ");
        assertThat(chunks.get(1).path("choices").get(0).path("finish_reason").isNull()).isTrue();
        assertThat(chunks.get(2).path("choices").get(0).path("delta").path("content").asText())
                .isEqualTo("is 12 months [1].");
        assertThat(chunks.get(2).has("usage")).isFalse();

        JsonNode finalChunk = chunks.get(3);
        assertThat(finalChunk.path("choices").get(0).path("delta").isEmpty()).isTrue();
        assertThat(finalChunk.path("choices").get(0).path("finish_reason").asText()).isEqualTo("stop");
        assertThat(finalChunk.path("usage").path("prompt_tokens").asInt()).isEqualTo(5);
        assertThat(finalChunk.path("usage").path("completion_tokens").asInt()).isEqualTo(7);
        assertThat(finalChunk.path("usage").path("total_tokens").asInt()).isEqualTo(12);
        assertThat(mdcInside.get()).isEqualTo("req-chat-stream");
        assertThat(MDC.get("request_id")).isNull();

        ArgumentCaptor<Dtos.QueryRequest> captor = ArgumentCaptor.forClass(Dtos.QueryRequest.class);
        verify(orchestrator).retrieve(eq("tenant-a"), captor.capture());
        assertThat(captor.getValue().question()).isEqualTo("What is the warranty?");
        verify(orchestrator, never()).queryWithUsage(anyString(), any());
    }

    @Test
    void streamingChatEmitsExactlyOneCompletionLogOnlyAfterStreamCompletes() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("Answer");
            handler.onDone("upstream-model", usage());
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        Logger logger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        ListAppender<ILoggingEvent> completionLogs = new ListAppender<>();
        completionLogs.start();
        logger.addAppender(completionLogs);
        try {
            MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                            .header("Authorization", "Bearer " + QUERY)
                            .header("X-Request-Id", "req-chat-completion")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            assertThat(completionLogs.list).isEmpty();

            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .asyncDispatch(asyncResult))
                    .andExpect(status().isOk())
                    .andReturn();

            assertThat(completionLogs.list).hasSize(1);
            ILoggingEvent event = completionLogs.list.get(0);
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-chat-completion");
            assertThat(event.getFormattedMessage())
                    .startsWith("request completed method=POST path=/v1/chat/completions status=200 duration_ms=");
            assertThat(MDC.get("request_id")).isNull();
        } finally {
            logger.detachAppender(completionLogs);
            completionLogs.stop();
        }
    }

    @Test
    void streamingChatWithoutRequestedModelUsesRagv2AndOmitsUsageWhenNull() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("Only delta");
            handler.onDone("upstream-model", null);
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<JsonNode> chunks = parseChatSse(body);
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(chunk.path("model").asText()).isEqualTo("ragv2"));
        JsonNode finalChunk = chunks.get(chunks.size() - 1);
        assertThat(finalChunk.path("choices").get(0).path("finish_reason").asText()).isEqualTo("stop");
        assertThat(finalChunk.has("usage")).isFalse();
    }

    @Test
    void streamingChatZeroHitsEmitsFallbackContentWithoutCallingUpstreamGeneration() throws Exception {
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrievalWithoutHits());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<JsonNode> chunks = parseChatSse(body);
        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(0).path("choices").get(0).path("delta").path("role").asText())
                .isEqualTo("assistant");
        assertThat(chunks.get(1).path("choices").get(0).path("delta").path("content").asText())
                .isEqualTo(RagOrchestrator.NO_HITS_ANSWER);
        assertThat(chunks.get(2).path("choices").get(0).path("delta").isEmpty()).isTrue();
        assertThat(chunks.get(2).path("choices").get(0).path("finish_reason").asText()).isEqualTo("stop");
        assertThat(chunks.get(2).has("usage")).isFalse();
        verify(orchestrator, never()).streamAnswer(any(), any());
    }

    @Test
    void streamingChatMidStreamErrorWritesErrorEventAndDone() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("partial");
            throw new UpstreamServiceException(502, "ai-python", "secret provider detail");
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).endsWith(
                "data: {\"error\":{\"message\":\"Upstream generation failed.\","
                        + "\"type\":\"server_error\",\"code\":\"upstream_unavailable\"}}\n\n"
                        + "data: [DONE]\n\n");
        assertThat(body).contains("\"content\":\"partial\"");
        assertThat(body).doesNotContain("\"finish_reason\":\"stop\"");
        assertThat(body).doesNotContain("secret provider detail");
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void streamingChatClientDisconnectIsSilentWithoutErrorOrDone() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("partial");
            throw new StreamClientDisconnectedException("client closed");
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"content\":\"partial\"");
        assertThat(body).doesNotContain("upstream_unavailable");
        assertThat(body).doesNotContain("[DONE]");
        assertThat(body).doesNotContain("\"finish_reason\":\"stop\"");
    }

    private static final class FailingOutputStream extends OutputStream {
        int writes;

        @Override
        public void write(int b) throws IOException {
            writes++;
            throw new IOException("broken pipe");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            writes++;
            throw new IOException("broken pipe");
        }
    }

    @Test
    void streamingChatOutputStreamIOExceptionIsSilent() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, "req-chat-direct");
        request.setAttribute("rag.tenant", "tenant-a");
        JsonNode body = MAPPER.readTree(chatBody(",\"stream\":true"));
        ResponseEntity<?> response = openAiController.chatCompletions(body, request);
        assertThat(response.getBody()).isInstanceOf(StreamingResponseBody.class);
        FailingOutputStream failing = new FailingOutputStream();
        assertThatCode(() -> ((StreamingResponseBody) response.getBody()).writeTo(failing))
                .doesNotThrowAnyException();
        assertThat(failing.writes).isEqualTo(1);
        verify(orchestrator, never()).streamAnswer(any(), any());
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void nonStreamChatRejectsUnsupportedAcceptWith406() throws Exception {
        Dtos.QueryResponse response = new Dtos.QueryResponse(
                "Answer", "generated-model", "hybrid", List.of(),
                new Dtos.QueryTimings(1, 2, 3, 6));
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(response, null));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("Accept", "text/plain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody("")))
                .andExpect(status().isNotAcceptable());
    }

    @Test
    void streamingChatRetrievalErrorReturnsNormalJsonErrorBeforeStream() throws Exception {
        when(orchestrator.retrieve(eq("tenant-a"), any()))
                .thenThrow(new UpstreamServiceException(503, "ai-python", "wrong generation should be 503"));

        MvcResult result = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-chat-retrieval-error")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"stream\":true")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().string("X-Request-Id", "req-chat-retrieval-error"))
                .andReturn();
        assertOpenAiEnvelope(result, 503, "server_error", "service_unavailable",
                "Upstream service is temporarily unavailable.");
        assertThat(result.getRequest().isAsyncStarted()).isFalse();
    }

    @Test
    void streamingChatDemoModeUsesEffectiveModelForHitsAndZeroHits() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "generation_mode", "demo",
                "effective_text_model", "demo-extractive"));
        RagOrchestrator.RetrievalResult retrieval = retrievalWithHit();
        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("Answer");
            handler.onDone("upstream-ignored", null);
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(parseChatSse(body)).isNotEmpty().allSatisfy(chunk ->
                assertThat(chunk.path("model").asText()).isEqualTo("demo-extractive"));

        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrievalWithoutHits());
        MvcResult zeroHitAsync = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String zeroHitBody = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(zeroHitAsync))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(parseChatSse(zeroHitBody)).isNotEmpty().allSatisfy(chunk ->
                assertThat(chunk.path("model").asText()).isEqualTo("demo-extractive"));
    }

    @Test
    void nonStreamDemoZeroHitUsesDemoExtractiveModel() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "generation_mode", "demo",
                "effective_text_model", "demo-extractive"));
        Dtos.QueryResponse zeroHit = new Dtos.QueryResponse(
                RagOrchestrator.NO_HITS_ANSWER, null, "hybrid", List.of(), new Dtos.QueryTimings(1, 1, 1, 3));
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(zeroHit, null));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("demo-extractive"));
    }

    @Test
    void cloudZeroHitPreservesRequestedModelAndProbeFailureFallsBack() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "generation_mode", "cloud",
                "effective_text_model", "cloud-effective-model"));
        Dtos.QueryResponse zeroHit = new Dtos.QueryResponse(
                RagOrchestrator.NO_HITS_ANSWER, null, "hybrid", List.of(), new Dtos.QueryTimings(1, 1, 1, 3));
        when(orchestrator.queryWithUsage(eq("tenant-a"), any()))
                .thenReturn(new RagOrchestrator.QueryOutcome(zeroHit, null));
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("requested-model"));

        when(orchestrator.retrieve(eq("tenant-a"), any())).thenReturn(retrievalWithoutHits());
        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\",\"stream\":true")))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(parseChatSse(body)).isNotEmpty().allSatisfy(chunk ->
                assertThat(chunk.path("model").asText()).isEqualTo("requested-model"));

        when(aiPythonClient.health()).thenThrow(new RuntimeException("probe failed"));
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(chatBody(",\"model\":\"requested-model\"")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("requested-model"));
    }
}
