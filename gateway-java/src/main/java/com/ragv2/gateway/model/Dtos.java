package com.ragv2.gateway.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class Dtos {
    private Dtos() {}

    public record DocumentRecord(
            @JsonProperty("doc_id") String docId,
            String filename,
            @JsonProperty("content_type") String contentType,
            @JsonProperty("size_bytes") long sizeBytes,
            String status,
            @JsonProperty("chunk_count") int chunkCount,
            @JsonProperty("error_message") String errorMessage,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("metadata") Map<String, String> metadata
    ) {
        public DocumentRecord {
            metadata = metadata == null ? Map.of() : metadata;
        }

        public DocumentRecord(
                String docId,
                String filename,
                String contentType,
                long sizeBytes,
                String status,
                int chunkCount,
                String errorMessage,
                Instant createdAt
        ) {
            this(docId, filename, contentType, sizeBytes, status, chunkCount, errorMessage, createdAt, Map.of());
        }
    }

    // --- ai-python contracts ---
    public record ParseResponse(
            String filename,
            String text,
            @JsonProperty("char_count") int charCount,
            @JsonProperty("page_count") Integer pageCount
    ) {}

    public record EmbedRequest(List<String> texts) {}

    public record EmbedResponse(
            List<List<Double>> vectors,
            String model,
            int dim,
            Map<String, Object> usage
    ) {
        public EmbedResponse(List<List<Double>> vectors, String model, int dim) {
            this(vectors, model, dim, null);
        }
    }

    public record GenerateChunk(
            @JsonProperty("citation_id") int citationId,
            String filename,
            String text
    ) {}

    public record GenerateRequest(
            String question,
            List<GenerateChunk> chunks
    ) {}

    public record GenerateResponse(
            String answer,
            String model,
            Map<String, Object> usage
    ) {}

    // --- engine-rust contracts ---
    public record ChunkRequest(
            @JsonProperty("doc_id") String docId,
            String text,
            @JsonProperty("chunk_size") int chunkSize,
            @JsonProperty("chunk_overlap") int chunkOverlap
    ) {}

    public record ChunkItem(
            @JsonProperty("chunk_id") String chunkId,
            int index,
            String text,
            @JsonProperty("char_start") int charStart,
            @JsonProperty("char_end") int charEnd
    ) {}

    public record ChunkResponse(List<ChunkItem> chunks) {}

    public record IndexChunk(
            @JsonProperty("chunk_id") String chunkId,
            int index,
            String text,
            List<Double> vector
    ) {}

    public record IndexRequest(
            @JsonProperty("tenant_id") String tenantId,
            @JsonProperty("doc_id") String docId,
            String filename,
            int dim,
            List<IndexChunk> chunks,
            @JsonProperty("metadata") Map<String, String> metadata
    ) {
        public IndexRequest {
            metadata = metadata == null ? Map.of() : metadata;
        }

        public IndexRequest(String tenantId, String docId, String filename, int dim, List<IndexChunk> chunks) {
            this(tenantId, docId, filename, dim, chunks, Map.of());
        }

        public IndexRequest(String docId, String filename, int dim, List<IndexChunk> chunks) {
            this("default", docId, filename, dim, chunks, Map.of());
        }
    }

    public record IndexResponse(
            @JsonProperty("doc_id") String docId,
            @JsonProperty("indexed_chunks") int indexedChunks,
            @JsonProperty("total_chunks") int totalChunks,
            int dim
    ) {}

    public record SearchRequest(
            @JsonProperty("tenant_id") String tenantId,
            @JsonProperty("query_text") String queryText,
            @JsonProperty("query_vector") List<Double> queryVector,
            @JsonProperty("top_k") int topK,
            String mode,
            @JsonProperty("doc_ids") List<String> docIds,
            @JsonProperty("metadata_filters") Map<String, String> metadataFilters,
            @JsonProperty("vector_weight") Double vectorWeight,
            @JsonProperty("bm25_weight") Double bm25Weight,
            @JsonProperty("rerank") String rerank,
            @JsonProperty("rerank_lambda") Double rerankLambda
    ) {
        public SearchRequest(
                String tenantId,
                String queryText,
                List<Double> queryVector,
                int topK,
                String mode,
                List<String> docIds,
                Map<String, String> metadataFilters,
                Double vectorWeight,
                Double bm25Weight
        ) {
            this(
                    tenantId, queryText, queryVector, topK, mode, docIds,
                    metadataFilters, vectorWeight, bm25Weight, null, null
            );
        }

        public SearchRequest(
                String tenantId,
                String queryText,
                List<Double> queryVector,
                int topK,
                String mode,
                List<String> docIds,
                Map<String, String> metadataFilters
        ) {
            this(
                    tenantId, queryText, queryVector, topK, mode, docIds,
                    metadataFilters, null, null, null, null
            );
        }

        public SearchRequest(
                String tenantId,
                String queryText,
                List<Double> queryVector,
                int topK,
                String mode,
                List<String> docIds
        ) {
            this(tenantId, queryText, queryVector, topK, mode, docIds, null, null, null, null, null);
        }

        public SearchRequest(String queryText, List<Double> queryVector, int topK, String mode, List<String> docIds) {
            this("default", queryText, queryVector, topK, mode, docIds, null, null, null, null, null);
        }
    }

    public record SearchHit(
            @JsonProperty("chunk_id") String chunkId,
            @JsonProperty("doc_id") String docId,
            String filename,
            int index,
            String text,
            double score,
            @JsonProperty("vector_score") double vectorScore,
            @JsonProperty("bm25_score") double bm25Score
    ) {}

    public record SearchResponse(List<SearchHit> results) {}

    public record DeleteIndexResponse(
            @JsonProperty("doc_id") String docId,
            @JsonProperty("removed_chunks") int removedChunks
    ) {}

    // --- Public gateway responses ---
    public record IngestTimings(
            long parse,
            long chunk,
            long embed,
            long index,
            long total
    ) {}

    public record IngestResponse(
            DocumentRecord document,
            @JsonProperty("timings_ms") IngestTimings timingsMs
    ) {}

    public record QueryRequest(
            String question,
            @JsonProperty("top_k") Integer topK,
            String mode,
            @JsonProperty("doc_ids") List<String> docIds,
            @JsonProperty("metadata_filters") Map<String, String> metadataFilters,
            @JsonProperty("vector_weight") Double vectorWeight,
            @JsonProperty("bm25_weight") Double bm25Weight,
            @JsonProperty("rerank") String rerank,
            @JsonProperty("rerank_lambda") Double rerankLambda
    ) {
        public QueryRequest(String question, Integer topK, String mode, List<String> docIds) {
            this(question, topK, mode, docIds, null, null, null, null, null);
        }
    }

    public record SourceCitation(
            @JsonProperty("citation_id") int citationId,
            @JsonProperty("doc_id") String docId,
            String filename,
            @JsonProperty("chunk_index") int chunkIndex,
            double score,
            @JsonProperty("vector_score") double vectorScore,
            @JsonProperty("bm25_score") double bm25Score,
            String snippet
    ) {}

    public record QueryTimings(
            long embed,
            long search,
            long generate,
            long total
    ) {}

    public record QueryResponse(
            String answer,
            String model,
            String mode,
            List<SourceCitation> sources,
            @JsonProperty("timings_ms") QueryTimings timingsMs
    ) {}
}
