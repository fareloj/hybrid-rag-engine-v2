package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:delete_race_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class DeleteDuringIngestRaceTest {

    @Autowired
    private DocumentRepository realRepository;

    static class PausingRepository extends DocumentRepository {
        private final DocumentRepository delegate;
        final CountDownLatch deleteReached = new CountDownLatch(1);
        final CountDownLatch allowDbDelete = new CountDownLatch(1);

        PausingRepository(DocumentRepository delegate) {
            super(null);
            this.delegate = delegate;
        }

        @Override
        public void insertProcessing(String tenantId, String docId, String filename, String contentType, long sizeBytes) {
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
            delegate.insertProcessing(tenantId, docId, filename, contentType, sizeBytes, metadataJson);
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
            return delegate.updateReady(tenantId, docId, filename, contentType, sizeBytes, chunkCount, metadataJson);
        }

        @Override
        public void markReady(String tenantId, String docId, int chunkCount) {
            delegate.markReady(tenantId, docId, chunkCount);
        }

        @Override
        public void markFailed(String tenantId, String docId, String errorMessage) {
            delegate.markFailed(tenantId, docId, errorMessage);
        }

        @Override
        public java.util.Optional<Dtos.DocumentRecord> findById(String tenantId, String docId) {
            return delegate.findById(tenantId, docId);
        }

        @Override
        public List<Dtos.DocumentRecord> findAll(String tenantId) {
            return delegate.findAll(tenantId);
        }

        @Override
        public int deleteById(String tenantId, String docId) {
            deleteReached.countDown();
            try {
                allowDbDelete.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return delegate.deleteById(tenantId, docId);
        }
    }

    static class FakeAiPythonClient extends AiPythonClient {
        FakeAiPythonClient() {
            super(RestClient.builder().baseUrl("http://127.0.0.1:1").build());
        }

        @Override
        public Dtos.ParseResponse parse(String filename, byte[] bytes) {
            return new Dtos.ParseResponse(filename, "Race content.", 13, null);
        }

        @Override
        public Dtos.EmbedResponse embed(List<String> texts) {
            List<List<Double>> vectors = texts.stream().map(t -> List.of(1.0, 0.0)).toList();
            return new Dtos.EmbedResponse(vectors, "fake-embed", 2);
        }
    }

    static class FakeEngineRustClient extends EngineRustClient {
        final Set<String> indexedDocs = ConcurrentHashMap.newKeySet();
        final CountDownLatch indexEntered = new CountDownLatch(1);
        final CountDownLatch allowIndex = new CountDownLatch(1);

        FakeEngineRustClient() {
            super(RestClient.builder().baseUrl("http://127.0.0.1:1").build());
        }

        @Override
        public Dtos.ChunkResponse chunk(Dtos.ChunkRequest request) {
            return new Dtos.ChunkResponse(List.of(
                    new Dtos.ChunkItem(request.docId() + "#chunk-0", 0, request.text(), 0, request.text().length())
            ));
        }

        @Override
        public Dtos.IndexResponse index(Dtos.IndexRequest request) {
            indexEntered.countDown();
            try {
                if (!allowIndex.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("index latch timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
            indexedDocs.add(request.docId());
            int count = request.chunks().size();
            return new Dtos.IndexResponse(request.docId(), count, count, request.dim());
        }

        @Override
        public Dtos.DeleteIndexResponse deleteDocument(String tenantId, String docId) {
            int removed = indexedDocs.remove(docId) ? 1 : 0;
            return new Dtos.DeleteIndexResponse(docId, removed);
        }
    }

    @Test
    void deleteDuringInFlightIngestDoesNotLeaveOrphanChunks() throws Exception {
        PausingRepository repository = new PausingRepository(realRepository);
        FakeEngineRustClient rust = new FakeEngineRustClient();
        AppProperties props = new AppProperties("http://127.0.0.1:1", "http://127.0.0.1:1", 800, 120, 20L * 1024 * 1024);
        RagOrchestrator orchestrator = new RagOrchestrator(props, repository, new FakeAiPythonClient(), rust);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Dtos.IngestResponse> ingestFuture = pool.submit(() -> orchestrator.ingest(
                    "race.md",
                    "text/markdown",
                    "Race content.".getBytes(StandardCharsets.UTF_8)
            ));

            assertThat(rust.indexEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Dtos.DocumentRecord processing = realRepository.findAll("default").stream()
                    .filter(d -> "race.md".equals(d.filename()))
                    .findFirst()
                    .orElseThrow();
            String docId = processing.docId();

            Future<?> deleteFuture = pool.submit(() -> {
                orchestrator.deleteDocument(docId);
                return null;
            });

            // In the buggy baseline, delete calls /documents/{id} (removing nothing yet) and pauses
            // just before deleting the metadata row. With coordination, delete waits for ingest.
            repository.deleteReached.await(3, TimeUnit.SECONDS);

            rust.allowIndex.countDown();
            Dtos.IngestResponse ingestResponse = ingestFuture.get(5, TimeUnit.SECONDS);
            assertThat(ingestResponse.document().docId()).isEqualTo(docId);

            repository.allowDbDelete.countDown();
            deleteFuture.get(5, TimeUnit.SECONDS);

            assertThat(realRepository.findById("default", docId)).isEmpty();
            assertThat(rust.indexedDocs).doesNotContain(docId);
        } finally {
            pool.shutdownNow();
        }
    }
}
