package com.ragv2.gateway.service;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.repository.DocumentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

@Service
public class RagOrchestrator {
    private static final Logger LOG = LoggerFactory.getLogger(RagOrchestrator.class);
    public static final String NO_HITS_ANSWER =
            "No relevant passages found in the indexed knowledge base to answer this question.";
    private static final Set<String> SUPPORTED_EXTS = Set.of(".pdf", ".md", ".txt", ".png", ".jpg", ".jpeg", ".webp");
    private static final Set<String> VALID_MODES = Set.of("hybrid", "vector", "bm25");
    private static final Pattern DOC_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final ExecutorService HEALTH_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final AppProperties properties;
    private final DocumentRepository repository;
    private final AiPythonClient aiPythonClient;
    private final EngineRustClient engineRustClient;
    private final GatewayMetrics metrics;
    private final Object[] docLocks = createDocLocks();

    private static Object[] createDocLocks() {
        Object[] locks = new Object[64];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object lockFor(String tenantId, String docId) {
        return docLocks[Math.floorMod((tenantId + "\u0000" + docId).hashCode(), docLocks.length)];
    }

    private static String tenantOrDefault(String tenantId) {
        return tenantId == null || tenantId.isBlank() ? "default" : tenantId;
    }

    @Autowired
    public RagOrchestrator(
            AppProperties properties,
            DocumentRepository repository,
            AiPythonClient aiPythonClient,
            EngineRustClient engineRustClient,
            GatewayMetrics metrics
    ) {
        this.properties = properties;
        this.repository = repository;
        this.aiPythonClient = aiPythonClient;
        this.engineRustClient = engineRustClient;
        this.metrics = metrics;
    }

    public RagOrchestrator(
            AppProperties properties,
            DocumentRepository repository,
            AiPythonClient aiPythonClient,
            EngineRustClient engineRustClient
    ) {
        this(properties, repository, aiPythonClient, engineRustClient, null);
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        CompletableFuture<Map<String, Object>> aiPythonFuture =
                CompletableFuture.supplyAsync(aiPythonClient::health, HEALTH_EXECUTOR);
        CompletableFuture<Map<String, Object>> engineRustFuture =
                CompletableFuture.supplyAsync(engineRustClient::health, HEALTH_EXECUTOR);
        Map<String, Object> aiPython = aiPythonFuture.join();
        Map<String, Object> engineRust = engineRustFuture.join();
        boolean healthy = isHealthy(aiPython) && isHealthy(engineRust);
        out.put("status", healthy ? "ok" : "degraded");
        out.put("gateway", Map.of("status", "ok", "documents_in_db", repository.countAll()));
        out.put("ai_python", sanitizeAiPythonHealth(aiPython));
        out.put("engine_rust", sanitizeEngineRustHealth(engineRust));
        return out;
    }

    private static boolean isHealthy(Map<String, Object> serviceHealth) {
        return serviceHealth != null && "ok".equals(serviceHealth.get("status"));
    }

    private static Map<String, Object> sanitizeAiPythonHealth(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object status = raw != null ? raw.get("status") : null;
        out.put("status", status instanceof String s && !s.isBlank() ? s : "unreachable");
        out.put("api_key_configured", raw != null && Boolean.TRUE.equals(raw.get("api_key_configured")));
        out.put("llm_api_key_configured", raw != null && Boolean.TRUE.equals(raw.get("llm_api_key_configured")));
        out.put("embedding_api_key_configured", raw != null && Boolean.TRUE.equals(raw.get("embedding_api_key_configured")));
        Object mode = raw != null ? raw.get("mode") : null;
        out.put("mode", mode instanceof String m && !m.isBlank() ? m : null);
        Object embeddingMode = raw != null ? raw.get("embedding_mode") : null;
        out.put("embedding_mode", embeddingMode instanceof String m && !m.isBlank() ? m : null);
        Object generationMode = raw != null ? raw.get("generation_mode") : null;
        out.put("generation_mode", generationMode instanceof String m && !m.isBlank() ? m : null);
        return out;
    }

    private static Map<String, Object> sanitizeEngineRustHealth(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object status = raw != null ? raw.get("status") : null;
        out.put("status", status instanceof String s && !s.isBlank() ? s : "unreachable");
        out.put("document_count", raw != null && raw.get("document_count") instanceof Number n ? n : 0);
        out.put("chunk_count", raw != null && raw.get("chunk_count") instanceof Number n ? n : 0);
        Object embeddingDim = raw != null ? raw.get("embedding_dim") : null;
        out.put("embedding_dim", embeddingDim instanceof Number n ? n : null);
        return out;
    }

    public List<Dtos.DocumentRecord> listDocuments(String tenantId) {
        return repository.findAll(tenantOrDefault(tenantId));
    }

    public List<Dtos.DocumentRecord> listDocuments() {
        return listDocuments("default");
    }

    public int countDocuments(String tenantId) {
        return repository.count(tenantOrDefault(tenantId));
    }

    public int countDocuments() {
        return countDocuments("default");
    }

    public List<Dtos.DocumentRecord> listDocumentPage(
            String tenantId,
            Instant beforeCreatedAt,
            String beforeDocId,
            int fetchLimit
    ) {
        return repository.findPage(tenantOrDefault(tenantId), beforeCreatedAt, beforeDocId, fetchLimit);
    }

    public List<Dtos.DocumentRecord> listDocumentPage(Instant beforeCreatedAt, String beforeDocId, int fetchLimit) {
        return listDocumentPage("default", beforeCreatedAt, beforeDocId, fetchLimit);
    }

    public Optional<Dtos.DocumentRecord> findDocument(String tenantId, String docId) {
        if (docId == null) {
            return Optional.empty();
        }
        return repository.findById(tenantOrDefault(tenantId), docId);
    }

    public Optional<Dtos.DocumentRecord> findDocument(String docId) {
        return findDocument("default", docId);
    }

    public record IngestOutcome(Dtos.IngestResponse response, boolean created) {}

    @FunctionalInterface
    public interface IngestStageListener {
        IngestStageListener NOOP = stage -> {
        };

        void onStage(String stage);
    }

    public Dtos.IngestResponse ingest(String tenantId, String rawFilename, String contentType, byte[] bytes) {
        return ingest(tenantId, rawFilename, contentType, bytes, Map.of());
    }

    public Dtos.IngestResponse ingest(String tenantId, String rawFilename, String contentType, byte[] bytes, Map<String, String> metadata) {
        return ingestWithDocId(tenantId, null, rawFilename, contentType, bytes, metadata).response();
    }

    public Dtos.IngestResponse ingest(String rawFilename, String contentType, byte[] bytes) {
        return ingest("default", rawFilename, contentType, bytes, Map.of());
    }

    public IngestOutcome ingestWithDocId(String requestedDocId, String rawFilename, String contentType, byte[] bytes) {
        return ingestWithDocId("default", requestedDocId, rawFilename, contentType, bytes, Map.of());
    }

    public IngestOutcome ingestWithDocId(String tenantId, String requestedDocId, String rawFilename, String contentType, byte[] bytes) {
        return ingestWithDocId(tenantId, requestedDocId, rawFilename, contentType, bytes, Map.of());
    }

    public IngestOutcome ingestWithDocId(
            String tenantId,
            String requestedDocId,
            String rawFilename,
            String contentType,
            byte[] bytes,
            Map<String, String> metadata
    ) {
        return ingestWithDocId(tenantId, requestedDocId, rawFilename, contentType, bytes, metadata, IngestStageListener.NOOP);
    }

    public IngestOutcome ingestWithDocId(
            String tenantId,
            String requestedDocId,
            String rawFilename,
            String contentType,
            byte[] bytes,
            Map<String, String> metadata,
            IngestStageListener listener
    ) {
        IngestStageListener effectiveListener = listener == null ? IngestStageListener.NOOP : listener;
        String tenant = tenantOrDefault(tenantId);
        Map<String, String> effectiveMetadata = metadata == null ? Map.of() : metadata;
        String metadataJson = MetadataJson.write(effectiveMetadata);
        String docId = resolveDocId(requestedDocId);
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded file is empty.");
        }
        if (bytes.length > properties.maxFileBytes()) {
            throw new PayloadTooLargeException("File exceeds maximum allowed size of " + properties.maxFileBytes() + " bytes.");
        }

        String filename = sanitizeFilename(rawFilename);
        if (filename.length() > 255) {
            throw new IllegalArgumentException("Filename exceeds maximum allowed length of 255 characters.");
        }
        String effectiveContentType = contentType != null ? contentType : "application/octet-stream";
        if (effectiveContentType.length() > 128) {
            throw new IllegalArgumentException("Content type exceeds maximum allowed length of 128 characters.");
        }
        String ext = extractExtension(filename);
        if (!SUPPORTED_EXTS.contains(ext)) {
            throw new IllegalArgumentException("Unsupported file type '" + ext + "'. Supported: .pdf, .md, .txt, .png, .jpg, .jpeg, .webp");
        }

        synchronized (lockFor(tenant, docId)) {
            boolean existing = repository.findById(tenant, docId).isPresent();
            if (!existing) {
                repository.insertProcessing(tenant, docId, filename, effectiveContentType, bytes.length, metadataJson);
            }

            long totalStart = System.nanoTime();
            boolean indexAttempted = false;
            try {
                effectiveListener.onStage("parse");
                long t0 = System.nanoTime();
                Dtos.ParseResponse parsed = aiPythonClient.parse(filename, bytes);
                long parseMs = elapsedMs(t0);

                effectiveListener.onStage("chunk");
                long t1 = System.nanoTime();
                Dtos.ChunkResponse chunked = engineRustClient.chunk(new Dtos.ChunkRequest(
                        docId,
                        parsed.text(),
                        properties.chunkSize(),
                        properties.chunkOverlap()
                ));
                long chunkMs = elapsedMs(t1);

                List<Dtos.ChunkItem> chunks = chunked.chunks() != null ? chunked.chunks() : List.of();
                if (chunks.isEmpty()) {
                    throw new IllegalArgumentException("Document produced zero chunks after parsing.");
                }
                if (chunks.size() > properties.maxChunksPerDoc()) {
                    throw new PayloadTooLargeException(
                            "Document exceeds maximum allowed chunk count of " + properties.maxChunksPerDoc() + " chunks."
                    );
                }

                effectiveListener.onStage("embed");
                long t2 = System.nanoTime();
                List<String> texts = chunks.stream().map(Dtos.ChunkItem::text).toList();
                Dtos.EmbedResponse embedded = aiPythonClient.embed(texts);
                long embedMs = elapsedMs(t2);

                if (embedded.vectors() == null || embedded.vectors().size() != chunks.size()) {
                    throw new UpstreamServiceException(502, "ai-python", "Embedding count did not match chunk count.");
                }

                List<Dtos.IndexChunk> indexChunks = new ArrayList<>(chunks.size());
                for (int i = 0; i < chunks.size(); i++) {
                    Dtos.ChunkItem c = chunks.get(i);
                    indexChunks.add(new Dtos.IndexChunk(c.chunkId(), c.index(), c.text(), embedded.vectors().get(i)));
                }

                effectiveListener.onStage("index");
                long t3 = System.nanoTime();
                indexAttempted = true;
                Dtos.IndexResponse indexed = engineRustClient.index(new Dtos.IndexRequest(
                        tenant,
                        docId,
                        filename,
                        embedded.dim(),
                        indexChunks,
                        effectiveMetadata
                ));
                long indexMs = elapsedMs(t3);

                if (existing) {
                    int updated = repository.updateReady(tenant, docId, filename, effectiveContentType, bytes.length, indexed.indexedChunks(), metadataJson);
                    if (updated == 0) {
                        throw new IllegalStateException("Document disappeared during replace.");
                    }
                } else {
                    repository.markReady(tenant, docId, indexed.indexedChunks());
                }
                Dtos.DocumentRecord record = repository.findById(tenant, docId).orElseThrow();
                Dtos.IngestResponse response = new Dtos.IngestResponse(
                        record,
                        new Dtos.IngestTimings(parseMs, chunkMs, embedMs, indexMs, elapsedMs(totalStart))
                );
                return new IngestOutcome(response, !existing);
            } catch (RuntimeException ex) {
                if (!existing) {
                    if (indexAttempted) {
                        try {
                            engineRustClient.deleteDocument(tenant, docId);
                        } catch (RuntimeException ignored) {
                        }
                    }
                    IngestJobService.MappedError mapped = IngestJobService.mapError(ex);
                    if (ex instanceof UpstreamServiceException upstream) {
                        LOG.warn("Ingest failed for doc {} ({}): upstream service {} status {}.",
                                docId, ex.getClass().getSimpleName(),
                                upstream.getService(), upstream.getStatusCode());
                    } else if (ex instanceof PayloadTooLargeException
                            || ex instanceof IllegalArgumentException) {
                        LOG.warn("Ingest failed for doc {} ({}).", docId, ex.getClass().getSimpleName());
                    } else {
                        LOG.error("Ingest failed unexpectedly for doc {} ({}).",
                                docId, ex.getClass().getName());
                    }
                    repository.markFailed(tenant, docId, mapped.message());
                }
                throw ex;
            }
        }
    }

    private static String resolveDocId(String requestedDocId) {
        if (requestedDocId == null) {
            return UUID.randomUUID().toString();
        }
        if (".".equals(requestedDocId) || "..".equals(requestedDocId)
                || !DOC_ID_PATTERN.matcher(requestedDocId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid document id. Use 1-64 characters from A-Z, a-z, 0-9, '.', '_' or '-'."
            );
        }
        return requestedDocId;
    }

    public void deleteDocument(String tenantId, String docId) {
        String tenant = tenantOrDefault(tenantId);
        synchronized (lockFor(tenant, docId)) {
            engineRustClient.deleteDocument(tenant, docId);
            repository.deleteById(tenant, docId);
        }
    }

    public void deleteDocument(String docId) {
        deleteDocument("default", docId);
    }

    public boolean deleteDocumentIfPresent(String tenantId, String docId) {
        if (docId == null) {
            return false;
        }
        String tenant = tenantOrDefault(tenantId);
        synchronized (lockFor(tenant, docId)) {
            if (repository.findById(tenant, docId).isEmpty()) {
                return false;
            }
            engineRustClient.deleteDocument(tenant, docId);
            repository.deleteById(tenant, docId);
            return true;
        }
    }

    public boolean deleteDocumentIfPresent(String docId) {
        return deleteDocumentIfPresent("default", docId);
    }

    public record RetrievalResult(
            String question,
            String mode,
            List<Dtos.SearchHit> hits,
            List<Dtos.SourceCitation> sources,
            long embedMs,
            long searchMs
    ) {
    }

    public record QueryOutcome(
            Dtos.QueryResponse response,
            Map<String, Object> usage
    ) {
    }

    public Dtos.QueryResponse query(Dtos.QueryRequest request) {
        return query("default", request);
    }

    public Dtos.QueryResponse query(String tenantId, Dtos.QueryRequest request) {
        return queryWithUsage(tenantId, request).response();
    }

    public QueryOutcome queryWithUsage(String tenantId, Dtos.QueryRequest request) {
        long totalStart = System.nanoTime();
        RetrievalResult result = retrieve(tenantId, request);
        if (result.hits().isEmpty()) {
            Dtos.QueryResponse response = new Dtos.QueryResponse(
                    NO_HITS_ANSWER,
                    null,
                    result.mode(),
                    List.of(),
                    new Dtos.QueryTimings(
                            result.embedMs(), result.searchMs(), 0L, elapsedMs(totalStart))
            );
            recordQueryStages(result.embedMs(), result.searchMs(), 0L);
            return new QueryOutcome(response, null);
        }
        long t2 = System.nanoTime();
        Dtos.GenerateResponse generated =
                aiPythonClient.generate(result.question(), generateChunks(result));
        long generateMs = elapsedMs(t2);
        Dtos.QueryResponse response = new Dtos.QueryResponse(
                generated.answer(),
                generated.model(),
                result.mode(),
                result.sources(),
                new Dtos.QueryTimings(
                        result.embedMs(), result.searchMs(), generateMs, elapsedMs(totalStart))
        );
        recordQueryStages(result.embedMs(), result.searchMs(), generateMs);
        return new QueryOutcome(response, generated.usage());
    }

    public RetrievalResult retrieve(String tenantId, Dtos.QueryRequest request) {
        String tenant = tenantOrDefault(tenantId);
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("Question must not be empty.");
        }
        String question = request.question().trim();

        int topK = request.topK() == null ? 5 : Math.max(1, Math.min(20, request.topK()));
        String mode = request.mode() == null || request.mode().isBlank()
                ? "hybrid"
                : request.mode().trim().toLowerCase(Locale.ROOT);
        if (!VALID_MODES.contains(mode)) {
            throw new IllegalArgumentException("Invalid search mode '" + mode + "'. Allowed: hybrid, vector, bm25");
        }

        List<String> docIds = (request.docIds() == null || request.docIds().isEmpty()) ? null : request.docIds();

        long embedMs = 0L;
        List<Double> queryVector = null;

        if (!"bm25".equals(mode)) {
            long t0 = System.nanoTime();
            Dtos.EmbedResponse embedResp = aiPythonClient.embed(List.of(question));
            embedMs = elapsedMs(t0);
            if (embedResp == null || embedResp.vectors() == null || embedResp.vectors().isEmpty()) {
                throw new UpstreamServiceException(502, "ai-python", "No embedding vector returned for query.");
            }
            queryVector = embedResp.vectors().get(0);
        }

        long t1 = System.nanoTime();
        String requestedRerank = request.rerank();
        String normalizedRerank = requestedRerank == null
                ? null
                : requestedRerank.trim().toLowerCase(Locale.ROOT);
        String engineRerank = normalizedRerank == null || normalizedRerank.isBlank() || "none".equals(normalizedRerank)
                ? null
                : normalizedRerank;
        Double engineRerankLambda = engineRerank == null ? null : request.rerankLambda();
        Dtos.SearchResponse searchResp = engineRustClient.search(new Dtos.SearchRequest(
                tenant,
                question,
                queryVector,
                topK,
                mode,
                docIds,
                request.metadataFilters(),
                request.vectorWeight(),
                request.bm25Weight(),
                engineRerank,
                engineRerankLambda
        ));
        long searchMs = elapsedMs(t1);

        List<Dtos.SearchHit> hits = searchResp == null || searchResp.results() == null
                ? List.of()
                : searchResp.results();
        List<Dtos.SourceCitation> sources = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            Dtos.SearchHit hit = hits.get(i);
            int citationId = i + 1;
            sources.add(new Dtos.SourceCitation(
                    citationId,
                    hit.docId(),
                    hit.filename(),
                    hit.index(),
                    hit.score(),
                    hit.vectorScore(),
                    hit.bm25Score(),
                    hit.text()
            ));
        }
        return new RetrievalResult(question, mode, hits, sources, embedMs, searchMs);
    }

    public List<Dtos.GenerateChunk> generateChunks(RetrievalResult result) {
        List<Dtos.SearchHit> hits = result == null || result.hits() == null ? List.of() : result.hits();
        List<Dtos.GenerateChunk> chunks = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            Dtos.SearchHit hit = hits.get(i);
            chunks.add(new Dtos.GenerateChunk(i + 1, hit.filename(), hit.text()));
        }
        return chunks;
    }

    public void streamAnswer(RetrievalResult result, AiPythonClient.StreamHandler handler) {
        // Embed/search stages are recorded by streaming controllers right
        // after retrieve() returns (before any SSE write); only the
        // generate duration is measured here.
        long start = System.nanoTime();
        try {
            aiPythonClient.streamGenerate(result.question(), generateChunks(result), handler);
        } finally {
            recordQueryStages(null, null, elapsedMs(start));
        }
    }

    public void recordRetrievalStages(RetrievalResult result) {
        if (result == null) {
            return;
        }
        recordQueryStages(result.embedMs(), result.searchMs(), null);
    }

    private void recordQueryStages(Long embedMs, Long searchMs, Long generateMs) {
        if (metrics != null) {
            metrics.recordQueryStages(embedMs, searchMs, generateMs);
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unnamed.txt";
        }
        String normalized = raw.replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        return lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
    }

    private static String extractExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot).toLowerCase(Locale.ROOT) : "";
    }
}
