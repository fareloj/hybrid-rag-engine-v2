package com.ragv2.gateway.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

public final class OpenAiDtos {
    private OpenAiDtos() {
    }

    public record EmbeddingData(
            String object,
            int index,
            List<Double> embedding
    ) {
    }

    public record EmbeddingResponse(
            String object,
            List<EmbeddingData> data,
            String model,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> usage
    ) {
    }

    public record ModelEntry(
            String id,
            String object,
            long created,
            @JsonProperty("owned_by") String ownedBy
    ) {
    }

    public record ModelList(
            String object,
            List<ModelEntry> data
    ) {
    }

    public record ChatMessage(
            String role,
            String content
    ) {
    }

    public record ChatChoice(
            int index,
            ChatMessage message,
            @JsonProperty("finish_reason") String finishReason
    ) {
    }

    public record ChatCompletionResponse(
            String id,
            String object,
            long created,
            String model,
            List<ChatChoice> choices,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> usage
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ChatDelta(
            @JsonInclude(JsonInclude.Include.NON_NULL) String role,
            @JsonInclude(JsonInclude.Include.NON_NULL) String content
    ) {
    }

    public record ChatChunkChoice(
            int index,
            ChatDelta delta,
            @JsonProperty("finish_reason") String finishReason
    ) {
    }

    public record ChatCompletionChunk(
            String id,
            String object,
            long created,
            String model,
            List<ChatChunkChoice> choices,
            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> usage
    ) {
    }
}
