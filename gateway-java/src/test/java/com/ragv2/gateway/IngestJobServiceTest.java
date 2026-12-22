package com.ragv2.gateway;

import com.ragv2.gateway.config.JobProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.IngestJobRecord;
import com.ragv2.gateway.model.IngestJobStatus;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.model.V1Dtos;
import com.ragv2.gateway.repository.IngestJobRepository;
import com.ragv2.gateway.service.ApiProblemException;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import com.ragv2.gateway.service.IngestJobService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import com.ragv2.gateway.service.PayloadTooLargeException;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ingest_svc_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        // Keep the Spring bean's scheduled cleanup from firing during this class
        // (it would delete rows based on the real clock). Workers of the bean are
        // stopped in setUp; all jobs here run through manual service instances.
        "rag.jobs.cleanup-interval-ms=86400000"
})
class IngestJobServiceTest {

    private static final Instant T0 = Instant.parse("2026-06-01T10:00:00Z");

    @Autowired
    private IngestJobRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private IngestJobService springJobService;

    private final List<IngestJobService> services = new ArrayList<>();
    private RagOrchestrator orchestrator;

    static final class MutableClock extends Clock {
        private volatile Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void set(Instant newInstant) {
            this.instant = newInstant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @BeforeEach
    void setUp() {
        // Stop the context bean's workers so they cannot claim manually inserted
        // jobs or mark rows interrupted behind the manual services' backs.
        springJobService.stop();
        jdbcTemplate.update("DELETE FROM ingest_jobs");
        orchestrator = Mockito.mock(RagOrchestrator.class);
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        for (IngestJobService service : services) {
            service.stop();
        }
        services.clear();
        MDC.clear();
    }

    private IngestJobService newService(JobProperties properties, IngestConcurrencyGuard guard, Clock clock) {
        return newService(repository, properties, guard, clock);
    }

    private IngestJobService newService(
            IngestJobRepository repo, JobProperties properties, IngestConcurrencyGuard guard, Clock clock) {
        IngestJobService service = new IngestJobService(repo, orchestrator, guard, properties, clock);
        services.add(service);
        return service;
    }

    private IngestJobService newService() {
        return newService(new JobProperties(1, 16, 168, 3600000L),
                new IngestConcurrencyGuard(limits(4)), Clock.fixed(T0, ZoneOffset.UTC));
    }

    private static LimitsProperties limits(int maxConcurrent) {
        return new LimitsProperties(4000, 65536, 22020096, 100, maxConcurrent, 60, 10, 30);
    }

    private static RagOrchestrator.IngestOutcome successOutcome(String docId, int chunks, boolean created) {
        Dtos.DocumentRecord doc = new Dtos.DocumentRecord(
                docId, "notes.md", "text/markdown", 5L, "READY", chunks, null, T0, Map.of());
        return new RagOrchestrator.IngestOutcome(
                new Dtos.IngestResponse(doc, new Dtos.IngestTimings(1, 1, 1, 1, 4)), created);
    }

    private void stubSuccess(int chunks, boolean created) {
        when(orchestrator.ingestWithDocId(
                anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    RagOrchestrator.IngestStageListener listener = invocation.getArgument(6);
                    listener.onStage("parse");
                    listener.onStage("chunk");
                    listener.onStage("embed");
                    listener.onStage("index");
                    return successOutcome(invocation.getArgument(1), chunks, created);
                });
    }

    private IngestJobRecord awaitStatus(String tenantId, String jobId, IngestJobStatus expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        IngestJobRecord last = null;
        while (System.nanoTime() < deadline) {
            last = repository.findById(tenantId, jobId).orElse(null);
            if (last != null && last.status() == expected) {
                return last;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for " + expected + "; last=" + last);
    }

    @Test
    void submitReturnsQueuedJobAndPersistsRow() {
        IngestJobService service = newService();
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);

        IngestJobService.Submission submission = service.submit(
                "tenant-submit", "doc-1", "notes.md", "text/markdown", payload, Map.of("k", "v"), "key-1");

        assertThat(submission.replayed()).isFalse();
        V1Dtos.IngestJobResponse job = submission.job();
        assertThat(job.jobId()).hasSize(36);
        UUID.fromString(job.jobId());
        assertThat(job.status()).isEqualTo("queued");
        assertThat(job.stage()).isNull();
        assertThat(job.docId()).isEqualTo("doc-1");
        assertThat(job.filename()).isEqualTo("notes.md");
        assertThat(job.created()).isNull();
        assertThat(job.chunks()).isNull();
        assertThat(job.error()).isNull();
        assertThat(job.createdAt()).isEqualTo(T0);
        assertThat(job.updatedAt()).isEqualTo(T0);

        IngestJobRecord row = repository.findById("tenant-submit", job.jobId()).orElseThrow();
        assertThat(row.status()).isEqualTo(IngestJobStatus.QUEUED);
        assertThat(row.payload()).isEqualTo(payload);
        assertThat(row.metadataJson()).contains("\"k\":\"v\"");
    }

    @Test
    void submitGeneratesDocIdWhenMissing() {
        IngestJobService service = newService();
        var submission = service.submit(
                "tenant-auto", null, "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        assertThat(submission.job().docId()).isNotBlank();
        UUID.fromString(submission.job().docId());
    }

    @Test
    void idempotentReplayReturnsOriginalJobAndDocId() {
        IngestJobService service = newService();
        byte[] payload = "same".getBytes(StandardCharsets.UTF_8);
        var first = service.submit("tenant-replay", null, "notes.md", "text/markdown", payload, Map.of(), "replay-key");
        var second = service.submit(
                "tenant-replay", null, "notes.md", "text/markdown",
                "same".getBytes(StandardCharsets.UTF_8), Map.of(), "replay-key");

        assertThat(second.replayed()).isTrue();
        assertThat(second.job().jobId()).isEqualTo(first.job().jobId());
        assertThat(second.job().docId()).isEqualTo(first.job().docId());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ingest_jobs WHERE tenant_id='tenant-replay'", Integer.class)).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentRequestConflicts() {
        IngestJobService service = newService();
        byte[] payload = "same".getBytes(StandardCharsets.UTF_8);
        service.submit("tenant-conflict", "doc-a", "notes.md", "text/markdown", payload, Map.of("k", "v"), "base-key");

        assertConflict(() -> service.submit("tenant-conflict", "doc-a", "notes.md", "text/markdown",
                "different".getBytes(StandardCharsets.UTF_8), Map.of("k", "v"), "base-key"), "bytes");
        assertConflict(() -> service.submit("tenant-conflict", "doc-b", "notes.md", "text/markdown",
                payload, Map.of("k", "v"), "base-key"), "docId");
        assertConflict(() -> service.submit("tenant-conflict", "doc-a", "other.md", "text/markdown",
                payload, Map.of("k", "v"), "base-key"), "filename");
        assertConflict(() -> service.submit("tenant-conflict", "doc-a", "notes.md", "text/plain",
                payload, Map.of("k", "v"), "base-key"), "contentType");
        assertConflict(() -> service.submit("tenant-conflict", "doc-a", "notes.md", "text/markdown",
                payload, Map.of("k", "changed"), "base-key"), "metadata");
    }

    private void assertConflict(Runnable action, String label) {
        assertThatThrownBy(action::run)
                .as(label)
                .isInstanceOf(ApiProblemException.class)
                .satisfies(ex -> {
                    ApiProblemException problem = (ApiProblemException) ex;
                    assertThat(problem.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(problem.getCode()).isEqualTo("idempotency_conflict");
                    assertThat(problem.getDetail())
                            .isEqualTo("Idempotency-Key was already used with a different request.");
                });
    }

    @Test
    void sameKeyInAnotherTenantIsSeparateJob() {
        IngestJobService service = newService();
        byte[] payload = "same".getBytes(StandardCharsets.UTF_8);
        var first = service.submit("tenant-alpha", "doc-1", "notes.md", "text/markdown", payload, Map.of(), "key");
        var second = service.submit("tenant-beta", "doc-1", "notes.md", "text/markdown", payload, Map.of(), "key");
        assertThat(second.replayed()).isFalse();
        assertThat(second.job().jobId()).isNotEqualTo(first.job().jobId());
    }

    @Test
    void invalidKeyBlankTenantAndMalformedDocIdRejectedBeforeInsert() {
        IngestJobService service = newService();
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> service.submit("tenant-bad", "doc", "notes.md", "text/markdown", payload, Map.of(), "bad key!"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit("tenant-bad", "doc", "notes.md", "text/markdown", payload, Map.of(), ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit(" ", "doc", "notes.md", "text/markdown", payload, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit("tenant-bad", "../evil", "notes.md", "text/markdown", payload, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit("tenant-bad", ".", "notes.md", "text/markdown", payload, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit("tenant-bad", "..", "notes.md", "text/markdown", payload, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.submit("tenant-bad", "a".repeat(65), "notes.md", "text/markdown", payload, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ingest_jobs WHERE tenant_id='tenant-bad'", Integer.class)).isZero();
    }

    @Test
    void getIsTenantScopedAnd404ForUnknownOrForeignJobs() {
        IngestJobService service = newService();
        var submission = service.submit("tenant-get", "doc-get", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        assertThat(service.get("tenant-get", submission.job().jobId()).docId()).isEqualTo("doc-get");

        assertThatThrownBy(() -> service.get("tenant-other", submission.job().jobId()))
                .isInstanceOf(ApiProblemException.class)
                .satisfies(ex -> {
                    ApiProblemException p = (ApiProblemException) ex;
                    assertThat(p.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(p.getCode()).isEqualTo("not_found");
                    assertThat(p.getDetail()).isEqualTo("Ingest job not found.");
                });
        assertThatThrownBy(() -> service.get("tenant-get", UUID.randomUUID().toString()))
                .isInstanceOf(ApiProblemException.class)
                .satisfies(ex -> assertThat(((ApiProblemException) ex).getCode()).isEqualTo("not_found"));
    }

    @Test
    void queueFullReturns503RetryAfterAndLeavesNoRow() throws Exception {
        IngestJobService service = newService(
                new JobProperties(1, 2, 168, 3600000L),
                new IngestConcurrencyGuard(limits(2)),
                Clock.fixed(T0, ZoneOffset.UTC));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test latch timeout");
                    }
                    return successOutcome(invocation.getArgument(1), 1, true);
                });
        service.start();
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        var running = service.submit("tenant-full", "doc-run", "notes.md", "text/markdown", payload, Map.of(), "k-run");
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        awaitStatus("tenant-full", running.job().jobId(), IngestJobStatus.RUNNING);

        var q1 = service.submit("tenant-full", "doc-q1", "notes.md", "text/markdown", payload, Map.of(), "k-q1");
        var q2 = service.submit("tenant-full", "doc-q2", "notes.md", "text/markdown", payload, Map.of(), "k-q2");
        assertThat(repository.findById("tenant-full", q1.job().jobId())).isPresent();
        assertThat(repository.findById("tenant-full", q2.job().jobId())).isPresent();

        assertThatThrownBy(() -> service.submit("tenant-full", "doc-q3", "notes.md", "text/markdown", payload, Map.of(), "k-q3"))
                .isInstanceOf(ApiProblemException.class)
                .satisfies(ex -> {
                    ApiProblemException p = (ApiProblemException) ex;
                    assertThat(p.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(p.getCode()).isEqualTo("service_unavailable");
                    assertThat(p.getDetail()).isEqualTo("Async ingest queue is full. Try again later.");
                    assertThat(p.getHeaders()).containsEntry("Retry-After", "5");
                });
        assertThat(repository.findByIdempotencyKey("tenant-full", "k-q3")).isEmpty();

        // A replay of an existing key still succeeds while the queue is full.
        var replay = service.submit("tenant-full", "doc-run", "notes.md", "text/markdown", payload, Map.of(), "k-run");
        assertThat(replay.replayed()).isTrue();

        release.countDown();
        awaitStatus("tenant-full", running.job().jobId(), IngestJobStatus.SUCCEEDED);
    }

    @Test
    void workerProcessesJobStagesSuccessAndClearsPayload() throws Exception {
        IngestJobService service = newService();
        List<String> stages = new CopyOnWriteArrayList<>();
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    RagOrchestrator.IngestStageListener listener = invocation.getArgument(6);
                    for (String stage : List.of("parse", "chunk", "embed", "index")) {
                        listener.onStage(stage);
                        stages.add(stage);
                    }
                    return successOutcome(invocation.getArgument(1), 3, true);
                });
        service.start();
        var submission = service.submit("tenant-work", "doc-work", "notes.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8), Map.of("source", "test"), null);

        IngestJobRecord done = awaitStatus("tenant-work", submission.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(stages).containsExactly("parse", "chunk", "embed", "index");
        assertThat(done.chunkCount()).isEqualTo(3);
        assertThat(done.created()).isTrue();
        assertThat(done.payload()).isNull();
        assertThat(done.stage()).isNull();
        assertThat(done.finishedAt()).isNotNull();

        V1Dtos.IngestJobResponse response = service.get("tenant-work", submission.job().jobId());
        assertThat(response.status()).isEqualTo("succeeded");
        assertThat(response.chunks()).isEqualTo(3);
        assertThat(response.created()).isTrue();
        assertThat(response.error()).isNull();
    }

    @Test
    void stageUpdatesPersistWhileRunning() throws Exception {
        IngestJobService service = newService();
        CountDownLatch atEmbed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    RagOrchestrator.IngestStageListener listener = invocation.getArgument(6);
                    listener.onStage("parse");
                    listener.onStage("chunk");
                    atEmbed.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test latch timeout");
                    }
                    listener.onStage("embed");
                    listener.onStage("index");
                    return successOutcome(invocation.getArgument(1), 1, true);
                });
        service.start();
        var submission = service.submit("tenant-stage", "doc-stage", "notes.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8), Map.of(), null);

        assertThat(atEmbed.await(10, TimeUnit.SECONDS)).isTrue();
        IngestJobRecord running = awaitStatus("tenant-stage", submission.job().jobId(), IngestJobStatus.RUNNING);
        assertThat(running.stage()).isEqualTo("CHUNK");
        V1Dtos.IngestJobResponse response = service.get("tenant-stage", submission.job().jobId());
        assertThat(response.status()).isEqualTo("running");
        assertThat(response.stage()).isEqualTo("chunk");

        release.countDown();
        awaitStatus("tenant-stage", submission.job().jobId(), IngestJobStatus.SUCCEEDED);
    }

    @Test
    void stageUpdateFailureIsSwallowedAndJobStillSucceeds() throws Exception {
        IngestJobRepository failingRepo = new IngestJobRepository(jdbcClient) {
            @Override
            public void updateStage(String tenantId, String jobId, String stage, Instant updatedAt) {
                throw new IllegalStateException("stage db down");
            }
        };
        IngestJobService service = newService(failingRepo,
                new JobProperties(1, 16, 168, 3600000L),
                new IngestConcurrencyGuard(limits(2)),
                Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(2, true);
        service.start();
        var submission = service.submit("tenant-stagefail", "doc-sf", "notes.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8), Map.of(), null);

        IngestJobRecord done = awaitStatus("tenant-stagefail", submission.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(done.chunkCount()).isEqualTo(2);
        assertThat(done.payload()).isNull();
    }

    @Test
    void workerFailureMappingSanitizesErrors() throws Exception {
        IngestJobService service = newService();
        service.start();
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);

        assertFailure(service, "tenant-fm", "doc-503",
                new UpstreamServiceException(503, "ai-python", "embed down\nsecond line"), "service_unavailable", "Upstream service is temporarily unavailable.");
        assertFailure(service, "tenant-fm", "doc-429",
                new UpstreamServiceException(429, "engine-rust", "busy\r\nnow"), "service_unavailable", "Upstream service is temporarily unavailable.");
        assertFailure(service, "tenant-fm", "doc-409",
                new UpstreamServiceException(409, "engine-rust", "dimension conflict"), "conflict", "Embedding dimension mismatch.");
        assertFailure(service, "tenant-fm", "doc-404",
                new UpstreamServiceException(404, "ai-python", "missing thing"), "upstream_unavailable", "Upstream service returned an error.");
        assertFailure(service, "tenant-fm", "doc-415",
                new UpstreamServiceException(415, "ai-python", "raw unsupported detail"), "unsupported_media_type", "Unsupported file type.");
        assertFailure(service, "tenant-fm", "doc-422",
                new UpstreamServiceException(422, "ai-python", "raw parse detail"), "unprocessable_entity", "The document could not be parsed.");
        assertFailure(service, "tenant-fm", "doc-501",
                new UpstreamServiceException(501, "ai-python", "raw image detail"), "unprocessable_entity",
                "Image ingestion is not supported in demo mode; configure a vision-capable provider.");
        assertFailure(service, "tenant-fm", "doc-400",
                new UpstreamServiceException(400, "ai-python", "raw bad request"), "upstream_unavailable", "Upstream service returned an error.");
        assertFailure(service, "tenant-fm", "doc-toolarge",
                new PayloadTooLargeException("too big"), "payload_too_large", "too big");
        assertFailure(service, "tenant-fm", "doc-invalid",
                new IllegalArgumentException("bad filename"), "validation_error", "bad filename");
        assertFailure(service, "tenant-fm", "doc-unexpected",
                new RuntimeException("TOPSECRET raw failure"), "internal_error", "Ingest failed.");

        // Upstream detail is never persisted, however long it is.
        Mockito.reset(orchestrator);
        String longDetail = "x".repeat(1500);
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(new UpstreamServiceException(502, "ai-python", longDetail));
        var longJob = service.submit("tenant-fm", "doc-long", "notes.md", "text/markdown", payload, Map.of(), null);
        IngestJobRecord longFailed = awaitStatus("tenant-fm", longJob.job().jobId(), IngestJobStatus.FAILED);
        assertThat(longFailed.errorCode()).isEqualTo("upstream_unavailable");
        assertThat(longFailed.errorMessage()).isEqualTo("Upstream service returned an error.");
        assertThat(longFailed.payload()).isNull();
        assertThat(longFailed.stage()).isNull();
    }

    @Test
    void upstreamSecretDetailNeverPersistedOrLogged() throws Exception {
        IngestJobService service = newService();
        service.start();
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(new UpstreamServiceException(503, "ai-python",
                        "provider rejected sk-xyz via http://internal:8001/secret-path"));

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(IngestJobService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var submission = service.submit("tenant-secret", "doc-secret", "notes.md", "text/markdown",
                    "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
            IngestJobRecord failed = awaitStatus("tenant-secret", submission.job().jobId(), IngestJobStatus.FAILED);
            assertThat(failed.errorCode()).isEqualTo("service_unavailable");
            assertThat(failed.errorMessage()).isEqualTo("Upstream service is temporarily unavailable.");
            assertThat(failed.errorMessage()).doesNotContain("sk-xyz").doesNotContain("internal:8001");

            V1Dtos.IngestJobResponse response = service.get("tenant-secret", submission.job().jobId());
            assertThat(response.error()).isNotNull();
            assertThat(response.error().message())
                    .doesNotContain("sk-xyz").doesNotContain("internal:8001").doesNotContain("secret-path");
        } finally {
            logger.detachAppender(appender);
        }
        for (ch.qos.logback.classic.spi.ILoggingEvent event : appender.list) {
            assertThat(event.getFormattedMessage())
                    .doesNotContain("sk-xyz").doesNotContain("internal:8001").doesNotContain("secret-path");
        }
    }

    private void assertFailure(
            IngestJobService service, String tenantId, String docId, RuntimeException failure,
            String expectedCode, String expectedMessage) throws Exception {
        Mockito.reset(orchestrator);
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(failure);
        var submission = service.submit(tenantId, docId, "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        IngestJobRecord failed = awaitStatus(tenantId, submission.job().jobId(), IngestJobStatus.FAILED);
        assertThat(failed.errorCode()).as(docId).isEqualTo(expectedCode);
        assertThat(failed.errorMessage()).as(docId).isEqualTo(expectedMessage);
        assertThat(failed.errorMessage()).doesNotContain("TOPSECRET");
        assertThat(failed.payload()).isNull();
        assertThat(failed.stage()).isNull();
        assertThat(failed.finishedAt()).isNotNull();
    }

    private void assertRemainsQueued(String tenantId, String jobId, long windowMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMs);
        while (System.nanoTime() < deadline) {
            IngestJobRecord record = repository.findById(tenantId, jobId).orElseThrow();
            assertThat(record.status()).isEqualTo(IngestJobStatus.QUEUED);
            assertThat(record.startedAt()).isNull();
            Thread.sleep(20);
        }
    }

    @Test
    void jobsAreNotMarkedRunningUntilPermitAcquired() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(new JobProperties(1, 16, 168, 3600000L), guard,
                Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(1, true);
        assertThat(guard.tryAcquire()).isTrue();
        service.start();
        var submission = service.submit("tenant-permit", "doc-permit", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);

        // State polling (not a single fixed sleep): the job must stay QUEUED
        // with no started_at for the whole window while the permit is held.
        assertRemainsQueued("tenant-permit", submission.job().jobId(), 500);
        Mockito.verifyNoInteractions(orchestrator);

        guard.release();
        awaitStatus("tenant-permit", submission.job().jobId(), IngestJobStatus.SUCCEEDED);
        // Permit released again after success.
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void secondJobWaitsForSharedPermitWhileFirstRuns() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(new JobProperties(2, 16, 168, 3600000L), guard,
                Clock.fixed(T0, ZoneOffset.UTC));
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    int n = invocations.incrementAndGet();
                    if (n == 1) {
                        firstEntered.countDown();
                        if (!releaseFirst.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("test latch timeout");
                        }
                    }
                    return successOutcome(invocation.getArgument(1), 1, true);
                });
        service.start();
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        var first = service.submit("tenant-shared", "doc-first", "notes.md", "text/markdown", payload, Map.of(), null);
        assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();
        // Sync path sees the permit as taken while the async job runs.
        assertThat(guard.tryAcquire()).isFalse();

        var second = service.submit("tenant-shared", "doc-second", "notes.md", "text/markdown", payload, Map.of(), null);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        while (System.nanoTime() < deadline) {
            assertThat(invocations.get()).isEqualTo(1);
            assertThat(repository.findById("tenant-shared", second.job().jobId()).orElseThrow().status())
                    .isEqualTo(IngestJobStatus.QUEUED);
            Thread.sleep(20);
        }

        releaseFirst.countDown();
        awaitStatus("tenant-shared", first.job().jobId(), IngestJobStatus.SUCCEEDED);
        awaitStatus("tenant-shared", second.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(invocations.get()).isEqualTo(2);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void permitReleasedAfterFailure() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(new JobProperties(1, 16, 168, 3600000L), guard,
                Clock.fixed(T0, ZoneOffset.UTC));
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(new IllegalArgumentException("nope"));
        service.start();
        var submission = service.submit("tenant-permitfail", "doc-pf", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        awaitStatus("tenant-permitfail", submission.job().jobId(), IngestJobStatus.FAILED);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    /** Repository that injects a bounded number of failures per method. */
    private static final class FaultyRepository extends IngestJobRepository {
        final AtomicInteger countQueuedFailures = new AtomicInteger();
        final AtomicInteger findOldestFailures = new AtomicInteger();
        final AtomicInteger markRunningFailures = new AtomicInteger();
        final AtomicBoolean markSucceededFailOnce = new AtomicBoolean(false);
        final AtomicBoolean markFailedFailOnce = new AtomicBoolean(false);
        final CountDownLatch terminalFaultSeen = new CountDownLatch(1);

        FaultyRepository(JdbcClient jdbc) {
            super(jdbc);
        }

        @Override
        public int countQueued() {
            if (countQueuedFailures.getAndDecrement() > 0) {
                throw new IllegalStateException("countQueued db down");
            }
            return super.countQueued();
        }

        @Override
        public java.util.Optional<com.ragv2.gateway.model.IngestJobRecord> findOldestQueued() {
            if (findOldestFailures.getAndDecrement() > 0) {
                throw new IllegalStateException("findOldest db down");
            }
            return super.findOldestQueued();
        }

        @Override
        public boolean markRunning(String tenantId, String jobId, Instant startedAt) {
            if (markRunningFailures.getAndDecrement() > 0) {
                throw new IllegalStateException("markRunning db down");
            }
            return super.markRunning(tenantId, jobId, startedAt);
        }

        @Override
        public void markSucceeded(String tenantId, String jobId, int chunkCount, boolean created, Instant finishedAt) {
            if (markSucceededFailOnce.getAndSet(false)) {
                terminalFaultSeen.countDown();
                throw new IllegalStateException("markSucceeded db down");
            }
            super.markSucceeded(tenantId, jobId, chunkCount, created, finishedAt);
        }

        @Override
        public void markFailed(String tenantId, String jobId, String errorCode, String errorMessage, Instant finishedAt) {
            if (markFailedFailOnce.getAndSet(false)) {
                terminalFaultSeen.countDown();
                throw new IllegalStateException("markFailed db down");
            }
            super.markFailed(tenantId, jobId, errorCode, errorMessage, finishedAt);
        }
    }

    private String insertJobDirectly(IngestJobRepository repo, String tenantId, String docId) {
        String jobId = UUID.randomUUID().toString();
        repo.insert(jobId, tenantId, null, "hash-" + docId, docId, "notes.md", "text/markdown",
                1L, "{}", "x".getBytes(StandardCharsets.UTF_8), T0);
        return jobId;
    }

    @Test
    void workerSurvivesCountQueuedFaultsAndDrainsQueue() throws Exception {
        FaultyRepository faulty = new FaultyRepository(jdbcClient);
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(faulty,
                new JobProperties(1, 16, 168, 3600000L), guard, Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(1, true);
        String first = insertJobDirectly(faulty, "tenant-fault-count", "doc-fault-1");
        String second = insertJobDirectly(faulty, "tenant-fault-count", "doc-fault-2");
        faulty.countQueuedFailures.set(3);

        service.start();

        awaitStatus("tenant-fault-count", first, IngestJobStatus.SUCCEEDED);
        awaitStatus("tenant-fault-count", second, IngestJobStatus.SUCCEEDED);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void workerSurvivesFindOldestQueuedFaultsAndDrainsQueue() throws Exception {
        FaultyRepository faulty = new FaultyRepository(jdbcClient);
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(faulty,
                new JobProperties(1, 16, 168, 3600000L), guard, Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(1, true);
        String jobId = insertJobDirectly(faulty, "tenant-fault-find", "doc-fault-find");
        faulty.findOldestFailures.set(2);

        service.start();

        awaitStatus("tenant-fault-find", jobId, IngestJobStatus.SUCCEEDED);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void workerSurvivesMarkRunningFaultInClaimAndDrainsQueue() throws Exception {
        FaultyRepository faulty = new FaultyRepository(jdbcClient);
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(faulty,
                new JobProperties(1, 16, 168, 3600000L), guard, Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(1, true);
        String jobId = insertJobDirectly(faulty, "tenant-fault-claim", "doc-fault-claim");
        faulty.markRunningFailures.set(1);

        service.start();

        awaitStatus("tenant-fault-claim", jobId, IngestJobStatus.SUCCEEDED);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void workerSurvivesMarkSucceededFaultAndStillDrainsNextJob() throws Exception {
        FaultyRepository faulty = new FaultyRepository(jdbcClient);
        faulty.markSucceededFailOnce.set(true);
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(faulty,
                new JobProperties(1, 16, 168, 3600000L), guard, Clock.fixed(T0, ZoneOffset.UTC));
        stubSuccess(1, true);
        service.start();
        var first = service.submit("tenant-fault-succ", "doc-fault-succ-1", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);

        assertThat(faulty.terminalFaultSeen.await(10, TimeUnit.SECONDS)).isTrue();
        // The recording failure is swallowed: job stays RUNNING, worker lives on.
        var second = service.submit("tenant-fault-succ", "doc-fault-succ-2", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        awaitStatus("tenant-fault-succ", second.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(repository.findById("tenant-fault-succ", first.job().jobId()).orElseThrow().status())
                .isEqualTo(IngestJobStatus.RUNNING);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void workerSurvivesMarkFailedFaultAndStillDrainsNextJob() throws Exception {
        FaultyRepository faulty = new FaultyRepository(jdbcClient);
        faulty.markFailedFailOnce.set(true);
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        IngestJobService service = newService(faulty,
                new JobProperties(1, 16, 168, 3600000L), guard, Clock.fixed(T0, ZoneOffset.UTC));
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(new IllegalArgumentException("bad input"));
        service.start();
        var first = service.submit("tenant-fault-fail", "doc-fault-fail-1", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);

        assertThat(faulty.terminalFaultSeen.await(10, TimeUnit.SECONDS)).isTrue();
        Mockito.reset(orchestrator);
        stubSuccess(1, true);
        var second = service.submit("tenant-fault-fail", "doc-fault-fail-2", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        awaitStatus("tenant-fault-fail", second.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(repository.findById("tenant-fault-fail", first.job().jobId()).orElseThrow().status())
                .isEqualTo(IngestJobStatus.RUNNING);
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void mdcRequestIdEqualsJobIdDuringProcessing() throws Exception {
        IngestJobService service = newService();
        List<String> seenRequestIds = new CopyOnWriteArrayList<>();
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    seenRequestIds.add(MDC.get("request_id"));
                    return successOutcome(invocation.getArgument(1), 1, true);
                });
        service.start();
        var submission = service.submit("tenant-mdc", "doc-mdc", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        awaitStatus("tenant-mdc", submission.job().jobId(), IngestJobStatus.SUCCEEDED);
        assertThat(seenRequestIds).containsExactly(submission.job().jobId());
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void startupRecoveryMarksRunningInterruptedAndResumesQueued() throws Exception {
        IngestJobService service = newService();
        String runningId = UUID.randomUUID().toString();
        String queuedId = UUID.randomUUID().toString();
        repository.insert(runningId, "tenant-recovery", "k-running", "hash-r", "doc-running",
                "running.md", "text/markdown", 1L, "{}", "p".getBytes(StandardCharsets.UTF_8), T0);
        repository.markRunning("tenant-recovery", runningId, T0.plusSeconds(1));
        repository.insert(queuedId, "tenant-recovery", "k-queued", "hash-q", "doc-queued",
                "queued.md", "text/markdown", 1L, "{}", "p".getBytes(StandardCharsets.UTF_8), T0);
        stubSuccess(1, true);

        service.start();

        IngestJobRecord recovered = awaitStatus("tenant-recovery", runningId, IngestJobStatus.FAILED);
        assertThat(recovered.errorCode()).isEqualTo("interrupted");
        assertThat(recovered.errorMessage())
                .isEqualTo("Ingest job was interrupted by a service restart; resubmit the document.");
        assertThat(recovered.payload()).isNull();
        awaitStatus("tenant-recovery", queuedId, IngestJobStatus.SUCCEEDED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void startupRecoveryRecordsFailedJobOutcomePerInterruptedJob() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<IngestJobService> provider = Mockito.mock(ObjectProvider.class);
        GatewayMetrics metrics = new GatewayMetrics(registry, provider);
        IngestJobService service = new IngestJobService(
                repository, orchestrator, new IngestConcurrencyGuard(limits(2)),
                new JobProperties(1, 16, 168, 3600000L), Clock.fixed(T0, ZoneOffset.UTC), metrics);
        services.add(service);
        String runningId = UUID.randomUUID().toString();
        repository.insert(runningId, "tenant-recovery", "k-running-metrics", "hash-rm", "doc-running-m",
                "running.md", "text/markdown", 1L, "{}", "p".getBytes(StandardCharsets.UTF_8), T0);
        repository.markRunning("tenant-recovery", runningId, T0.plusSeconds(1));

        service.start();

        IngestJobRecord recovered = awaitStatus("tenant-recovery", runningId, IngestJobStatus.FAILED);
        assertThat(recovered.errorCode()).isEqualTo("interrupted");
        var failed = registry.find("rag.ingest.jobs").tag("outcome", "failed").counter();
        assertThat(failed).isNotNull();
        assertThat(failed.count()).isEqualTo(1.0);
    }

    @SuppressWarnings("unchecked")
    private IngestJobService newServiceWithMetrics(GatewayMetrics metrics) {
        IngestJobService service = new IngestJobService(
                repository, orchestrator, new IngestConcurrencyGuard(limits(2)),
                new JobProperties(1, 16, 168, 3600000L), Clock.fixed(T0, ZoneOffset.UTC), metrics);
        services.add(service);
        return service;
    }

    @Test
    @SuppressWarnings("unchecked")
    void successfulJobRecordsSucceededOutcomeCounter() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<IngestJobService> provider = Mockito.mock(ObjectProvider.class);
        IngestJobService service = newServiceWithMetrics(new GatewayMetrics(registry, provider));
        stubSuccess(1, true);
        service.start();

        IngestJobService.Submission submission = service.submit(
                "tenant-metrics", "doc-ok", "notes.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8), Map.of(), "key-ok");
        awaitStatus("tenant-metrics", submission.job().jobId(), IngestJobStatus.SUCCEEDED);

        var succeeded = registry.find("rag.ingest.jobs").tag("outcome", "succeeded").counter();
        assertThat(succeeded).isNotNull();
        assertThat(succeeded.count()).isEqualTo(1.0);
        assertThat(registry.find("rag.ingest.jobs").tag("outcome", "failed").counter()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedJobRecordsFailedOutcomeCounter() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObjectProvider<IngestJobService> provider = Mockito.mock(ObjectProvider.class);
        IngestJobService service = newServiceWithMetrics(new GatewayMetrics(registry, provider));
        when(orchestrator.ingestWithDocId(
                anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenThrow(new UpstreamServiceException(503, "ai-python", "down"));
        service.start();

        IngestJobService.Submission submission = service.submit(
                "tenant-metrics", "doc-fail", "notes.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8), Map.of(), "key-fail");
        awaitStatus("tenant-metrics", submission.job().jobId(), IngestJobStatus.FAILED);

        var failed = registry.find("rag.ingest.jobs").tag("outcome", "failed").counter();
        assertThat(failed).isNotNull();
        assertThat(failed.count()).isEqualTo(1.0);
        assertThat(registry.find("rag.ingest.jobs").tag("outcome", "succeeded").counter()).isNull();
    }

    @Test
    void cleanupExpiredUsesInjectedClockAndRetention() {
        MutableClock clock = new MutableClock(T0);
        IngestJobService service = newService(new JobProperties(1, 16, 1, 3600000L),
                new IngestConcurrencyGuard(limits(2)), clock);
        insertTerminal("expired", T0.minusSeconds(7200), true);
        insertTerminal("recent", T0.minusSeconds(600), true);
        insertTerminal("failed-expired", T0.minusSeconds(7200), false);
        repository.insert(UUID.randomUUID().toString(), "tenant-cleanup", "queued-old", "hash",
                "doc-queued-old", "q.md", "text/markdown", 1L, "{}", "p".getBytes(StandardCharsets.UTF_8),
                T0.minusSeconds(7200));

        service.cleanupExpired();

        assertThat(repository.findByIdempotencyKey("tenant-cleanup", "expired")).isEmpty();
        assertThat(repository.findByIdempotencyKey("tenant-cleanup", "failed-expired")).isEmpty();
        assertThat(repository.findByIdempotencyKey("tenant-cleanup", "recent")).isPresent();
        assertThat(repository.findByIdempotencyKey("tenant-cleanup", "queued-old")).isPresent();
    }

    private void insertTerminal(String key, Instant finishedAt, boolean succeeded) {
        String id = UUID.randomUUID().toString();
        repository.insert(id, "tenant-cleanup", key, "hash-" + key, "doc-" + key,
                key + ".md", "text/markdown", 1L, "{}", null, finishedAt.minusSeconds(60));
        repository.markRunning("tenant-cleanup", id, finishedAt.minusSeconds(30));
        if (succeeded) {
            repository.markSucceeded("tenant-cleanup", id, 1, true, finishedAt);
        } else {
            repository.markFailed("tenant-cleanup", id, "internal_error", "Ingest failed.", finishedAt);
        }
    }

    @Test
    void malformedStoredMetadataFailsJobWithGenericInternalError() throws Exception {
        IngestJobService service = newService();
        String jobId = UUID.randomUUID().toString();
        repository.insert(jobId, "tenant-badmeta", "k-bad", "hash-bad", "doc-bad",
                "bad.md", "text/markdown", 3L, "not-json-SECRET", "p".getBytes(StandardCharsets.UTF_8), T0);
        stubSuccess(1, true);
        service.start();

        IngestJobRecord failed = awaitStatus("tenant-badmeta", jobId, IngestJobStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("internal_error");
        assertThat(failed.errorMessage()).isEqualTo("Ingest failed.");
        assertThat(failed.errorMessage()).doesNotContain("SECRET");
        assertThat(failed.payload()).isNull();
        Mockito.verifyNoInteractions(orchestrator);
    }

    @Test
    void queuedAndRunningCountsReflectState() throws Exception {
        IngestJobService service = newService(new JobProperties(1, 16, 168, 3600000L),
                new IngestConcurrencyGuard(limits(2)), Clock.fixed(T0, ZoneOffset.UTC));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(orchestrator.ingestWithDocId(anyString(), anyString(), anyString(), anyString(), any(byte[].class), any(), any()))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test latch timeout");
                    }
                    return successOutcome(invocation.getArgument(1), 1, true);
                });
        service.start();
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        service.submit("tenant-counts", "doc-1", "notes.md", "text/markdown", payload, Map.of(), null);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        service.submit("tenant-counts", "doc-2", "notes.md", "text/markdown", payload, Map.of(), null);

        assertThat(service.runningCount()).isEqualTo(1);
        assertThat(service.queuedCount()).isEqualTo(1);
        release.countDown();
    }

    @Test
    void stopTerminatesWorkerThreads() throws Exception {
        // The Spring context also owns a started IngestJobService bean; compare
        // against the worker-thread baseline captured before this manual start.
        long baselineWorkers = countAliveWorkerThreads();
        IngestJobService service = newService();
        stubSuccess(1, true);
        service.start();
        assertThat(countAliveWorkerThreads()).isEqualTo(baselineWorkers + 1);
        var submission = service.submit("tenant-stop", "doc-stop", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        awaitStatus("tenant-stop", submission.job().jobId(), IngestJobStatus.SUCCEEDED);

        service.stop();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (countAliveWorkerThreads() > baselineWorkers && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(countAliveWorkerThreads()).isEqualTo(baselineWorkers);

        // Submitting after stop enqueues but nothing processes it.
        var late = service.submit("tenant-stop", "doc-late", "notes.md", "text/markdown",
                "x".getBytes(StandardCharsets.UTF_8), Map.of(), null);
        assertRemainsQueued("tenant-stop", late.job().jobId(), 500);
    }

    private static long countAliveWorkerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("ingest-job-worker-"))
                .count();
    }

    @Test
    void requestHashIsCanonicalAndSensitiveToAllFields() {
        byte[] payload = "data".getBytes(StandardCharsets.UTF_8);
        Map<String, String> first = new LinkedHashMap<>();
        first.put("b", "2");
        first.put("a", "1");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("a", "1");
        second.put("b", "2");

        String hash = IngestJobService.requestHash("doc", "notes.md", "text/markdown", first, payload);
        assertThat(hash).hasSize(64);
        assertThat(IngestJobService.requestHash("doc", "notes.md", "text/markdown", second, payload)).isEqualTo(hash);
        assertThat(IngestJobService.requestHash(null, "notes.md", "text/markdown", first, payload))
                .isNotEqualTo(hash);
        assertThat(IngestJobService.requestHash("doc", "other.md", "text/markdown", first, payload))
                .isNotEqualTo(hash);
        assertThat(IngestJobService.requestHash("doc", "notes.md", "text/plain", first, payload))
                .isNotEqualTo(hash);
        assertThat(IngestJobService.requestHash("doc", "notes.md", "text/markdown", Map.of("a", "9"), payload))
                .isNotEqualTo(hash);
        assertThat(IngestJobService.requestHash("doc", "notes.md", "text/markdown", first,
                "other".getBytes(StandardCharsets.UTF_8))).isNotEqualTo(hash);
        // Length prefixing prevents field-boundary collisions.
        assertThat(IngestJobService.requestHash("ab", "c.md", "text/markdown", Map.of(), payload))
                .isNotEqualTo(IngestJobService.requestHash("a", "bc.md", "text/markdown", Map.of(), payload));
    }

    @Test
    void sanitizeErrorMessageReplacesControlsAndTruncates() {
        assertThat(IngestJobService.sanitizeErrorMessage("a\nb\rc\u0001d")).isEqualTo("a b c d");
        assertThat(IngestJobService.sanitizeErrorMessage(null)).isEmpty();
        assertThat(IngestJobService.sanitizeErrorMessage("x".repeat(1500))).hasSize(1000);
    }

    @Test
    void sanitizeErrorMessageNeverSplitsSurrogatePairAtTruncationBoundary() {
        String emoji = "\uD83D\uDE00"; // U+1F600, one code point in two UTF-16 units.
        // 999 ASCII + emoji = 1001 UTF-16 units: truncation must drop the
        // dangling high surrogate instead of emitting an unpaired surrogate.
        String truncated = IngestJobService.sanitizeErrorMessage("a".repeat(999) + emoji + "tail");
        assertThat(truncated).hasSize(999);
        assertThat(truncated.chars().allMatch(c -> !Character.isSurrogate((char) c))).isTrue();
        assertThat(truncated.endsWith("a")).isTrue();

        // A pair that fits entirely within 1000 UTF-16 units is preserved intact.
        String fits = IngestJobService.sanitizeErrorMessage("a".repeat(998) + emoji + "tail");
        assertThat(fits).hasSize(1000);
        assertThat(fits.codePoints().anyMatch(cp -> cp == 0x1F600)).isTrue();
        assertThat(fits.endsWith(emoji)).isTrue();
    }

    @Test
    void toResponseMapsStatusStageChunksAndError() {
        Instant created = Instant.parse("2026-06-01T10:00:00Z");
        Instant updated = Instant.parse("2026-06-01T10:01:00Z");
        IngestJobRecord succeeded = new IngestJobRecord(
                UUID.randomUUID().toString(), "tenant-map", "key", "hash", "doc-map", "map.md",
                "text/markdown", 10L, "{}", null, IngestJobStatus.SUCCEEDED, "INDEX", 5, false,
                null, null, created, updated, created, updated);
        V1Dtos.IngestJobResponse ok = IngestJobService.toResponse(succeeded);
        assertThat(ok.status()).isEqualTo("succeeded");
        assertThat(ok.stage()).isEqualTo("index");
        assertThat(ok.chunks()).isEqualTo(5);
        assertThat(ok.created()).isFalse();
        assertThat(ok.error()).isNull();
        assertThat(ok.createdAt()).isEqualTo(created);
        assertThat(ok.updatedAt()).isEqualTo(updated);

        IngestJobRecord failed = new IngestJobRecord(
                UUID.randomUUID().toString(), "tenant-map", null, "hash", "doc-map", "map.md",
                "text/markdown", 10L, "{}", null, IngestJobStatus.FAILED, null, null, null,
                "validation_error", "Bad input.", created, updated, created, updated);
        V1Dtos.IngestJobResponse bad = IngestJobService.toResponse(failed);
        assertThat(bad.status()).isEqualTo("failed");
        assertThat(bad.error()).isNotNull();
        assertThat(bad.error().code()).isEqualTo("validation_error");
        assertThat(bad.error().message()).isEqualTo("Bad input.");
        assertThat(bad.chunks()).isNull();
    }

    @Test
    void jobPropertiesDefaultsAndValidation() {
        JobProperties defaults = new JobProperties();
        assertThat(defaults.workers()).isEqualTo(1);
        assertThat(defaults.queueCapacity()).isEqualTo(16);
        assertThat(defaults.retentionHours()).isEqualTo(168);
        assertThat(defaults.cleanupIntervalMs()).isEqualTo(3600000L);

        assertThatThrownBy(() -> new JobProperties(0, 16, 168, 3600000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobProperties(9, 16, 168, 3600000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobProperties(1, 0, 168, 3600000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobProperties(1, 1001, 168, 3600000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobProperties(1, 16, 0, 3600000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JobProperties(1, 16, 168, 999L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
