package com.ragv2.gateway.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

public final class V1Dtos {
    private V1Dtos() {
    }

    public record IngestJsonRequest(
            String text,
            String filename,
            @JsonProperty("doc_id") String docId
    ) {
    }

    public record QueryRequest(
            String question,
            @JsonProperty("top_k") Integer topK,
            String mode,
            @JsonProperty("doc_ids") List<String> docIds
    ) {
    }

    public record IngestResponse(
            @JsonProperty("doc_id") String docId,
            String filename,
            String status,
            int chunks,
            boolean created
    ) {
    }

    public record Source(
            @JsonProperty("citation_id") int citationId,
            @JsonProperty("doc_id") String docId,
            String filename,
            @JsonProperty("chunk_index") int chunkIndex,
            String snippet,
            double score
    ) {
    }

    public record QueryResponse(
            String answer,
            String model,
            String mode,
            List<Source> sources
    ) {
    }

    public record Document(
            @JsonProperty("doc_id") String docId,
            String filename,
            @JsonProperty("content_type") String contentType,
            @JsonProperty("size_bytes") long sizeBytes,
            String status,
            @JsonProperty("chunk_count") int chunkCount,
            @JsonProperty("created_at") Instant createdAt
    ) {
    }

    public record HealthResponse(
            String status,
            long documents,
            long chunks
    ) {
    }
}
