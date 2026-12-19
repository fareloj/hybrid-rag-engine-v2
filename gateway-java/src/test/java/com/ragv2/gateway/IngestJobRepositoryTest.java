package com.ragv2.gateway;

import com.ragv2.gateway.model.IngestJobRecord;
import com.ragv2.gateway.model.IngestJobStatus;
import com.ragv2.gateway.repository.IngestJobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ingest_jobs_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class IngestJobRepositoryTest {

    @Autowired
    private IngestJobRepository repository;

    private static String jobId(int suffix) {
        return String.format("00000000-0000-0000-0000-%012d", suffix);
    }

    private void insert(String jobId, String tenantId, String key, String docId, byte[] payload, Instant now) {
        repository.insert(
                jobId, tenantId, key, "hash-" + jobId, docId, "notes.md", "text/markdown",
                payload == null ? 0L : payload.length, "{}", payload, now
        );
    }

    private void insertQueuedAt(String jobId, String tenantId, Instant createdAt) {
        insert(jobId, tenantId, null, "doc-" + jobId, "old".getBytes(StandardCharsets.UTF_8), createdAt);
    }

    @Test
    void statusApiValueIsLowercase() {
        assertThat(IngestJobStatus.QUEUED.apiValue()).isEqualTo("queued");
        assertThat(IngestJobStatus.RUNNING.apiValue()).isEqualTo("running");
        assertThat(IngestJobStatus.SUCCEEDED.apiValue()).isEqualTo("succeeded");
        assertThat(IngestJobStatus.FAILED.apiValue()).isEqualTo("failed");
    }

    @Test
    void insertAndFindByTenantJobAndIdempotencyKey() {
        Instant now = Instant.parse("2026-06-01T10:00:00Z");
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        insert(jobId(1), "tenant-a", "key-1", "doc-1", payload, now);

        IngestJobRecord byId = repository.findById("tenant-a", jobId(1)).orElseThrow();
        assertThat(byId.tenantId()).isEqualTo("tenant-a");
        assertThat(byId.idempotencyKey()).isEqualTo("key-1");
        assertThat(byId.requestHash()).isEqualTo("hash-" + jobId(1));
        assertThat(byId.docId()).isEqualTo("doc-1");
        assertThat(byId.filename()).isEqualTo("notes.md");
        assertThat(byId.contentType()).isEqualTo("text/markdown");
        assertThat(byId.sizeBytes()).isEqualTo(5L);
        assertThat(byId.metadataJson()).isEqualTo("{}");
        assertThat(byId.payload()).isEqualTo(payload);
        assertThat(byId.status()).isEqualTo(IngestJobStatus.QUEUED);
        assertThat(byId.stage()).isNull();
        assertThat(byId.chunkCount()).isNull();
        assertThat(byId.created()).isNull();
        assertThat(byId.errorCode()).isNull();
        assertThat(byId.errorMessage()).isNull();
        assertThat(byId.createdAt()).isEqualTo(now);
        assertThat(byId.updatedAt()).isEqualTo(now);
        assertThat(byId.startedAt()).isNull();
        assertThat(byId.finishedAt()).isNull();

        assertThat(repository.findById("tenant-b", jobId(1))).isEmpty();
        assertThat(repository.findById("tenant-a", jobId(999))).isEmpty();
        assertThat(repository.findByIdempotencyKey("tenant-a", "key-1").orElseThrow().jobId())
                .isEqualTo(byId.jobId());
        assertThat(repository.findByIdempotencyKey("tenant-b", "key-1")).isEmpty();
        assertThat(repository.findByIdempotencyKey("tenant-a", "missing")).isEmpty();
    }

    @Test
    void uniqueConstraintScopesKeyToTenantAndAllowsMultipleNullKeys() {
        Instant now = Instant.parse("2026-06-01T10:05:00Z");
        insert(jobId(10), "tenant-u", "shared-key", "same-doc", null, now);
        // Same key and same doc_id in another tenant is allowed.
        insert(jobId(11), "tenant-v", "shared-key", "same-doc", null, now);
        // Multiple NULL keys in the same tenant are allowed.
        insert(jobId(12), "tenant-u", null, "doc-null-1", null, now);
        insert(jobId(13), "tenant-u", null, "doc-null-2", null, now);

        assertThat(repository.findByIdempotencyKey("tenant-u", "shared-key").orElseThrow().jobId())
                .isEqualTo(jobId(10));
        assertThat(repository.findByIdempotencyKey("tenant-v", "shared-key").orElseThrow().jobId())
                .isEqualTo(jobId(11));

        assertThatThrownBy(() -> insert(jobId(14), "tenant-u", "shared-key", "other-doc", null, now))
                .isInstanceOf(DataIntegrityViolationException.class);
        // The rejected insert left no row behind.
        assertThat(repository.findById("tenant-u", jobId(14))).isEmpty();
    }

    @Test
    void findOldestQueuedIncludesPayloadAndBreaksTiesByJobId() {
        Instant created = Instant.parse("2020-01-01T00:00:00Z");
        // Insert the larger job_id first so insertion order cannot win the tie-break.
        insertQueuedAt(jobId(22), "tenant-oldest", created);
        insertQueuedAt(jobId(21), "tenant-oldest", created);
        insertQueuedAt(jobId(20), "tenant-oldest", created.plusSeconds(60));

        IngestJobRecord oldest = repository.findOldestQueued().orElseThrow();
        assertThat(oldest.jobId()).isEqualTo(jobId(21));
        assertThat(oldest.createdAt()).isEqualTo(created);
        assertThat(oldest.payload()).isEqualTo("old".getBytes(StandardCharsets.UTF_8));
        assertThat(oldest.status()).isEqualTo(IngestJobStatus.QUEUED);

        // Claiming it moves the next-oldest to the front.
        assertThat(repository.markRunning("tenant-oldest", jobId(21), created.plusSeconds(1))).isTrue();
        assertThat(repository.findOldestQueued().orElseThrow().jobId()).isEqualTo(jobId(22));
        repository.markRunning("tenant-oldest", jobId(22), created.plusSeconds(2));
        repository.markRunning("tenant-oldest", jobId(20), created.plusSeconds(3));
    }

    @Test
    void markRunningIsConditionalOnQueuedAndUpdateStageApplies() {
        Instant now = Instant.parse("2026-06-01T11:00:00Z");
        insert(jobId(30), "tenant-stage", null, "doc-stage", "x".getBytes(StandardCharsets.UTF_8), now);

        assertThat(repository.markRunning("tenant-stage", jobId(30), now.plusSeconds(5))).isTrue();
        // Second claim and wrong-tenant claim do not transition.
        assertThat(repository.markRunning("tenant-stage", jobId(30), now.plusSeconds(6))).isFalse();
        assertThat(repository.markRunning("other-tenant", jobId(30), now.plusSeconds(6))).isFalse();

        IngestJobRecord running = repository.findById("tenant-stage", jobId(30)).orElseThrow();
        assertThat(running.status()).isEqualTo(IngestJobStatus.RUNNING);
        assertThat(running.startedAt()).isEqualTo(now.plusSeconds(5));

        repository.updateStage("tenant-stage", jobId(30), "PARSE", now.plusSeconds(7));
        IngestJobRecord staged = repository.findById("tenant-stage", jobId(30)).orElseThrow();
        assertThat(staged.stage()).isEqualTo("PARSE");
        assertThat(staged.updatedAt()).isEqualTo(now.plusSeconds(7));

        repository.updateStage("tenant-stage", jobId(30), "INDEX", now.plusSeconds(8));
        assertThat(repository.findById("tenant-stage", jobId(30)).orElseThrow().stage()).isEqualTo("INDEX");
    }

    @Test
    void markSucceededClearsPayloadStageAndErrors() {
        Instant now = Instant.parse("2026-06-01T12:00:00Z");
        insert(jobId(40), "tenant-ok", "key-ok", "doc-ok", "data".getBytes(StandardCharsets.UTF_8), now);
        repository.markRunning("tenant-ok", jobId(40), now.plusSeconds(1));
        repository.updateStage("tenant-ok", jobId(40), "EMBED", now.plusSeconds(2));

        repository.markSucceeded("tenant-ok", jobId(40), 7, true, now.plusSeconds(3));
        IngestJobRecord done = repository.findById("tenant-ok", jobId(40)).orElseThrow();
        assertThat(done.status()).isEqualTo(IngestJobStatus.SUCCEEDED);
        assertThat(done.payload()).isNull();
        assertThat(done.stage()).isNull();
        assertThat(done.errorCode()).isNull();
        assertThat(done.errorMessage()).isNull();
        assertThat(done.chunkCount()).isEqualTo(7);
        assertThat(done.created()).isTrue();
        assertThat(done.finishedAt()).isEqualTo(now.plusSeconds(3));
        assertThat(done.updatedAt()).isEqualTo(now.plusSeconds(3));
        assertThat(done.startedAt()).isEqualTo(now.plusSeconds(1));
        // Identity/payload metadata survive the terminal transition.
        assertThat(done.docId()).isEqualTo("doc-ok");
        assertThat(done.idempotencyKey()).isEqualTo("key-ok");
    }

    @Test
    void markFailedClearsPayloadAndStageAndRecordsError() {
        Instant now = Instant.parse("2026-06-01T13:00:00Z");
        insert(jobId(41), "tenant-fail", null, "doc-fail", "data".getBytes(StandardCharsets.UTF_8), now);
        repository.markRunning("tenant-fail", jobId(41), now.plusSeconds(1));
        repository.updateStage("tenant-fail", jobId(41), "CHUNK", now.plusSeconds(2));

        repository.markFailed("tenant-fail", jobId(41), "validation_error", "Broken input.", now.plusSeconds(3));
        IngestJobRecord failed = repository.findById("tenant-fail", jobId(41)).orElseThrow();
        assertThat(failed.status()).isEqualTo(IngestJobStatus.FAILED);
        assertThat(failed.payload()).isNull();
        assertThat(failed.stage()).isNull();
        assertThat(failed.errorCode()).isEqualTo("validation_error");
        assertThat(failed.errorMessage()).isEqualTo("Broken input.");
        assertThat(failed.finishedAt()).isEqualTo(now.plusSeconds(3));
        assertThat(failed.updatedAt()).isEqualTo(now.plusSeconds(3));
        assertThat(failed.chunkCount()).isNull();
        assertThat(failed.created()).isNull();
    }

    @Test
    void countsReflectQueuedAndStatusBuckets() {
        Instant now = Instant.parse("2026-06-01T14:00:00Z");
        int queuedBefore = repository.countQueued();
        int succeededBefore = repository.countByStatus(IngestJobStatus.SUCCEEDED);

        insert(jobId(50), "tenant-count", null, "doc-c1", null, now);
        insert(jobId(51), "tenant-count", null, "doc-c2", null, now);
        assertThat(repository.countQueued()).isEqualTo(queuedBefore + 2);
        assertThat(repository.countByStatus(IngestJobStatus.QUEUED)).isEqualTo(repository.countQueued());

        repository.markRunning("tenant-count", jobId(50), now.plusSeconds(1));
        repository.markSucceeded("tenant-count", jobId(50), 1, false, now.plusSeconds(2));
        assertThat(repository.countQueued()).isEqualTo(queuedBefore + 1);
        assertThat(repository.countByStatus(IngestJobStatus.SUCCEEDED)).isEqualTo(succeededBefore + 1);
        assertThat(repository.countByStatus(IngestJobStatus.RUNNING)).isGreaterThanOrEqualTo(0);

        repository.markRunning("tenant-count", jobId(51), now.plusSeconds(3));
        assertThat(repository.countByStatus(IngestJobStatus.RUNNING)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void markRunningInterruptedOnlyTouchesRunningRows() {
        Instant now = Instant.parse("2026-06-01T15:00:00Z");
        insert(jobId(60), "tenant-rec", null, "doc-run", "p".getBytes(StandardCharsets.UTF_8), now);
        insert(jobId(61), "tenant-rec", null, "doc-queued", "p".getBytes(StandardCharsets.UTF_8), now);
        insert(jobId(62), "tenant-rec", null, "doc-done", "p".getBytes(StandardCharsets.UTF_8), now);
        repository.markRunning("tenant-rec", jobId(60), now.plusSeconds(1));
        repository.markRunning("tenant-rec", jobId(62), now.plusSeconds(1));
        repository.markSucceeded("tenant-rec", jobId(62), 2, true, now.plusSeconds(2));

        int runningBefore = repository.countByStatus(IngestJobStatus.RUNNING);
        int interrupted = repository.markRunningInterrupted(
                "interrupted",
                "Ingest job was interrupted by a service restart; resubmit the document.",
                now.plusSeconds(10)
        );
        assertThat(interrupted).isEqualTo(runningBefore);
        assertThat(repository.countByStatus(IngestJobStatus.RUNNING)).isZero();

        IngestJobRecord recovered = repository.findById("tenant-rec", jobId(60)).orElseThrow();
        assertThat(recovered.status()).isEqualTo(IngestJobStatus.FAILED);
        assertThat(recovered.errorCode()).isEqualTo("interrupted");
        assertThat(recovered.payload()).isNull();
        assertThat(recovered.stage()).isNull();
        assertThat(recovered.finishedAt()).isEqualTo(now.plusSeconds(10));
        assertThat(recovered.updatedAt()).isEqualTo(now.plusSeconds(10));

        // QUEUED and terminal rows are untouched.
        assertThat(repository.findById("tenant-rec", jobId(61)).orElseThrow().status())
                .isEqualTo(IngestJobStatus.QUEUED);
        assertThat(repository.findById("tenant-rec", jobId(61)).orElseThrow().payload()).isNotNull();
        assertThat(repository.findById("tenant-rec", jobId(62)).orElseThrow().status())
                .isEqualTo(IngestJobStatus.SUCCEEDED);
    }

    @Test
    void deleteExpiredTerminalDeletesOnlyExpiredTerminalRows() {
        Instant now = Instant.parse("2026-06-01T16:00:00Z");
        Instant cutoff = now.minusSeconds(3600);
        // The expiry sweep is global; clear rows expired relative to this cutoff
        // left by earlier tests so the deleted count below is exact.
        repository.deleteExpiredTerminal(cutoff);
        // Expired succeeded + failed (finished before cutoff) -> deleted.
        insert(jobId(70), "tenant-exp", "expired-ok", "doc-exp-ok", null, now.minusSeconds(7200));
        repository.markRunning("tenant-exp", jobId(70), now.minusSeconds(7190));
        repository.markSucceeded("tenant-exp", jobId(70), 1, true, cutoff.minusSeconds(1));
        insert(jobId(71), "tenant-exp", "expired-fail", "doc-exp-fail", null, now.minusSeconds(7200));
        repository.markRunning("tenant-exp", jobId(71), now.minusSeconds(7190));
        repository.markFailed("tenant-exp", jobId(71), "internal_error", "Ingest failed.", cutoff.minusSeconds(2));
        // Recent succeeded (finished after cutoff) -> kept.
        insert(jobId(72), "tenant-exp", "recent-ok", "doc-recent", null, now.minusSeconds(7200));
        repository.markRunning("tenant-exp", jobId(72), now.minusSeconds(7190));
        repository.markSucceeded("tenant-exp", jobId(72), 1, true, cutoff.plusSeconds(1));
        // Terminal exactly at cutoff -> kept (strict <).
        insert(jobId(73), "tenant-exp", "edge-ok", "doc-edge", null, now.minusSeconds(7200));
        repository.markRunning("tenant-exp", jobId(73), now.minusSeconds(7190));
        repository.markSucceeded("tenant-exp", jobId(73), 1, true, cutoff);
        // QUEUED with old created_at -> kept; RUNNING with old started_at -> kept.
        insert(jobId(74), "tenant-exp", "old-queued", "doc-queued", "p".getBytes(StandardCharsets.UTF_8), now.minusSeconds(7200));
        insert(jobId(75), "tenant-exp", "old-running", "doc-running", "p".getBytes(StandardCharsets.UTF_8), now.minusSeconds(7200));
        repository.markRunning("tenant-exp", jobId(75), now.minusSeconds(7190));

        int deleted = repository.deleteExpiredTerminal(cutoff);
        assertThat(deleted).isEqualTo(2);
        assertThat(repository.findById("tenant-exp", jobId(70))).isEmpty();
        assertThat(repository.findById("tenant-exp", jobId(71))).isEmpty();
        assertThat(repository.findByIdempotencyKey("tenant-exp", "expired-ok")).isEmpty();
        assertThat(repository.findById("tenant-exp", jobId(72))).isPresent();
        assertThat(repository.findById("tenant-exp", jobId(73))).isPresent();
        assertThat(repository.findById("tenant-exp", jobId(74)).orElseThrow().status())
                .isEqualTo(IngestJobStatus.QUEUED);
        assertThat(repository.findById("tenant-exp", jobId(75)).orElseThrow().status())
                .isEqualTo(IngestJobStatus.RUNNING);

        // A second pass deletes nothing new.
        assertThat(repository.deleteExpiredTerminal(cutoff)).isZero();

        // Leave no RUNNING rows behind for other tests.
        repository.markRunningInterrupted("interrupted", "test cleanup", now);
        assertThat(repository.findById("tenant-exp", jobId(74))).isPresent();
    }

    @Test
    void generatedUuidJobIdsFitSchema() {
        String id = UUID.randomUUID().toString();
        assertThat(id).hasSize(36);
        insert(id, "tenant-uuid", null, "doc-uuid", null, Instant.parse("2026-06-01T17:00:00Z"));
        assertThat(repository.findById("tenant-uuid", id)).isPresent();
    }
}
