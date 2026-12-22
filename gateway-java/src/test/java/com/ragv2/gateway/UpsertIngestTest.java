package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.PayloadTooLargeException;
import com.ragv2.gateway.service.RagOrchestrator;
import org.h2.Driver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpsertIngestTest {
    private final List<ExecutorService> pools = new ArrayList<>();

    @AfterEach
    void tearDown() {
        pools.forEach(ExecutorService::shutdownNow);
    }

    private static DocumentRepository newRealRepository() {
        SimpleDriverDataSource dataSource = new SimpleDriverDataSource(
                new Driver(),
                "jdbc:h2:mem:upsert_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        org.flywaydb.core.Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return new DocumentRepository(JdbcClient.create(dataSource));
    }

    private static AppProperties props(int maxChunksPerDoc) {
        return new AppProperties(
                "http://127.0.0.1:1",
                "http://127.0.0.1:1",
                800,
                120,
                20L * 1024 * 1024,
                maxChunksPerDoc
        );
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static class TrackingRepository extends DocumentRepository {
        final DocumentRepository delegate;
        final AtomicInteger insertProcessingCalls = new AtomicInteger();
        final AtomicInteger markReadyCalls = new AtomicInteger();
        final AtomicInteger markFailedCalls = new AtomicInteger();
        final AtomicInteger updateReadyCalls = new AtomicInteger();
        final AtomicInteger deleteByIdCalls = new AtomicInteger();
        volatile RuntimeException updateReadyFailure;
        volatile RuntimeException markReadyFailure;

        TrackingRepository(DocumentRepository delegate) {
            super(null);
            this.delegate = delegate;
        }

        @Override
        public void insertProcessing(String tenantId, String docId, String filename, String contentType, long sizeBytes) {
            insertProcessingCalls.incrementAndGet();
            delegate.insertProcessing(tenantId, docId, filename, contentType, sizeBytes);
        }

        @Override
        public void insertProcessing(
                String tenantId,
                String docId,
                String filename,
                String contentType,
                long sizeBytes,
                String metadataJson
        ) {
            insertProcessingCalls.incrementAndGet();
            delegate.insertProcessing(tenantId, docId, filename, contentType, sizeBytes, metadataJson);
        }

        @Override
        public void markReady(String tenantId, String docId, int chunkCount) {
            markReadyCalls.incrementAndGet();
            if (markReadyFailure != null) {
                throw markReadyFailure;
            }
            delegate.markReady(tenantId, docId, chunkCount);
        }

        @Override
        public void markFailed(String tenantId, String docId, String errorMessage) {
            markFailedCalls.incrementAndGet();
            delegate.markFailed(tenantId, docId, errorMessage);
        }

        @Override
        public int updateReady(String tenantId, String docId, String filename, String contentType, long sizeBytes, int chunkCount) {
            updateReadyCalls.incrementAndGet();
            if (updateReadyFailure != null) {
                throw updateReadyFailure;
            }
            return delegate.updateReady(tenantId, docId, filename, contentType, sizeBytes, chunkCount);
        }

        @Override
        public int updateReady(
                String tenantId,
                String docId,
                String filename,
                String contentType,
                long sizeBytes,
                int chunkCount,
                String metadataJson
        ) {
            updateReadyCalls.incrementAndGet();
            if (updateReadyFailure != null) {
                throw updateReadyFailure;
            }
            return delegate.updateReady(tenantId, docId, filename, contentType, sizeBytes, chunkCount, metadataJson);
        }

        @Override
        public Optional<Dtos.DocumentRecord> findById(String tenantId, String docId) {
            return delegate.findById(tenantId, docId);
        }

        @Override
        public List<Dtos.DocumentRecord> findAll(String tenantId) {
            return delegate.findAll(tenantId);
        }

        @Override
        public int count(String tenantId) {
            return delegate.count(tenantId);
        }

        @Override
        public int countAll() {
            return delegate.countAll();
        }

        @Override
        public int deleteById(String tenantId, String docId) {
            deleteByIdCalls.incrementAndGet();
            return delegate.deleteById(tenantId, docId);
        }
    }

    static class FakeAiPythonClient extends AiPythonClient {
        final AtomicInteger parseCalls = new AtomicInteger();
        final AtomicInteger embedCalls = new AtomicInteger();
        volatile Function<String, Dtos.ParseResponse> parseFn = filename ->
                new Dtos.ParseResponse(filename, "parsed content", 14, null);
        volatile Function<List<String>, Dtos.EmbedResponse> embedFn = texts -> {
            List<List<Double>> vectors = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                vectors.add(List.of(1.0, 0.0));
            }
            return new Dtos.EmbedResponse(vectors, "fake-embed", 2);
        };

        FakeAiPythonClient() {
            super(RestClient.builder().baseUrl("http://127.0.0.1:1").build());
        }

        @Override
        public Dtos.ParseResponse parse(String filename, byte[] bytes) {
            parseCalls.incrementAndGet();
            return parseFn.apply(filename);
        }

        @Override
        public Dtos.EmbedResponse embed(List<String> texts) {
            embedCalls.incrementAndGet();
            return embedFn.apply(texts);
        }
    }

    static class FakeEngineRustClient extends EngineRustClient {
        final AtomicInteger chunkCalls = new AtomicInteger();
        final AtomicInteger indexCalls = new AtomicInteger();
        final AtomicInteger deleteCalls = new AtomicInteger();
        final Map<String, List<Dtos.IndexChunk>> indexed = new ConcurrentHashMap<>();
        volatile Function<Dtos.ChunkRequest, Dtos.ChunkResponse> chunkFn = request ->
                new Dtos.ChunkResponse(List.of(new Dtos.ChunkItem(
                        request.docId() + "#chunk-0", 0, request.text(), 0, request.text().length()
                )));
        volatile Function<Dtos.IndexRequest, Dtos.IndexResponse> indexFn = null;

        FakeEngineRustClient() {
            super(RestClient.builder().baseUrl("http://127.0.0.1:1").build());
        }

        @Override
        public Dtos.ChunkResponse chunk(Dtos.ChunkRequest request) {
            chunkCalls.incrementAndGet();
            return chunkFn.apply(request);
        }

        @Override
        public Dtos.IndexResponse index(Dtos.IndexRequest request) {
            indexCalls.incrementAndGet();
            if (indexFn != null) {
                return indexFn.apply(request);
            }
            indexed.put(request.docId(), request.chunks());
            int count = request.chunks().size();
            return new Dtos.IndexResponse(request.docId(), count, count, request.dim());
        }

        @Override
        public Dtos.DeleteIndexResponse deleteDocument(String tenantId, String docId) {
            deleteCalls.incrementAndGet();
            List<Dtos.IndexChunk> removed = indexed.remove(docId);
            return new Dtos.DeleteIndexResponse(docId, removed == null ? 0 : removed.size());
        }
    }

    private static RagOrchestrator orchestrator(
            DocumentRepository repository,
            FakeAiPythonClient ai,
            FakeEngineRustClient rust,
            int maxChunksPerDoc
    ) {
        return new RagOrchestrator(props(maxChunksPerDoc), repository, ai, rust);
    }

    private static Dtos.ChunkResponse chunks(Dtos.ChunkRequest request, int count) {
        List<Dtos.ChunkItem> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String text = request.text() + " [" + i + "]";
            items.add(new Dtos.ChunkItem(request.docId() + "#chunk-" + i, i, text, 0, text.length()));
        }
        return new Dtos.ChunkResponse(items);
    }

    @Test
    void appPropertiesFiveArgConstructorDefaultsMaxChunksPerDoc() {
        AppProperties legacy = new AppProperties("http://ai", "http://rust", 800, 120, 1024L);
        assertThat(legacy.maxChunksPerDoc()).isEqualTo(1000);
        assertThat(new AppProperties("http://ai", "http://rust", 800, 120, 1024L, 7).maxChunksPerDoc()).isEqualTo(7);
        assertThat(new AppProperties(null, null, 800, 120, 20L * 1024 * 1024).maxChunksPerDoc()).isEqualTo(1000);
    }

    @Test
    void updateReadyReplacesMetadataAndClearsErrorPreservingCreatedAt() {
        DocumentRepository repository = newRealRepository();
        repository.insertProcessing("default", "doc-1", "old.md", "text/markdown", 10L);
        Instant createdAt = repository.findById("default", "doc-1").orElseThrow().createdAt();
        repository.markFailed("default", "doc-1", "old failure");

        int updated = repository.updateReady("default", "doc-1", "new.txt", "text/plain", 99L, 3);

        assertThat(updated).isEqualTo(1);
        Dtos.DocumentRecord record = repository.findById("default", "doc-1").orElseThrow();
        assertThat(record.docId()).isEqualTo("doc-1");
        assertThat(record.filename()).isEqualTo("new.txt");
        assertThat(record.contentType()).isEqualTo("text/plain");
        assertThat(record.sizeBytes()).isEqualTo(99L);
        assertThat(record.status()).isEqualTo("READY");
        assertThat(record.chunkCount()).isEqualTo(3);
        assertThat(record.errorMessage()).isNull();
        assertThat(record.createdAt()).isEqualTo(createdAt);
        assertThat(repository.updateReady("default", "missing", "x.md", "text/markdown", 1L, 1)).isZero();
    }

    @Test
    void ingestWithDocIdCreatesNewDocumentAndReportsCreatedTrue() {
        DocumentRepository repository = newRealRepository();
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 2);

        RagOrchestrator.IngestOutcome outcome = orchestrator.ingestWithDocId(
                "faq-1.A_b", "notes.md", "text/markdown", bytes("Warranty: 12 months.")
        );

        assertThat(outcome.created()).isTrue();
        Dtos.DocumentRecord doc = outcome.response().document();
        assertThat(doc.docId()).isEqualTo("faq-1.A_b");
        assertThat(doc.filename()).isEqualTo("notes.md");
        assertThat(doc.status()).isEqualTo("READY");
        assertThat(doc.chunkCount()).isEqualTo(1);
        assertThat(doc.errorMessage()).isNull();
        assertThat(outcome.response().timingsMs().total()).isGreaterThanOrEqualTo(0);
        assertThat(repository.findById("default", "faq-1.A_b")).isPresent();
        assertThat(rust.indexed).containsKey("faq-1.A_b");
        assertThat(rust.deleteCalls.get()).isZero();
    }

    @Test
    void ingestWithDocIdAllowsExactlyMaxChunksPerDoc() {
        DocumentRepository repository = newRealRepository();
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        rust.chunkFn = request -> chunks(request, 2);
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 2);

        RagOrchestrator.IngestOutcome outcome = orchestrator.ingestWithDocId(
                "at-limit", "notes.md", "text/markdown", bytes("content")
        );

        assertThat(outcome.created()).isTrue();
        assertThat(outcome.response().document().chunkCount()).isEqualTo(2);
    }

    @Test
    void legacyIngestStillGeneratesUuidDocument() {
        DocumentRepository repository = newRealRepository();
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        Dtos.IngestResponse response = orchestrator.ingest("legacy.md", "text/markdown", bytes("legacy"));

        assertThat(response.document().docId()).isNotBlank();
        assertThat(response.document().docId()).matches("[0-9a-fA-F-]{36}");
        assertThat(response.document().status()).isEqualTo("READY");
        assertThat(repository.findById("default", response.document().docId())).isPresent();
    }

    @Test
    void replaceExistingReadyDocumentUpdatesMetadataWithoutInsertOrMarkFailed() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "faq", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "faq", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "faq").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        rust.indexed.put("faq", List.of(new Dtos.IndexChunk("old", 0, "old", List.of(1.0, 0.0))));
        rust.chunkFn = request -> chunks(request, 3);
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        RagOrchestrator.IngestOutcome outcome = orchestrator.ingestWithDocId(
                "faq", "new.txt", "text/plain", bytes("New content")
        );

        assertThat(outcome.created()).isFalse();
        Dtos.DocumentRecord doc = outcome.response().document();
        assertThat(doc.docId()).isEqualTo("faq");
        assertThat(doc.filename()).isEqualTo("new.txt");
        assertThat(doc.contentType()).isEqualTo("text/plain");
        assertThat(doc.sizeBytes()).isEqualTo(bytes("New content").length);
        assertThat(doc.status()).isEqualTo("READY");
        assertThat(doc.chunkCount()).isEqualTo(3);
        assertThat(doc.errorMessage()).isNull();
        assertThat(doc.createdAt()).isEqualTo(old.createdAt());

        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markReadyCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(repository.updateReadyCalls.get()).isEqualTo(1);
        assertThat(rust.indexCalls.get()).isEqualTo(1);
        assertThat(rust.indexed.get("faq")).hasSize(3);
        assertThat(rust.deleteCalls.get()).isZero();
    }

    @Test
    void failedReplaceDuringParsePreservesPreviousReadyRowAndIndex() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "faq", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "faq", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "faq").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        ai.parseFn = filename -> {
            throw new UpstreamServiceException(503, "ai-python", "raw provider failure");
        };
        FakeEngineRustClient rust = new FakeEngineRustClient();
        List<Dtos.IndexChunk> oldChunks = List.of(new Dtos.IndexChunk("old-chunk", 0, "old", List.of(1.0, 0.0)));
        rust.indexed.put("faq", oldChunks);
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "faq", "new.md", "text/markdown", bytes("new")
        )).isInstanceOf(UpstreamServiceException.class);

        Dtos.DocumentRecord after = realRepository.findById("default", "faq").orElseThrow();
        assertThat(after).isEqualTo(old);
        assertThat(after.status()).isEqualTo("READY");
        assertThat(after.filename()).isEqualTo("old.md");
        assertThat(after.chunkCount()).isEqualTo(1);
        assertThat(after.errorMessage()).isNull();
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(repository.updateReadyCalls.get()).isZero();
        assertThat(rust.indexCalls.get()).isZero();
        assertThat(rust.deleteCalls.get()).isZero();
        assertThat(rust.indexed.get("faq")).isEqualTo(oldChunks);
    }

    @Test
    void failedReplaceDuringEmbeddingPreservesPreviousReadyRowAndIndex() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "faq", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "faq", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "faq").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        ai.embedFn = texts -> {
            throw new UpstreamServiceException(402, "ai-python", "Your balance is empty");
        };
        FakeEngineRustClient rust = new FakeEngineRustClient();
        List<Dtos.IndexChunk> oldChunks = List.of(new Dtos.IndexChunk("old-chunk", 0, "old", List.of(1.0, 0.0)));
        rust.indexed.put("faq", oldChunks);
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "faq", "new.md", "text/markdown", bytes("new")
        )).isInstanceOf(UpstreamServiceException.class);

        assertThat(realRepository.findById("default", "faq").orElseThrow()).isEqualTo(old);
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(rust.indexCalls.get()).isZero();
        assertThat(rust.deleteCalls.get()).isZero();
        assertThat(rust.indexed.get("faq")).isEqualTo(oldChunks);
    }

    @Test
    void failedReplaceDuringIndexPreservesPreviousReadyRowAndIndex() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "faq", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "faq", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "faq").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        List<Dtos.IndexChunk> oldChunks = List.of(new Dtos.IndexChunk("old-chunk", 0, "old", List.of(1.0, 0.0)));
        rust.indexed.put("faq", oldChunks);
        rust.indexFn = request -> {
            throw new UpstreamServiceException(409, "engine-rust", "embedding dimension mismatch");
        };
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "faq", "new.md", "text/markdown", bytes("new")
        )).isInstanceOf(UpstreamServiceException.class);

        assertThat(realRepository.findById("default", "faq").orElseThrow()).isEqualTo(old);
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(repository.updateReadyCalls.get()).isZero();
        assertThat(rust.indexCalls.get()).isEqualTo(1);
        assertThat(rust.deleteCalls.get()).isZero();
        assertThat(rust.indexed.get("faq")).isEqualTo(oldChunks);
    }

    @Test
    void failedReplaceDuringUpdateReadyPreservesPreviousRowAndDoesNotDeleteIndex() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "faq", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "faq", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "faq").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        repository.updateReadyFailure = new RuntimeException("DB disk full");
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "faq", "new.md", "text/markdown", bytes("new")
        )).hasMessageContaining("DB disk full");

        assertThat(realRepository.findById("default", "faq").orElseThrow()).isEqualTo(old);
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(repository.updateReadyCalls.get()).isEqualTo(1);
        assertThat(rust.indexCalls.get()).isEqualTo(1);
        assertThat(rust.deleteCalls.get()).isZero();
    }

    @Test
    void failedNewDocumentMarksFailedAndRollsBackIndex() {
        DocumentRepository realRepository = newRealRepository();
        TrackingRepository repository = new TrackingRepository(realRepository);
        repository.markReadyFailure = new RuntimeException("DB disk full");
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "fresh", "new.md", "text/markdown", bytes("new")
        )).hasMessageContaining("DB disk full");

        Dtos.DocumentRecord doc = realRepository.findById("default", "fresh").orElseThrow();
        assertThat(doc.status()).isEqualTo("FAILED");
        assertThat(doc.errorMessage()).isEqualTo("Ingest failed.");
        assertThat(doc.errorMessage()).doesNotContain("DB disk full");
        assertThat(repository.insertProcessingCalls.get()).isEqualTo(1);
        assertThat(repository.markFailedCalls.get()).isEqualTo(1);
        assertThat(rust.indexCalls.get()).isEqualTo(1);
        assertThat(rust.deleteCalls.get()).isEqualTo(1);
        assertThat(rust.indexed).doesNotContainKey("fresh");
    }

    @Test
    void chunkCapRejectsNewDocumentBeforeEmbeddingAndMarksFailed() {
        DocumentRepository realRepository = newRealRepository();
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        rust.chunkFn = request -> chunks(request, 3);
        RagOrchestrator orchestrator = orchestrator(realRepository, ai, rust, 2);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "big", "big.md", "text/markdown", bytes("big text")
        ))
                .isInstanceOf(PayloadTooLargeException.class)
                .hasMessageContaining("chunk");

        assertThat(ai.embedCalls.get()).isZero();
        assertThat(rust.indexCalls.get()).isZero();
        assertThat(rust.deleteCalls.get()).isZero();
        Dtos.DocumentRecord doc = realRepository.findById("default", "big").orElseThrow();
        assertThat(doc.status()).isEqualTo("FAILED");
        assertThat(doc.errorMessage()).contains("chunk");
    }

    @Test
    void chunkCapOnReplacePreservesPreviousReadyDocument() {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "big", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "big", 1);
        Dtos.DocumentRecord old = realRepository.findById("default", "big").orElseThrow();
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        rust.chunkFn = request -> chunks(request, 3);
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 2);

        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "big", "new.md", "text/markdown", bytes("big text")
        )).isInstanceOf(PayloadTooLargeException.class);

        assertThat(realRepository.findById("default", "big").orElseThrow()).isEqualTo(old);
        assertThat(realRepository.findById("default", "big").orElseThrow().status()).isEqualTo("READY");
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(repository.updateReadyCalls.get()).isZero();
        assertThat(ai.embedCalls.get()).isZero();
        assertThat(rust.indexCalls.get()).isZero();
        assertThat(rust.deleteCalls.get()).isZero();
    }

    @Test
    void rejectsInvalidRequestedDocIdsBeforeDoingWork() {
        DocumentRepository repository = newRealRepository();
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        List<String> invalid = List.of(
                "",
                ".",
                "..",
                "a/b",
                "a\\b",
                "has space",
                "a".repeat(65),
                "café",
                "doc\u0000id"
        );
        for (String docId : invalid) {
            assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                    docId, "notes.md", "text/markdown", bytes("content")
            ))
                    .as("docId=%s", docId)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(repository.findAll("default")).isEmpty();
        assertThat(ai.parseCalls.get()).isZero();
        assertThat(rust.chunkCalls.get()).isZero();
    }

    @Test
    void concurrentUpsertsForSameDocIdAreSerialized() throws Exception {
        DocumentRepository realRepository = newRealRepository();
        realRepository.insertProcessing("default", "same", "old.md", "text/markdown", 10L);
        realRepository.markReady("default", "same", 1);
        TrackingRepository repository = new TrackingRepository(realRepository);
        FakeAiPythonClient ai = new FakeAiPythonClient();
        FakeEngineRustClient rust = new FakeEngineRustClient();
        AtomicInteger parseSequence = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch allowFirst = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        ai.parseFn = filename -> {
            int sequence = parseSequence.incrementAndGet();
            int nowActive = active.incrementAndGet();
            maxActive.accumulateAndGet(nowActive, Math::max);
            if (sequence == 1) {
                firstEntered.countDown();
                try {
                    if (!allowFirst.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("first ingest latch timed out");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted", e);
                }
            } else {
                secondEntered.countDown();
            }
            active.decrementAndGet();
            return new Dtos.ParseResponse(filename, "concurrent content", 18, null);
        };
        RagOrchestrator orchestrator = orchestrator(repository, ai, rust, 1000);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        pools.add(pool);
        Future<RagOrchestrator.IngestOutcome> first = pool.submit(() ->
                orchestrator.ingestWithDocId("same", "one.md", "text/markdown", bytes("one")));
        assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
        Future<RagOrchestrator.IngestOutcome> second = pool.submit(() ->
                orchestrator.ingestWithDocId("same", "two.md", "text/markdown", bytes("two")));

        assertThat(secondEntered.await(300, TimeUnit.MILLISECONDS)).isFalse();

        allowFirst.countDown();
        RagOrchestrator.IngestOutcome firstOutcome = first.get(5, TimeUnit.SECONDS);
        RagOrchestrator.IngestOutcome secondOutcome = second.get(5, TimeUnit.SECONDS);

        assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(firstOutcome.created()).isFalse();
        assertThat(secondOutcome.created()).isFalse();
        assertThat(maxActive.get()).isEqualTo(1);
        assertThat(rust.indexCalls.get()).isEqualTo(2);
        assertThat(repository.insertProcessingCalls.get()).isZero();
        assertThat(repository.markFailedCalls.get()).isZero();
        assertThat(rust.deleteCalls.get()).isZero();
        assertThat(realRepository.findById("default", "same").orElseThrow().status()).isEqualTo("READY");
        assertThat(realRepository.findById("default", "same").orElseThrow().filename()).isEqualTo("two.md");
    }
}
