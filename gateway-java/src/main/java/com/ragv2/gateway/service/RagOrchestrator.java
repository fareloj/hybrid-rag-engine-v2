package com.ragv2.gateway.service;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.repository.DocumentRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class RagOrchestrator {
    private static final Set<String> SUPPORTED_EXTS = Set.of(".pdf", ".md", ".txt", ".png", ".jpg", ".jpeg", ".webp");
    private static final Set<String> VALID_MODES = Set.of("hybrid", "vector", "bm25");
    private static final ExecutorService HEALTH_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final AppProperties properties;
    private final DocumentRepository repository;
    private final AiPythonClient aiPythonClient;
    private final EngineRustClient engineRustClient;
    private final Object[] docLocks = createDocLocks();

    private static Object[] createDocLocks() {
        Object[] locks = new Object[64];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object lockFor(String docId) {
        return docLocks[Math.floorMod(docId.hashCode(), docLocks.length)];
    }

    public RagOrchestrator(
            AppProperties properties,
            DocumentRepository repository,
            AiPythonClient aiPythonClient,
            EngineRustClient engineRustClient
    ) {
        this.properties = properties;
        this.repository = repository;
        this.aiPythonClient = aiPythonClient;
        this.engineRustClient = engineRustClient;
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
        out.put("gateway", Map.of("status", "ok", "documents_in_db", repository.findAll().size()));
        out.put("ai_python", aiPython);
        out.put("engine_rust", engineRust);
        return out;
    }

    private static boolean isHealthy(Map<String, Object> serviceHealth) {
        return serviceHealth != null && "ok".equals(serviceHealth.get("status"));
    }

    public List<Dtos.DocumentRecord> listDocuments() {
        return repository.findAll();
    }

    public Dtos.IngestResponse ingest(String rawFilename, String contentType, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded file is empty.");
        }
        if (bytes.length > properties.maxFileBytes()) {
            throw new IllegalArgumentException("File exceeds maximum allowed size of " + properties.maxFileBytes() + " bytes.");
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

        String docId = UUID.randomUUID().toString();
        repository.insertProcessing(docId, filename, effectiveContentType, bytes.length);

        long totalStart = System.nanoTime();
        boolean indexAttempted = false;
        try {
            long t0 = System.nanoTime();
            Dtos.ParseResponse parsed = aiPythonClient.parse(filename, bytes);
            long parseMs = elapsedMs(t0);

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

            long t3 = System.nanoTime();
            synchronized (lockFor(docId)) {
                indexAttempted = true;
                Dtos.IndexResponse indexed = engineRustClient.index(new Dtos.IndexRequest(
                        docId,
                        filename,
                        embedded.dim(),
                        indexChunks
                ));
                long indexMs = elapsedMs(t3);

                repository.markReady(docId, indexed.indexedChunks());
                Dtos.DocumentRecord record = repository.findById(docId).orElseThrow();
                return new Dtos.IngestResponse(
                        record,
                        new Dtos.IngestTimings(parseMs, chunkMs, embedMs, indexMs, elapsedMs(totalStart))
                );
            }
        } catch (RuntimeException ex) {
            synchronized (lockFor(docId)) {
                if (indexAttempted) {
                    try {
                        engineRustClient.deleteDocument(docId);
                    } catch (RuntimeException ignored) {
                    }
                }
                String message = (ex instanceof UpstreamServiceException u) ? u.getDetail() : ex.getMessage();
                repository.markFailed(docId, message != null ? message : ex.getClass().getSimpleName());
            }
            throw ex;
        }
    }

    public void deleteDocument(String docId) {
        synchronized (lockFor(docId)) {
            engineRustClient.deleteDocument(docId);
            repository.deleteById(docId);
        }
    }

    public Dtos.QueryResponse query(Dtos.QueryRequest request) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new IllegalArgumentException("Question must not be empty.");
        }

        int topK = request.topK() == null ? 5 : Math.max(1, Math.min(20, request.topK()));
        String mode = request.mode() == null || request.mode().isBlank()
                ? "hybrid"
                : request.mode().trim().toLowerCase(Locale.ROOT);
        if (!VALID_MODES.contains(mode)) {
            throw new IllegalArgumentException("Invalid search mode '" + mode + "'. Allowed: hybrid, vector, bm25");
        }

        List<String> docIds = (request.docIds() == null || request.docIds().isEmpty()) ? null : request.docIds();

        long totalStart = System.nanoTime();
        long embedMs = 0L;
        List<Double> queryVector = null;

        if (!"bm25".equals(mode)) {
            long t0 = System.nanoTime();
            Dtos.EmbedResponse embedResp = aiPythonClient.embed(List.of(request.question().trim()));
            embedMs = elapsedMs(t0);
            if (embedResp.vectors() == null || embedResp.vectors().isEmpty()) {
                throw new UpstreamServiceException(502, "ai-python", "No embedding vector returned for query.");
            }
            queryVector = embedResp.vectors().get(0);
        }

        long t1 = System.nanoTime();
        Dtos.SearchResponse searchResp = engineRustClient.search(new Dtos.SearchRequest(
                request.question().trim(),
                queryVector,
                topK,
                mode,
                docIds
        ));
        long searchMs = elapsedMs(t1);

        List<Dtos.SearchHit> hits = searchResp.results() != null ? searchResp.results() : List.of();
        if (hits.isEmpty()) {
            return new Dtos.QueryResponse(
                    "Nenhum trecho relevante encontrado na base indexada para responder a essa pergunta.",
                    null,
                    mode,
                    List.of(),
                    new Dtos.QueryTimings(embedMs, searchMs, 0L, elapsedMs(totalStart))
            );
        }

        List<Dtos.GenerateChunk> genChunks = new ArrayList<>(hits.size());
        List<Dtos.SourceCitation> sources = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            Dtos.SearchHit hit = hits.get(i);
            int citationId = i + 1;
            genChunks.add(new Dtos.GenerateChunk(citationId, hit.filename(), hit.text()));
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

        long t2 = System.nanoTime();
        Dtos.GenerateResponse generated = aiPythonClient.generate(request.question().trim(), genChunks);
        long generateMs = elapsedMs(t2);

        return new Dtos.QueryResponse(
                generated.answer(),
                generated.model(),
                mode,
                sources,
                new Dtos.QueryTimings(embedMs, searchMs, generateMs, elapsedMs(totalStart))
        );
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
