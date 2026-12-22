package com.ragv2.gateway.service;

import com.ragv2.gateway.config.JobProperties;
import com.ragv2.gateway.model.IngestJobRecord;
import com.ragv2.gateway.model.IngestJobStatus;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.model.V1Dtos;
import com.ragv2.gateway.repository.IngestJobRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

@Service
public class IngestJobService {
    private static final Logger LOG = LoggerFactory.getLogger(IngestJobService.class);
    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern DOC_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Set<String> STAGES = Set.of("parse", "chunk", "embed", "index");
    private static final String INTERRUPTED_MESSAGE =
            "Ingest job was interrupted by a service restart; resubmit the document.";

    private final IngestJobRepository repository;
    private final RagOrchestrator orchestrator;
    private final IngestConcurrencyGuard guard;
    private final JobProperties properties;
    private final Clock clock;
    private final GatewayMetrics metrics;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition queuedSignal = lock.newCondition();
    private final List<Thread> workers = new ArrayList<>();
    private volatile boolean running;

    @Autowired
    public IngestJobService(
            IngestJobRepository repository,
            RagOrchestrator orchestrator,
            IngestConcurrencyGuard guard,
            JobProperties properties,
            Clock clock,
            GatewayMetrics metrics
    ) {
        this.repository = repository;
        this.orchestrator = orchestrator;
        this.guard = guard;
        this.properties = properties;
        this.clock = clock;
        this.metrics = metrics;
    }

    public IngestJobService(
            IngestJobRepository repository,
            RagOrchestrator orchestrator,
            IngestConcurrencyGuard guard,
            JobProperties properties,
            Clock clock
    ) {
        this(repository, orchestrator, guard, properties, clock, null);
    }

    public record Submission(V1Dtos.IngestJobResponse job, boolean replayed) {
    }

    public Submission submit(
            String tenantId,
            String requestedDocId,
            String filename,
            String contentType,
            byte[] bytes,
            Map<String, String> metadata,
            String idempotencyKey
    ) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("Tenant id must not be blank.");
        }
        if (idempotencyKey != null && !IDEMPOTENCY_KEY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IllegalArgumentException("Invalid Idempotency-Key header.");
        }
        Map<String, String> effectiveMetadata = metadata == null ? Map.of() : metadata;
        lock.lock();
        try {
            String hash = requestHash(requestedDocId, filename, contentType, effectiveMetadata, bytes);
            if (idempotencyKey != null) {
                Optional<IngestJobRecord> existing = repository.findByIdempotencyKey(tenantId, idempotencyKey);
                if (existing.isPresent()) {
                    if (hash.equals(existing.get().requestHash())) {
                        return new Submission(toResponse(existing.get()), true);
                    }
                    throw idempotencyConflict();
                }
            }
            if (repository.countQueued() >= properties.queueCapacity()) {
                throw new ApiProblemException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "service_unavailable",
                        "Async ingest queue is full. Try again later.",
                        Map.of("Retry-After", "5"));
            }
            String docId = resolveDocId(requestedDocId);
            String jobId = UUID.randomUUID().toString();
            String metadataJson = MetadataJson.write(effectiveMetadata);
            String storedFilename = filename == null ? "unnamed.txt" : filename;
            long sizeBytes = bytes == null ? 0L : bytes.length;
            try {
                repository.insert(
                        jobId, tenantId, idempotencyKey, hash, docId, storedFilename, contentType,
                        sizeBytes, metadataJson, bytes, clock.instant());
            } catch (DuplicateKeyException ex) {
                if (idempotencyKey == null) {
                    throw ex;
                }
                Optional<IngestJobRecord> existing = repository.findByIdempotencyKey(tenantId, idempotencyKey);
                if (existing.isEmpty()) {
                    throw ex;
                }
                if (hash.equals(existing.get().requestHash())) {
                    return new Submission(toResponse(existing.get()), true);
                }
                throw idempotencyConflict();
            }
            queuedSignal.signalAll();
            IngestJobRecord inserted = repository.findById(tenantId, jobId)
                    .orElseThrow(() -> new IllegalStateException("Ingest job disappeared after insert."));
            return new Submission(toResponse(inserted), false);
        } finally {
            lock.unlock();
        }
    }

    public V1Dtos.IngestJobResponse get(String tenantId, String jobId) {
        return repository.findById(tenantId, jobId)
                .map(IngestJobService::toResponse)
                .orElseThrow(() -> new ApiProblemException(
                        HttpStatus.NOT_FOUND, "not_found", "Ingest job not found."));
    }

    public int queuedCount() {
        return repository.countQueued();
    }

    public int runningCount() {
        return repository.countByStatus(IngestJobStatus.RUNNING);
    }

    @Scheduled(fixedDelayString = "${rag.jobs.cleanup-interval-ms:3600000}")
    public void cleanupExpired() {
        Instant cutoff = clock.instant().minus(Duration.ofHours(properties.retentionHours()));
        int deleted = repository.deleteExpiredTerminal(cutoff);
        if (deleted > 0) {
            LOG.debug("Deleted {} expired ingest jobs.", deleted);
        }
    }

    @PostConstruct
    public void start() {
        synchronized (workers) {
            if (running) {
                return;
            }
            int interrupted = repository.markRunningInterrupted(
                    "interrupted", INTERRUPTED_MESSAGE, clock.instant());
            if (metrics != null) {
                for (int i = 0; i < interrupted; i++) {
                    metrics.recordJobOutcome("failed");
                }
            }
            running = true;
            for (int i = 1; i <= properties.workers(); i++) {
                Thread worker = new Thread(this::workerLoop, "ingest-job-worker-" + i);
                worker.setDaemon(true);
                workers.add(worker);
                worker.start();
            }
        }
        lock.lock();
        try {
            queuedSignal.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @PreDestroy
    public void stop() {
        List<Thread> toJoin;
        synchronized (workers) {
            if (!running && workers.isEmpty()) {
                return;
            }
            running = false;
            toJoin = new ArrayList<>(workers);
            workers.clear();
        }
        lock.lock();
        try {
            queuedSignal.signalAll();
        } finally {
            lock.unlock();
        }
        for (Thread worker : toJoin) {
            worker.interrupt();
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        for (Thread worker : toJoin) {
            long remainingMs = remainingMilliseconds(deadline);
            if (remainingMs <= 0) {
                break;
            }
            try {
                worker.join(remainingMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static long remainingMilliseconds(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            return 0;
        }
        return Math.max(1L, remaining / 1_000_000L);
    }

    private void workerLoop() {
        while (running) {
            boolean permitOwned = false;
            try {
                lock.lock();
                try {
                    while (running && repository.countQueued() == 0) {
                        try {
                            queuedSignal.await();
                        } catch (InterruptedException ex) {
                            if (!running) {
                                return;
                            }
                        }
                    }
                    if (!running) {
                        return;
                    }
                } finally {
                    lock.unlock();
                }

                guard.acquire();
                permitOwned = true;

                IngestJobRecord claimed = tryClaim();
                if (claimed == null) {
                    continue;
                }
                process(claimed);
            } catch (InterruptedException ex) {
                if (!running) {
                    return;
                }
            } catch (RuntimeException ex) {
                // Repository/claim/processing failures must never kill the worker
                // or leak the permit (released in finally below). Log class only.
                LOG.warn("Ingest job worker iteration failed ({}).", ex.getClass().getSimpleName());
                if (!running) {
                    return;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    if (!running) {
                        return;
                    }
                }
            } finally {
                if (permitOwned) {
                    guard.release();
                }
            }
        }
    }

    private IngestJobRecord tryClaim() {
        lock.lock();
        try {
            Optional<IngestJobRecord> oldest = repository.findOldestQueued();
            if (oldest.isEmpty()) {
                return null;
            }
            IngestJobRecord candidate = oldest.get();
            if (!repository.markRunning(candidate.tenantId(), candidate.jobId(), clock.instant())) {
                return null;
            }
            return candidate;
        } finally {
            lock.unlock();
        }
    }

    private void process(IngestJobRecord record) {
        String previousRequestId = MDC.get("request_id");
        MDC.put("request_id", record.jobId());
        try {
            Map<String, String> metadata;
            try {
                metadata = MetadataJson.read(record.metadataJson());
            } catch (RuntimeException ex) {
                LOG.warn("Ingest job {} tenant {} has malformed stored metadata ({}).",
                        record.jobId(), record.tenantId(), ex.getClass().getSimpleName());
                recordFailed(record, "internal_error", "Ingest failed.");
                return;
            }

            byte[] payload = record.payload();
            try {
                RagOrchestrator.IngestOutcome outcome = orchestrator.ingestWithDocId(
                        record.tenantId(),
                        record.docId(),
                        record.filename(),
                        record.contentType(),
                        payload,
                        metadata,
                        stage -> updateStageSafely(record.tenantId(), record.jobId(), stage));
                recordSucceeded(record, outcome);
            } catch (RuntimeException ex) {
                MappedError mapped = mapError(ex);
                if (ex instanceof UpstreamServiceException upstream) {
                    // Never log upstream detail: it may carry provider bodies,
                    // keys, or internal URLs from transport exceptions.
                    LOG.warn("Ingest job {} tenant {} failed with {} (upstream status {}, {}).",
                            record.jobId(), record.tenantId(), mapped.code(),
                            upstream.getStatusCode(), ex.getClass().getSimpleName());
                } else if (ex instanceof PayloadTooLargeException
                        || ex instanceof IllegalArgumentException) {
                    LOG.warn("Ingest job {} tenant {} failed with {}: {}",
                            record.jobId(), record.tenantId(), mapped.code(), mapped.message());
                } else {
                    LOG.error("Ingest job {} tenant {} failed unexpectedly ({}).",
                            record.jobId(), record.tenantId(), ex.getClass().getName());
                }
                recordFailed(record, mapped.code(), mapped.message());
            }
        } finally {
            if (previousRequestId == null) {
                MDC.remove("request_id");
            } else {
                MDC.put("request_id", previousRequestId);
            }
            // The shared permit is released by the worker loop's finally block.
        }
    }

    private void recordSucceeded(IngestJobRecord record, RagOrchestrator.IngestOutcome outcome) {
        try {
            repository.markSucceeded(
                    record.tenantId(), record.jobId(),
                    outcome.response().document().chunkCount(),
                    outcome.created(),
                    clock.instant());
            if (metrics != null) {
                metrics.recordJobOutcome("succeeded");
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to record success for ingest job {} tenant {} ({}).",
                    record.jobId(), record.tenantId(), ex.getClass().getSimpleName());
        }
    }

    private void recordFailed(IngestJobRecord record, String errorCode, String errorMessage) {
        try {
            repository.markFailed(record.tenantId(), record.jobId(), errorCode, errorMessage, clock.instant());
            if (metrics != null) {
                metrics.recordJobOutcome("failed");
            }
        } catch (RuntimeException ex) {
            LOG.warn("Failed to record failure for ingest job {} tenant {} ({}).",
                    record.jobId(), record.tenantId(), ex.getClass().getSimpleName());
        }
    }

    public void updateStageSafely(String tenantId, String jobId, String stage) {
        try {
            if (stage == null || !STAGES.contains(stage)) {
                LOG.warn("Ignoring unknown ingest stage for job {} tenant {}.", jobId, tenantId);
                return;
            }
            repository.updateStage(tenantId, jobId, stage.toUpperCase(Locale.ROOT), clock.instant());
        } catch (RuntimeException ex) {
            LOG.warn("Failed to update stage for ingest job {} tenant {} ({}).",
                    jobId, tenantId, ex.getClass().getSimpleName());
        }
    }

    record MappedError(String code, String message) {
    }

    static MappedError mapError(RuntimeException ex) {
        if (ex instanceof UpstreamServiceException upstream) {
            // Fixed safe messages only: upstream detail can contain provider
            // bodies, API keys, or internal URLs and must never be persisted
            // or returned (same policy as synchronous /v1 responses).
            if (upstream.getStatusCode() == 415) {
                return new MappedError("unsupported_media_type", "Unsupported file type.");
            }
            if (upstream.getStatusCode() == 422) {
                return new MappedError("unprocessable_entity", "The document could not be parsed.");
            }
            if (upstream.getStatusCode() == 501) {
                return new MappedError(
                        "unprocessable_entity",
                        "Image ingestion is not supported in demo mode; configure a vision-capable provider.");
            }
            if (upstream.getStatusCode() == 429 || upstream.getStatusCode() == 503) {
                return new MappedError("service_unavailable", "Upstream service is temporarily unavailable.");
            }
            if (upstream.getStatusCode() == 409) {
                return new MappedError("conflict", "Embedding dimension mismatch.");
            }
            return new MappedError("upstream_unavailable", "Upstream service returned an error.");
        }
        if (ex instanceof PayloadTooLargeException) {
            String message = sanitizeErrorMessage(ex.getMessage());
            return new MappedError("payload_too_large", message.isBlank() ? "Payload too large." : message);
        }
        if (ex instanceof IllegalArgumentException) {
            String message = sanitizeErrorMessage(ex.getMessage());
            return new MappedError("validation_error", message.isBlank() ? "Invalid ingest request." : message);
        }
        return new MappedError("internal_error", "Ingest failed.");
    }

    public static String sanitizeErrorMessage(String message) {
        if (message == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(message.length(), 1000));
        int limit = Math.min(message.length(), 1000);
        for (int i = 0; i < limit; i++) {
            char c = message.charAt(i);
            out.append(Character.isISOControl(c) ? ' ' : c);
        }
        // Truncation must not split a surrogate pair: drop a dangling
        // high surrogate at the boundary.
        if (!out.isEmpty() && Character.isHighSurrogate(out.charAt(out.length() - 1))) {
            out.deleteCharAt(out.length() - 1);
        }
        return out.toString();
    }

    public static String requestHash(
            String requestedDocId,
            String filename,
            String contentType,
            Map<String, String> metadata,
            byte[] bytes
    ) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable.", ex);
        }
        writeField(digest, requestedDocId == null ? "" : requestedDocId);
        writeField(digest, filename);
        writeField(digest, contentType);
        Map<String, String> sorted = metadata == null ? Map.of() : new TreeMap<>(metadata);
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            writeField(digest, entry.getKey());
            writeField(digest, entry.getValue());
        }
        byte[] payload = bytes == null ? new byte[0] : bytes;
        writeLength(digest, payload.length);
        digest.update(payload);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void writeField(MessageDigest digest, String value) {
        byte[] encoded = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
        writeLength(digest, encoded.length);
        digest.update(encoded);
    }

    private static void writeLength(MessageDigest digest, int length) {
        digest.update((byte) (length >>> 24));
        digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8));
        digest.update((byte) length);
    }

    private static String resolveDocId(String requestedDocId) {
        if (requestedDocId == null) {
            return UUID.randomUUID().toString();
        }
        if (".".equals(requestedDocId) || "..".equals(requestedDocId)
                || !DOC_ID_PATTERN.matcher(requestedDocId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid document id. Use 1-64 characters from A-Z, a-z, 0-9, '.', '_' or '-'.");
        }
        return requestedDocId;
    }

    private static ApiProblemException idempotencyConflict() {
        return new ApiProblemException(
                HttpStatus.CONFLICT,
                "idempotency_conflict",
                "Idempotency-Key was already used with a different request.");
    }

    public static V1Dtos.IngestJobResponse toResponse(IngestJobRecord record) {
        V1Dtos.IngestJobError error = null;
        if (record.status() == IngestJobStatus.FAILED
                && (record.errorCode() != null || record.errorMessage() != null)) {
            error = new V1Dtos.IngestJobError(record.errorCode(), record.errorMessage());
        }
        return new V1Dtos.IngestJobResponse(
                record.jobId(),
                record.status().apiValue(),
                record.stage() == null ? null : record.stage().toLowerCase(Locale.ROOT),
                record.docId(),
                record.filename(),
                record.created(),
                record.chunkCount(),
                error,
                record.createdAt(),
                record.updatedAt());
    }
}
