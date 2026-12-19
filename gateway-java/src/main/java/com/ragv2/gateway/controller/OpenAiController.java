package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.OpenAiDtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
public class OpenAiController {
    private static final String SERVICE = "ai-python";
    private static final String DEFAULT_MODEL = "ragv2";
    private static final String MODEL_OWNER = "hybrid-rag-engine-v2";

    private final AiPythonClient aiPythonClient;

    public OpenAiController(AiPythonClient aiPythonClient) {
        this.aiPythonClient = aiPythonClient;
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
        Map<String, Object> usage = response.usage();
        if (usage != null && usage.isEmpty()) {
            usage = null;
        }
        return ResponseEntity.ok(new OpenAiDtos.EmbeddingResponse("list", data, model, usage));
    }

    @GetMapping("/v1/models")
    public OpenAiDtos.ModelList models() {
        List<OpenAiDtos.ModelEntry> data = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        addModel(data, seen, DEFAULT_MODEL);

        Map<String, Object> health = null;
        try {
            health = aiPythonClient.health();
        } catch (Exception ignored) {
            // Best-effort discovery: models still lists ragv2 when ai-python is down.
        }
        if (health != null && !"unreachable".equals(health.get("status"))) {
            addDiscoveredModel(data, seen, health.get("embedding_model"));
            addDiscoveredModel(data, seen, health.get("text_model"));
        }
        return new OpenAiDtos.ModelList("list", data);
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
