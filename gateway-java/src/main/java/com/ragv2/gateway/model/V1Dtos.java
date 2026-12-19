package com.ragv2.gateway.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class V1Dtos {
    private V1Dtos() {
    }

    public record IngestJsonRequest(
            String text,
            String filename,
            @JsonProperty("doc_id") String docId,
            @JsonProperty("metadata") Map<String, String> metadata
    ) {
        public IngestJsonRequest(String text, String filename, String docId) {
            this(text, filename, docId, Map.of());
        }
    }

    public record QueryRequest(
            String question,
            @JsonProperty("top_k") Integer topK,
            String mode,
            @JsonProperty("doc_ids") List<String> docIds,
            @JsonProperty("metadata_filters") Map<String, String> metadataFilters,
            @JsonProperty("vector_weight") Double vectorWeight,
            @JsonProperty("bm25_weight") Double bm25Weight,
            @JsonProperty("rerank") String rerank,
            @JsonProperty("rerank_lambda") Double rerankLambda,
            Boolean stream
    ) {
        public QueryRequest {
            stream = Boolean.TRUE.equals(stream);
        }

        public QueryRequest(
                String question,
                Integer topK,
                String mode,
                List<String> docIds,
                Map<String, String> metadataFilters,
                Double vectorWeight,
                Double bm25Weight,
                String rerank,
                Double rerankLambda
        ) {
            this(question, topK, mode, docIds, metadataFilters, vectorWeight, bm25Weight, rerank, rerankLambda, false);
        }

        public QueryRequest(
                String question,
                Integer topK,
                String mode,
                List<String> docIds,
                Map<String, String> metadataFilters,
                Double vectorWeight,
                Double bm25Weight
        ) {
            this(question, topK, mode, docIds, metadataFilters, vectorWeight, bm25Weight, null, null, false);
        }

        public QueryRequest(
                String question,
                Integer topK,
                String mode,
                List<String> docIds,
                Map<String, String> metadataFilters
        ) {
            this(question, topK, mode, docIds, metadataFilters, null, null, null, null, false);
        }

        public QueryRequest(String question, Integer topK, String mode, List<String> docIds) {
            this(question, topK, mode, docIds, null, null, null, null, null, false);
        }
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
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("metadata") Map<String, String> metadata
    ) {
        public Document {
            metadata = metadata == null ? Map.of() : metadata;
        }

        public Document(
                String docId,
                String filename,
                String contentType,
                long sizeBytes,
                String status,
                int chunkCount,
                Instant createdAt
        ) {
            this(docId, filename, contentType, sizeBytes, status, chunkCount, createdAt, Map.of());
        }
    }

    public record IngestJobError(
            String code,
            String message
    ) {
    }

    public record IngestJobResponse(
            @JsonProperty("job_id") String jobId,
            String status,
            String stage,
            @JsonProperty("doc_id") String docId,
            String filename,
            Boolean created,
            Integer chunks,
            IngestJobError error,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt
    ) {
    }

    public record HealthResponse(
            String status,
            long documents,
            long chunks
    ) {
    }
}
