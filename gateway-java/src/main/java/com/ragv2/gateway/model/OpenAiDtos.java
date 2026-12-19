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
}
