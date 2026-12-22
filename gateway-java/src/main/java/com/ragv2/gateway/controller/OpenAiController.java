package com.ragv2.gateway.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.OpenAiDtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.security.RequestIdentity;
import com.ragv2.gateway.service.HealthProbeService;
import com.ragv2.gateway.service.RagOrchestrator;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

@RestController
public class OpenAiController {
    private static final Logger LOG = LoggerFactory.getLogger(OpenAiController.class);
    private static final String SERVICE = "ai-python";
    private static final String DEFAULT_MODEL = "ragv2";
    private static final String MODEL_OWNER = "hybrid-rag-engine-v2";
    private static final String NO_HITS_ANSWER = RagOrchestrator.NO_HITS_ANSWER;

    private final AiPythonClient aiPythonClient;
    private final RagOrchestrator orchestrator;
    private final LimitsProperties limits;
    private final ObjectMapper objectMapper;
    private final HealthProbeService healthProbeService;

    public OpenAiController(
            AiPythonClient aiPythonClient,
            RagOrchestrator orchestrator,
            LimitsProperties limits,
            ObjectMapper objectMapper,
            HealthProbeService healthProbeService
    ) {
        this.aiPythonClient = aiPythonClient;
        this.orchestrator = orchestrator;
        this.limits = limits;
        this.objectMapper = objectMapper;
        this.healthProbeService = healthProbeService;
    }

    @PostMapping("/v1/embeddings")
    public ResponseEntity<OpenAiDtos.EmbeddingResponse> embeddings(
            @RequestBody JsonNode body,
            HttpServletRequest request
    ) {
        OpenAiValidation.EmbeddingInput input = OpenAiValidation.parseEmbeddingRequest(body);
        Dtos.EmbedResponse response = aiPythonClient.embed(input.inputs());
        List<List<Double>> vectors = response == null ? null : response.vectors();
        if (vectors == null || vectors.size() != input.inputs().size()) {
            throw mismatch();
        }
        List<OpenAiDtos.EmbeddingData> data = new ArrayList<>(vectors.size());
        for (int i = 0; i < vectors.size(); i++) {
            List<Double> vector = vectors.get(i);
            if (vector == null || vector.isEmpty()) {
                throw mismatch();
            }
            data.add(new OpenAiDtos.EmbeddingData("embedding", i, vector));
        }
        String model = resolveModel(response.model(), input.model());
        Map<String, Object> usage = normalizeUsage(response.usage());
        return ResponseEntity.ok(new OpenAiDtos.EmbeddingResponse("list", data, model, usage));
    }

    @GetMapping("/v1/models")
    public OpenAiDtos.ModelList models() {
        List<OpenAiDtos.ModelEntry> data = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        addModel(data, seen, DEFAULT_MODEL);

        Map<String, Object> health = null;
        try {
            health = healthProbeService.aiPythonHealth();
        } catch (Exception ignored) {
            // Best-effort discovery: models still lists ragv2 when ai-python is down.
        }
        if (health != null && "ok".equals(health.get("status"))) {
            if (advertisesEmbedding(health.get("embedding_mode"))) {
                addDiscoveredModel(data, seen, health.get("effective_embedding_model"));
            }
            if (advertisesGeneration(health.get("generation_mode"))) {
                addDiscoveredModel(data, seen, health.get("effective_text_model"));
            }
        }
        return new OpenAiDtos.ModelList("list", data);
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<?> chatCompletions(
            @RequestBody JsonNode body,
            HttpServletRequest request
    ) {
        OpenAiValidation.ChatInput chat = OpenAiValidation.parseChatRequest(body, limits);
        String tenantId = RequestIdentity.from(request).tenant();
        Dtos.QueryRequest queryRequest = new Dtos.QueryRequest(chat.question(), null, null, null);
        String id = "chatcmpl-" + UUID.randomUUID();
        long created = Instant.now().getEpochSecond();

        if (!chat.stream()) {
            RagOrchestrator.QueryOutcome outcome = orchestrator.queryWithUsage(tenantId, queryRequest);
            Map<String, Object> usage = normalizeUsage(outcome.usage());
            String model = resolveModel(outcome.response().model(), chat.model());
            if (outcome.response().model() == null || outcome.response().model().isBlank()) {
                model = effectiveStreamingModel(chat.model(), healthProbeService.aiPythonHealth());
            }
            OpenAiDtos.ChatCompletionResponse response = new OpenAiDtos.ChatCompletionResponse(
                    id,
                    "chat.completion",
                    created,
                    model,
                    List.of(new OpenAiDtos.ChatChoice(
                            0,
                            new OpenAiDtos.ChatMessage("assistant", outcome.response().answer()),
                            "stop"
                    )),
                    usage
            );
            return ResponseEntity.ok(response);
        }

        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve(tenantId, queryRequest);
        // Record embed/search immediately after retrieval, before any chunk
        // write, so an early client disconnect cannot lose these stages.
        orchestrator.recordRetrievalStages(retrieval);
        String requestId = ProblemDetails.requestId(request);
        String streamingModel = chat.model() != null && !chat.model().isBlank()
                ? chat.model()
                : DEFAULT_MODEL;
        RequestContextFilter.CompletionContext completion =
                RequestContextFilter.captureCompletion(request);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("X-Accel-Buffering", "no")
                .body((StreamingResponseBody) output -> writeChatStream(
                        output, retrieval, requestId, id, created, streamingModel, completion));
    }

    private void writeChatStream(
            OutputStream output,
            RagOrchestrator.RetrievalResult retrieval,
            String requestId,
            String id,
            long created,
            String model,
            RequestContextFilter.CompletionContext completion
    ) {
        try {
            MDC.put("request_id", requestId);
            final String resolvedModel = effectiveStreamingModel(model, healthProbeService.aiPythonHealth());
            writeChatData(output, chunk(id, created, resolvedModel,
                    new OpenAiDtos.ChatDelta("assistant", null), null, null));

            if (retrieval.hits() == null || retrieval.hits().isEmpty()) {
                writeChatData(output, chunk(id, created, resolvedModel,
                        new OpenAiDtos.ChatDelta(null, NO_HITS_ANSWER), null, null));
                writeChatData(output, chunk(id, created, resolvedModel,
                        new OpenAiDtos.ChatDelta(null, null), "stop", null));
                writeChatDone(output);
                return;
            }

            AtomicReference<Map<String, Object>> capturedUsage = new AtomicReference<>();
            try {
                orchestrator.streamAnswer(retrieval, new AiPythonClient.StreamHandler() {
                    @Override
                    public void onDelta(String text) {
                        if (text == null || text.isEmpty()) {
                            return;
                        }
                        writeChatData(output, chunk(id, created, resolvedModel,
                                new OpenAiDtos.ChatDelta(null, text), null, null));
                    }

                    @Override
                    public void onDone(String doneModel, Map<String, Object> usage) {
                        capturedUsage.set(normalizeUsage(usage));
                    }
                });
            } catch (StreamClientDisconnectedException ex) {
                // Client disconnected: stop silently without an error event or [DONE].
                return;
            } catch (RuntimeException ex) {
                LOG.warn(
                        "Chat stream failed request_id={} error_type={}",
                        requestId,
                        ex.getClass().getSimpleName()
                );
                try {
                    Map<String, Object> errorDetails = new LinkedHashMap<>();
                    errorDetails.put("message", "Upstream generation failed.");
                    errorDetails.put("type", "server_error");
                    errorDetails.put("code", "upstream_unavailable");
                    Map<String, Object> errorEvent = new LinkedHashMap<>();
                    errorEvent.put("error", errorDetails);
                    writeChatData(output, errorEvent);
                    writeChatDone(output);
                } catch (StreamClientDisconnectedException ignored) {
                    // Client went away while writing the error event.
                } catch (RuntimeException ignored) {
                    // Do not propagate write failures on a dead socket.
                }
                return;
            }

            writeChatData(output, chunk(id, created, resolvedModel,
                    new OpenAiDtos.ChatDelta(null, null), "stop", capturedUsage.get()));
            writeChatDone(output);
        } catch (StreamClientDisconnectedException ex) {
            // Client disconnected while writing initial/final chunks: stop silently.
        } finally {
            try {
                completion.logCompleted(200);
            } finally {
                MDC.remove("request_id");
            }
        }
    }

    private static OpenAiDtos.ChatCompletionChunk chunk(
            String id,
            long created,
            String model,
            OpenAiDtos.ChatDelta delta,
            String finishReason,
            Map<String, Object> usage
    ) {
        return new OpenAiDtos.ChatCompletionChunk(
                id,
                "chat.completion.chunk",
                created,
                model,
                List.of(new OpenAiDtos.ChatChunkChoice(0, delta, finishReason)),
                usage
        );
    }

    private void writeChatData(OutputStream output, Object payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize chat SSE payload.", ex);
        }
        byte[] bytes = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        try {
            output.write(bytes);
            output.flush();
        } catch (IOException ex) {
            throw new StreamClientDisconnectedException("Client disconnected while streaming chat response.", ex);
        }
    }

    private static void writeChatDone(OutputStream output) {
        byte[] bytes = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);
        try {
            output.write(bytes);
            output.flush();
        } catch (IOException ex) {
            throw new StreamClientDisconnectedException("Client disconnected while streaming chat response.", ex);
        }
    }

    private static Map<String, Object> normalizeUsage(Map<String, Object> usage) {
        return usage == null || usage.isEmpty() ? null : usage;
    }

    private static UpstreamServiceException mismatch() {
        return new UpstreamServiceException(502, SERVICE, "Embedding response did not match request.");
    }

    static String resolveModel(String actual, String requested) {
        if (actual != null && !actual.isBlank()) {
            return actual;
        }
        if (requested != null && !requested.isBlank()) {
            return requested;
        }
        return DEFAULT_MODEL;
    }

    private static boolean advertisesEmbedding(Object mode) {
        return "cloud".equals(mode) || "external".equals(mode) || "ollama".equals(mode);
    }

    private static boolean advertisesGeneration(Object mode) {
        return "cloud".equals(mode) || "external".equals(mode);
    }

    private static String effectiveStreamingModel(String requested, Map<String, Object> health) {
        if (health != null && "ok".equals(health.get("status"))
                && "demo".equals(health.get("generation_mode"))) {
            Object effective = health.get("effective_text_model");
            if (effective instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        if (requested != null && !requested.isBlank()) {
            return requested;
        }
        return DEFAULT_MODEL;
    }

    private static void addModel(List<OpenAiDtos.ModelEntry> data, Set<String> seen, String id) {
        if (seen.add(id)) {
            data.add(new OpenAiDtos.ModelEntry(id, "model", 0L, MODEL_OWNER));
        }
    }

    private static void addDiscoveredModel(List<OpenAiDtos.ModelEntry> data, Set<String> seen, Object value) {
        if (!(value instanceof String id) || id.isBlank() || DEFAULT_MODEL.equals(id)) {
            return;
        }
        addModel(data, seen, id);
    }
}
