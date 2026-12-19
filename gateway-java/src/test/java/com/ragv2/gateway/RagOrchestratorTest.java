package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:orch_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class RagOrchestratorTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private DocumentRepository repository;

    private MockWebServer aiPythonServer;
    private MockWebServer engineRustServer;
    private RagOrchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        aiPythonServer = new MockWebServer();
        engineRustServer = new MockWebServer();
        aiPythonServer.start();
        engineRustServer.start();

        AppProperties props = new AppProperties(
                aiPythonServer.url("/").toString(),
                engineRustServer.url("/").toString(),
                800,
                120,
                20L * 1024 * 1024
        );
        AiPythonClient aiClient = new AiPythonClient(RestClient.builder().baseUrl(props.aiPythonUrl()).build());
        EngineRustClient rustClient = new EngineRustClient(RestClient.builder().baseUrl(props.engineRustUrl()).build());
        orchestrator = new RagOrchestrator(props, repository, aiClient, rustClient);
    }

    @AfterEach
    void tearDown() throws Exception {
        aiPythonServer.shutdown();
        engineRustServer.shutdown();
    }

    @Test
    void ingestsDocumentAcrossPythonAndRustAndMarksReady() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"guide.md","text":"Rust vector engine.","char_count":19,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Rust vector engine.","char_start":0,"char_end":19}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.8,0.6]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));

        Dtos.IngestResponse response = orchestrator.ingest(
                "guide.md",
                "text/markdown",
                "Rust vector engine.".getBytes(StandardCharsets.UTF_8)
        );

        assertThat(response.document().status()).isEqualTo("READY");
        assertThat(response.document().chunkCount()).isEqualTo(1);
        assertThat(response.timingsMs().total()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void ingestWithDocIdReportsStagesInOrderOnSuccess() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"stages.md","text":"Stage text.","char_count":11,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Stage text.","char_start":0,"char_end":11},{"chunk_id":"c1","index":1,"text":"More.","char_start":11,"char_end":16}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.8,0.6],[0.1,0.9]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":2,"total_chunks":2,"dim":2}
                        """));

        java.util.List<String> stages = new java.util.ArrayList<>();
        RagOrchestrator.IngestOutcome outcome = orchestrator.ingestWithDocId(
                "default",
                "stage-doc-1",
                "stages.md",
                "text/markdown",
                "Stage text.Mor".getBytes(StandardCharsets.UTF_8),
                Map.of(),
                stages::add
        );

        assertThat(stages).containsExactly("parse", "chunk", "embed", "index");
        assertThat(outcome.created()).isTrue();
        assertThat(outcome.response().document().status()).isEqualTo("READY");
    }

    @Test
    void ingestWithDocIdReportsStagesOnlyUpToFailurePoint() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"stage-fail.md","text":"Stage fail.","char_count":11,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Stage fail.","char_start":0,"char_end":11}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setResponseCode(503)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"detail":"embed unavailable"}
                        """));

        java.util.List<String> stages = new java.util.ArrayList<>();
        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "default",
                "stage-doc-fail",
                "stage-fail.md",
                "text/markdown",
                "Stage fail.".getBytes(StandardCharsets.UTF_8),
                Map.of(),
                stages::add
        )).isInstanceOf(UpstreamServiceException.class);

        assertThat(stages).containsExactly("parse", "chunk", "embed");
    }

    @Test
    void ingestWithDocIdParseFailureReportsOnlyParseStage() {
        aiPythonServer.enqueue(new MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"detail":"parse unavailable"}
                        """));

        java.util.List<String> stages = new java.util.ArrayList<>();
        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "default",
                "stage-doc-parse-fail",
                "parse-fail.md",
                "text/markdown",
                "Parse fail.".getBytes(StandardCharsets.UTF_8),
                Map.of(),
                stages::add
        )).isInstanceOf(UpstreamServiceException.class);

        assertThat(stages).containsExactly("parse");
        assertThat(engineRustServer.getRequestCount()).isZero();
    }

    @Test
    void orchestratorLetsListenerExceptionsPropagate() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"listener.md","text":"Listener text.","char_count":14,"page_count":null}
                        """));

        java.util.List<String> stages = new java.util.ArrayList<>();
        RagOrchestrator.IngestStageListener listener = stage -> {
            stages.add(stage);
            if ("chunk".equals(stage)) {
                throw new IllegalStateException("listener boom");
            }
        };
        assertThatThrownBy(() -> orchestrator.ingestWithDocId(
                "default",
                "stage-doc-listener",
                "listener.md",
                "text/markdown",
                "Listener text.".getBytes(StandardCharsets.UTF_8),
                Map.of(),
                listener
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage("listener boom");

        assertThat(stages).containsExactly("parse", "chunk");
    }

    @Test
    void noopListenerDoesNothing() {
        RagOrchestrator.IngestStageListener.NOOP.onStage("parse");
        RagOrchestrator.IngestStageListener.NOOP.onStage("index");
    }

    @Test
    void marksDocumentFailedWhenEmbeddingReturns402() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"fail.md","text":"Some content.","char_count":13,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Some content.","char_start":0,"char_end":13}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setResponseCode(402)
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"detail":"Your balance is empty for key sk-secret http://internal:8001"}
                        """));

        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(RagOrchestrator.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> orchestrator.ingest(
                    "fail.md",
                    "text/markdown",
                    "Some content.".getBytes(StandardCharsets.UTF_8)
            ))
                    .isInstanceOf(UpstreamServiceException.class)
                    .satisfies(ex -> {
                        UpstreamServiceException u = (UpstreamServiceException) ex;
                        assertThat(u.getStatusCode()).isEqualTo(402);
                        assertThat(u.getDetail()).contains("balance is empty");
                    });
        } finally {
            logger.detachAppender(appender);
        }

        List<Dtos.DocumentRecord> docs = repository.findAll("default");
        assertThat(docs).anySatisfy(d -> {
            assertThat(d.filename()).isEqualTo("fail.md");
            assertThat(d.status()).isEqualTo("FAILED");
            assertThat(d.errorMessage()).isEqualTo("Upstream service returned an error.");
            assertThat(d.errorMessage())
                    .doesNotContain("balance")
                    .doesNotContain("sk-secret")
                    .doesNotContain("internal:8001");
        });
        assertThat(appender.list).isNotEmpty();
        for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
            assertThat(event.getFormattedMessage())
                    .contains("UpstreamServiceException")
                    .contains("ai-python")
                    .doesNotContain("balance")
                    .doesNotContain("sk-secret")
                    .doesNotContain("internal:8001");
        }
    }

    @Test
    void syncIngestMapsTemporaryUpstreamAndConflictErrorsToFixedMessages() {
        Dtos.DocumentRecord failed503 = failedSyncIngest(
                "tmp.md",
                new UpstreamServiceException(503, "ai-python", "provider sk-hidden http://internal:8001"));
        assertThat(failed503.errorMessage()).isEqualTo("Upstream service is temporarily unavailable.");
        assertThat(failed503.errorMessage()).doesNotContain("sk-hidden").doesNotContain("internal:8001");

        Dtos.DocumentRecord failed409 = failedSyncIngest(
                "dim.md",
                new UpstreamServiceException(409, "engine-rust", "raw dimension secret"));
        assertThat(failed409.errorMessage()).isEqualTo("Embedding dimension mismatch.");
        assertThat(failed409.errorMessage()).doesNotContain("raw dimension secret");
    }

    private Dtos.DocumentRecord failedSyncIngest(String filename, RuntimeException failure) {
        UpsertIngestTest.FakeAiPythonClient ai = new UpsertIngestTest.FakeAiPythonClient();
        ai.embedFn = texts -> {
            throw failure;
        };
        UpsertIngestTest.FakeEngineRustClient rust = new UpsertIngestTest.FakeEngineRustClient();
        UpsertIngestTest.TrackingRepository repo =
                new UpsertIngestTest.TrackingRepository(repository);
        RagOrchestrator testOrchestrator = new RagOrchestrator(new AppProperties(
                aiPythonServer.url("/").toString(),
                engineRustServer.url("/").toString(),
                800,
                120,
                20L * 1024 * 1024
        ), repo, ai, rust);
        String docId = filename.replace(".", "-");
        assertThatThrownBy(() -> testOrchestrator.ingestWithDocId(
                "default", docId, filename, "text/markdown", "content".getBytes(StandardCharsets.UTF_8)
        )).isInstanceOf(failure.getClass());
        return repository.findById("default", docId).orElseThrow();
    }

    @Test
    void bm25QuerySkipsEmbedAndEmptySearchSkipsGenerate() throws Exception {
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[]}
                        """));

        Dtos.QueryResponse res = orchestrator.query(new Dtos.QueryRequest("Something missing?", 5, "bm25", null));

        assertThat(aiPythonServer.getRequestCount()).isZero();
        assertThat(engineRustServer.getRequestCount()).isEqualTo(1);
        assertThat(res.sources()).isEmpty();
        assertThat(res.timingsMs().embed()).isZero();
        assertThat(res.timingsMs().generate()).isZero();
        assertThat(res.answer()).contains("No relevant passages");

        RecordedRequest searchReq = engineRustServer.takeRequest();
        assertThat(searchReq.getPath()).isEqualTo("/search");
    }

    @Test
    void hybridQueryEmbedsSearchesAndGeneratesWithCitations() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[1.0,0.0]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[{"chunk_id":"d1#chunk-0","doc_id":"d1","filename":"arch.md","index":0,"text":"Rust handles hybrid search.","score":0.032,"vector_score":0.99,"bm25_score":1.8}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"answer":"Rust performs hybrid search [1].","model":"deepseek-v4.1-flash","usage":{"total_tokens":42}}
                        """));

        Dtos.QueryResponse res = orchestrator.query(new Dtos.QueryRequest("Who performs the search?", 3, "hybrid", null));

        assertThat(res.answer()).isEqualTo("Rust performs hybrid search [1].");
        assertThat(res.model()).isEqualTo("deepseek-v4.1-flash");
        assertThat(res.sources()).hasSize(1);
        assertThat(res.sources().get(0).citationId()).isEqualTo(1);
        assertThat(res.sources().get(0).filename()).isEqualTo("arch.md");
    }

    @Test
    void rollsBackRustIndexWhenMarkReadyFailsAfterIndexing() throws Exception {
        DocumentRepository failingRepo = new DocumentRepository(null) {
            @Override
            public void insertProcessing(String tenantId, String docId, String filename, String contentType, long sizeBytes) {
                repository.insertProcessing(tenantId, docId, filename, contentType, sizeBytes);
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
                repository.insertProcessing(tenantId, docId, filename, contentType, sizeBytes, metadataJson);
            }

            @Override
            public void markReady(String tenantId, String docId, int chunkCount) {
                throw new RuntimeException("DB disk full");
            }

            @Override
            public void markFailed(String tenantId, String docId, String errorMessage) {
                repository.markFailed(tenantId, docId, errorMessage);
            }
        };

        AppProperties props = new AppProperties(
                aiPythonServer.url("/").toString(),
                engineRustServer.url("/").toString(),
                800,
                120,
                20L * 1024 * 1024
        );
        RagOrchestrator spyOrchestrator = new RagOrchestrator(
                props,
                failingRepo,
                new AiPythonClient(RestClient.builder().baseUrl(props.aiPythonUrl()).build()),
                new EngineRustClient(RestClient.builder().baseUrl(props.engineRustUrl()).build())
        );

        aiPythonServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"rollback.md","text":"Rollback test.","char_count":14,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Rollback test.","char_start":0,"char_end":14}]}
                        """));
        aiPythonServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[1.0,0.0]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","removed_chunks":1}
                        """));

        assertThatThrownBy(() -> spyOrchestrator.ingest(
                "rollback.md",
                "text/markdown",
                "Rollback test.".getBytes(StandardCharsets.UTF_8)
        )).hasMessageContaining("DB disk full");

        // Rust must receive: /chunk, /index, and compensating DELETE /documents/{docId}
        assertThat(engineRustServer.getRequestCount()).isEqualTo(3);
        engineRustServer.takeRequest(); // /chunk
        engineRustServer.takeRequest(); // /index
        RecordedRequest rollbackReq = engineRustServer.takeRequest();
        assertThat(rollbackReq.getMethod()).isEqualTo("DELETE");
        assertThat(rollbackReq.getPath()).startsWith("/documents/");
    }

    @Test
    void tenantAwareIngestQueryAndDeleteCarryTenantId() throws Exception {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"tenant.md","text":"Tenant scoped content.","char_count":23,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Tenant scoped content.","char_start":0,"char_end":23}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.8,0.6]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));

        Dtos.IngestResponse response = orchestrator.ingest(
                "tenant-a",
                "tenant.md",
                "text/markdown",
                "Tenant scoped content.".getBytes(StandardCharsets.UTF_8)
        );
        String docId = response.document().docId();

        assertThat(repository.findById("tenant-a", docId)).isPresent();
        assertThat(repository.findById("default", docId)).isEmpty();
        assertThat(orchestrator.findDocument("tenant-a", docId)).isPresent();
        assertThat(orchestrator.findDocument("default", docId)).isEmpty();
        assertThat(orchestrator.listDocuments("tenant-a")).extracting(Dtos.DocumentRecord::docId).contains(docId);
        assertThat(orchestrator.listDocuments("default")).extracting(Dtos.DocumentRecord::docId).doesNotContain(docId);

        engineRustServer.takeRequest(); // /chunk
        RecordedRequest indexReq = engineRustServer.takeRequest();
        assertThat(indexReq.getPath()).isEqualTo("/index");
        assertThat(indexReq.getBody().readUtf8()).contains("\"tenant_id\":\"tenant-a\"");

        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[]}
                        """));
        orchestrator.query("tenant-a", new Dtos.QueryRequest("scoped?", 5, "bm25", null));
        RecordedRequest searchReq = engineRustServer.takeRequest();
        assertThat(searchReq.getBody().readUtf8()).contains("\"tenant_id\":\"tenant-a\"");

        // Seed the same doc_id in the default tenant; deleting tenant-a must not touch it.
        repository.insertProcessing("default", docId, "defaultcopy.md", "text/markdown", 10L);
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","removed_chunks":1}
                        """));
        orchestrator.deleteDocument("tenant-a", docId);
        RecordedRequest deleteReq = engineRustServer.takeRequest();
        assertThat(deleteReq.getMethod()).isEqualTo("DELETE");
        assertThat(deleteReq.getPath()).isEqualTo("/documents/" + docId + "?tenant_id=tenant-a");
        assertThat(repository.findById("tenant-a", docId)).isEmpty();
        assertThat(repository.findById("default", docId)).isPresent();
    }

    @Test
    void ingestsImageFileThroughMultimodalPipeline() {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"photo.jpg","text":"Photo of a white dog making a silence sign.","char_count":43,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Photo of a white dog making a silence sign.","char_start":0,"char_end":43}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.6,0.8]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));

        Dtos.IngestResponse response = orchestrator.ingest(
                "photo.jpg",
                "image/jpeg",
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}
        );

        assertThat(response.document().status()).isEqualTo("READY");
        assertThat(response.document().filename()).isEqualTo("photo.jpg");
        assertThat(response.document().chunkCount()).isEqualTo(1);
    }

    @Test
    void ingestForwardsMetadataToRepositoryAndEngineAndDefaultsToEmptyMap() throws Exception {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"meta.md","text":"Metadata content.","char_count":18,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Metadata content.","char_start":0,"char_end":17}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.7,0.3]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));

        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("source", "runbook");
        metadata.put("tier", "gold");
        Dtos.IngestResponse response = orchestrator.ingest(
                "tenant-meta",
                "meta.md",
                "text/markdown",
                "Metadata content.".getBytes(StandardCharsets.UTF_8),
                metadata
        );
        String docId = response.document().docId();

        assertThat(response.document().metadata()).containsExactlyEntriesOf(metadata);
        assertThat(repository.findById("tenant-meta", docId).orElseThrow().metadata())
                .containsExactlyEntriesOf(metadata);
        assertThat(repository.findById("default", docId)).isEmpty();

        engineRustServer.takeRequest(); // /chunk
        RecordedRequest indexReq = engineRustServer.takeRequest();
        assertThat(indexReq.getPath()).isEqualTo("/index");
        JsonNode indexBody = MAPPER.readTree(indexReq.getBody().readUtf8());
        assertThat(indexBody.path("tenant_id").asText()).isEqualTo("tenant-meta");
        assertThat(indexBody.path("metadata").isObject()).isTrue();
        assertThat(indexBody.path("metadata").path("source").asText()).isEqualTo("runbook");
        assertThat(indexBody.path("metadata").path("tier").asText()).isEqualTo("gold");

        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"filename":"plain.md","text":"Plain content.","char_count":14,"page_count":null}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"chunks":[{"chunk_id":"c0","index":0,"text":"Plain content.","char_start":0,"char_end":14}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.7,0.3]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"doc_id":"any","indexed_chunks":1,"total_chunks":1,"dim":2}
                        """));

        Dtos.IngestResponse plain = orchestrator.ingest(
                "tenant-meta",
                "plain.md",
                "text/markdown",
                "Plain content.".getBytes(StandardCharsets.UTF_8)
        );
        assertThat(plain.document().metadata()).isEmpty();
        assertThat(repository.findById("tenant-meta", plain.document().docId()).orElseThrow().metadata()).isEmpty();

        engineRustServer.takeRequest(); // /chunk
        RecordedRequest plainIndexReq = engineRustServer.takeRequest();
        JsonNode plainIndexBody = MAPPER.readTree(plainIndexReq.getBody().readUtf8());
        assertThat(plainIndexBody.path("metadata").isObject()).isTrue();
        assertThat(plainIndexBody.path("metadata").isEmpty()).isTrue();
    }

    @Test
    void queryForwardsMetadataFiltersInEngineRequestAndDefaultsNullForLegacy() throws Exception {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[1.0,0.0]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[]}
                        """));

        Map<String, String> filters = new LinkedHashMap<>();
        filters.put("source", "faq");
        orchestrator.query(
                "tenant-meta",
                new Dtos.QueryRequest("filtered?", 5, "hybrid", null, filters, 0.25, 2.5, "mmr", 0.4)
        );
        RecordedRequest filteredReq = engineRustServer.takeRequest();
        assertThat(filteredReq.getPath()).isEqualTo("/search");
        JsonNode filteredBody = MAPPER.readTree(filteredReq.getBody().readUtf8());
        assertThat(filteredBody.path("tenant_id").asText()).isEqualTo("tenant-meta");
        assertThat(filteredBody.path("metadata_filters").path("source").asText()).isEqualTo("faq");
        assertThat(filteredBody.path("vector_weight").asDouble()).isEqualTo(0.25);
        assertThat(filteredBody.path("bm25_weight").asDouble()).isEqualTo(2.5);
        assertThat(filteredBody.path("rerank").asText()).isEqualTo("mmr");
        assertThat(filteredBody.path("rerank_lambda").asDouble()).isEqualTo(0.4);

        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[1.0,0.0]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[]}
                        """));

        orchestrator.query("tenant-meta", new Dtos.QueryRequest("legacy?", 3, "hybrid", null));
        RecordedRequest legacyReq = engineRustServer.takeRequest();
        JsonNode legacyBody = MAPPER.readTree(legacyReq.getBody().readUtf8());
        assertThat(legacyBody.has("metadata_filters")).isTrue();
        assertThat(legacyBody.path("metadata_filters").isNull()).isTrue();
        assertThat(legacyBody.has("vector_weight")).isTrue();
        assertThat(legacyBody.path("vector_weight").isNull()).isTrue();
        assertThat(legacyBody.has("bm25_weight")).isTrue();
        assertThat(legacyBody.path("bm25_weight").isNull()).isTrue();
        assertThat(legacyBody.has("rerank")).isTrue();
        assertThat(legacyBody.path("rerank").isNull()).isTrue();
        assertThat(legacyBody.has("rerank_lambda")).isTrue();
        assertThat(legacyBody.path("rerank_lambda").isNull()).isTrue();

        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[1.0,0.0]],"model":"gemini-embedding-2","dim":2}
                        """));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[]}
                        """));

        orchestrator.query(
                "tenant-meta",
                new Dtos.QueryRequest("explicit none?", 5, "hybrid", null, null, null, null, "none", null)
        );
        RecordedRequest noneReq = engineRustServer.takeRequest();
        JsonNode noneBody = MAPPER.readTree(noneReq.getBody().readUtf8());
        assertThat(noneBody.has("rerank")).isTrue();
        assertThat(noneBody.path("rerank").isNull()).isTrue();
        assertThat(noneBody.has("rerank_lambda")).isTrue();
        assertThat(noneBody.path("rerank_lambda").isNull()).isTrue();
    }

    @Test
    void retrieveReturnsHitsWithoutGeneratingAndQueryWithUsageExposesUsage() throws Exception {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"vectors\":[[0.1,0.2]],\"model\":\"m\",\"dim\":2}"));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[{"chunk_id":"c0","doc_id":"doc-a","filename":"faq.md","index":0,
                         "text":"Warranty 12 months.","score":0.9,"vector_score":0.8,"bm25_score":0.7}]}
                        """));

        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve(
                "tenant-retrieve",
                new Dtos.QueryRequest("  Warranty?  ", 5, "hybrid", null));
        assertThat(retrieval.question()).isEqualTo("Warranty?");
        assertThat(retrieval.mode()).isEqualTo("hybrid");
        assertThat(retrieval.hits()).hasSize(1);
        assertThat(retrieval.sources()).hasSize(1);
        assertThat(retrieval.sources().get(0).citationId()).isEqualTo(1);
        assertThat(retrieval.sources().get(0).docId()).isEqualTo("doc-a");
        assertThat(retrieval.sources().get(0).snippet()).isEqualTo("Warranty 12 months.");
        assertThat(retrieval.embedMs()).isGreaterThanOrEqualTo(0L);
        assertThat(retrieval.searchMs()).isGreaterThanOrEqualTo(0L);
        assertThat(aiPythonServer.getRequestCount()).isEqualTo(1);
        assertThat(engineRustServer.getRequestCount()).isEqualTo(1);
        RecordedRequest searchReq = engineRustServer.takeRequest();
        assertThat(searchReq.getBody().readUtf8()).contains("\"tenant_id\":\"tenant-retrieve\"");

        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"vectors\":[[0.1,0.2]],\"model\":\"m\",\"dim\":2}"));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[{"chunk_id":"c0","doc_id":"doc-a","filename":"faq.md","index":0,
                         "text":"Warranty 12 months.","score":0.9,"vector_score":0.8,"bm25_score":0.7}]}
                        """));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"answer":"Answer [1]","model":"gen-model",
                         "usage":{"prompt_tokens":5,"completion_tokens":7,"total_tokens":12}}
                        """));

        RagOrchestrator.QueryOutcome outcome = orchestrator.queryWithUsage(
                "tenant-retrieve",
                new Dtos.QueryRequest("Warranty?", 5, "hybrid", null));
        assertThat(outcome.response().answer()).isEqualTo("Answer [1]");
        assertThat(outcome.response().model()).isEqualTo("gen-model");
        assertThat(outcome.response().mode()).isEqualTo("hybrid");
        assertThat(outcome.response().sources()).hasSize(1);
        assertThat(outcome.usage()).containsEntry("prompt_tokens", 5)
                .containsEntry("completion_tokens", 7)
                .containsEntry("total_tokens", 12);
        assertThat(aiPythonServer.getRequestCount()).isEqualTo(3);

        List<Dtos.GenerateChunk> chunks = orchestrator.generateChunks(retrieval);
        assertThat(chunks).extracting(Dtos.GenerateChunk::citationId).containsExactly(1);
        assertThat(chunks.get(0).filename()).isEqualTo("faq.md");
        assertThat(chunks.get(0).text()).isEqualTo("Warranty 12 months.");
    }

    @Test
    void streamAnswerDelegatesToStreamingEndpointAndForwardsEvents() throws Exception {
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"vectors\":[[0.1,0.2]],\"model\":\"m\",\"dim\":2}"));
        engineRustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"results":[{"chunk_id":"c0","doc_id":"doc-a","filename":"faq.md","index":0,
                         "text":"Warranty 12 months.","score":0.9,"vector_score":0.8,"bm25_score":0.7}]}
                        """));
        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve(
                "tenant-stream",
                new Dtos.QueryRequest("Stream?", 5, "hybrid", null));
        aiPythonServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"type":"delta","text":"Hi"}

                        data: {"type":"done","model":"stream-model","usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}

                        """));

        List<String> deltas = new java.util.ArrayList<>();
        List<String> doneModels = new java.util.ArrayList<>();
        orchestrator.streamAnswer(retrieval, new AiPythonClient.StreamHandler() {
            @Override
            public void onDelta(String text) {
                deltas.add(text);
            }

            @Override
            public void onDone(String model, Map<String, Object> usage) {
                doneModels.add(model);
            }
        });
        assertThat(deltas).containsExactly("Hi");
        assertThat(doneModels).containsExactly("stream-model");
        // Drain previously recorded embed and search requests to reach the stream request.
        RecordedRequest embedReq = aiPythonServer.takeRequest();
        RecordedRequest streamReq = aiPythonServer.takeRequest();
        JsonNode streamBody = MAPPER.readTree(streamReq.getBody().readUtf8());
        assertThat(streamBody.path("question").asText()).isEqualTo("Stream?");
        assertThat(streamBody.path("chunks").get(0).path("citation_id").asInt()).isEqualTo(1);
        assertThat(embedReq.getPath()).isEqualTo("/embed");
    }
}
