# Front 3C — Asynchronous Ingest Jobs and Idempotency Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a persistent H2-backed asynchronous ingest job queue with polling, stage progress, restart recovery, retention cleanup, and `Idempotency-Key` replay/conflict semantics while preserving synchronous ingest and shared ingest concurrency limits.

**Architecture:** `V4__ingest_jobs.sql` stores job rows and payload BLOBs; `IngestJobService` uses a lock/condition + fixed worker threads that acquire a fair shared ingest permit first, then claim the oldest QUEUED row (marking RUNNING), run `RagOrchestrator` with a stage listener, and clear payloads on terminal states; controllers expose `POST /v1/ingest/jobs` and `GET /v1/ingest/jobs/{job_id}` tenant-scoped.

**Tech Stack:** Spring Boot/JdbcClient/H2/Flyway, Java concurrency (ReentrantLock/Condition/Semaphore), MockMvc/Mockito, Axum unaffected.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (section 6 and 10)

## Global Constraints

- English content/docs; preserve sync `/v1/ingest` (201/200, busy 503) and legacy `/api`; tenant isolation + RBAC from 3A apply to jobs and idempotency keys.
- Inputs (idempotency key, job id, payloads) validated before enqueue; no raw keys/secrets logged; single gateway instance assumption documented.
- TDD; local commits only; no real `.env` access; no new external services/brokers.
- Cross-model workflow: coordinator owns dispatch; implementers/reviewers must not dispatch subagents; every agent runs Muse Ember 1.1 or DeepSeek V4.1 Flash 1214 at max effort; DeepSeek-authored work reviewed by Ember and Ember-authored work by DeepSeek per `AGENTS.md`.

## Review Focus

- Idempotency replay with auto-generated doc_id returns original job/doc; same key different payload (including metadata/doc_id/filename/content-type/file bytes) returns 409; concurrent duplicate submissions never create two jobs; failed/terminal jobs remain replayable until retention cleanup.
- Queue capacity counts only QUEUED jobs; 503 when full leaves no orphan row/payload; workers respect shared `RAG_MAX_CONCURRENT_INGESTS` with sync requests and release permits/stages on every error path; interruption/restart marks RUNNING failed and resumes QUEUED.
- Terminal transitions always clear payload; errors are sanitized/truncated, never leak raw exception/internal details for unexpected errors; cleanup deletes only expired terminal jobs.
- JSON body limit and auth policy apply to new paths; GET job hides other tenant jobs as 404 and rejects malformed job IDs with 400.

---

### Task 1: Flyway V4 ingest_jobs table and repository

**Files:**
- Create: `gateway-java/src/main/resources/db/migration/V4__ingest_jobs.sql`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/model/IngestJobStatus.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/model/IngestJobRecord.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/repository/IngestJobRepository.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/IngestJobRepositoryTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/FlywayMigrationTest.java` (V4 applies on fresh + legacy DB)

**Interfaces:**
- `enum IngestJobStatus { QUEUED, RUNNING, SUCCEEDED, FAILED }` with `apiValue()` lowercase.
- `record IngestJobRecord(String jobId, String tenantId, String idempotencyKey, String requestHash, String docId, String filename, String contentType, long sizeBytes, String metadataJson, byte[] payload, IngestJobStatus status, String stage, Integer chunkCount, Boolean created, String errorCode, String errorMessage, Instant createdAt, Instant updatedAt, Instant startedAt, Instant finishedAt)`
- Repository methods:
  - `void insert(String jobId, String tenantId, String idempotencyKey, String requestHash, String docId, String filename, String contentType, long sizeBytes, String metadataJson, byte[] payload, Instant now)`
  - `Optional<IngestJobRecord> findById(String tenantId, String jobId)`
  - `Optional<IngestJobRecord> findByIdempotencyKey(String tenantId, String idempotencyKey)`
  - `Optional<IngestJobRecord> findOldestQueued()` pins `SELECT` including the `payload` BLOB (ordered `created_at ASC`, deterministic tie-break `job_id ASC`; no separate payload loader method)
  - `boolean markRunning(String tenantId, String jobId, Instant startedAt)` conditional `WHERE status='QUEUED'`; returns true if a row transitioned
  - `void updateStage(String tenantId, String jobId, String stage, Instant updatedAt)`
  - `void markSucceeded(String tenantId, String jobId, int chunkCount, boolean created, Instant finishedAt)` (clears payload/stage/error, sets status/updated/finished/chunk_count/created)
  - `void markFailed(String tenantId, String jobId, String errorCode, String errorMessage, Instant finishedAt)` (clears payload, stage NULL)
  - `int countQueued()`, `int countByStatus(IngestJobStatus status)`
  - `int markRunningInterrupted(String errorCode, String errorMessage, Instant now)` (all RUNNING → FAILED, payload NULL, finished/updated now)
  - `int deleteExpiredTerminal(Instant cutoff)`

- [ ] **Step 1: Write failing repository/migration tests:** insert/find by tenant+job/idempotency; unique `(tenant,idempotency_key)` allows same key in another tenant and multiple NULL keys; same doc/key other tenant allowed; stage/terminal transitions clear payload and preserve fields; markRunning conditional only QUEUED; countQueued/countByStatus; markRunningInterrupted only touches RUNNING; deleteExpiredTerminal deletes only terminal with finished_at < cutoff (keeps queued/running/recent); Flyway V4 applies on fresh/legacy V3 DB.
- [ ] **Step 2: Run failing tests:** `mvn -B test -Dtest=IngestJobRepositoryTest,FlywayMigrationTest` (or retry wrapper).
- [ ] **Step 3: Implement** migration (exact columns/unique/index per design §6.1; BLOB nullable, JSON default `'{}'`) and repository using JdbcClient + row mapper; enums/record.
- [ ] **Step 4: Verify** tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(jobs): add ingest_jobs schema and repository"`.

---

### Task 2: Shared fair ingest guard and orchestrator stage listener

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/IngestConcurrencyGuard.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/...` (add `IngestConcurrencyGuardTest`, update existing tests)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java`
- Modify tests: `RagOrchestratorTest`

**Interfaces:**
- `IngestConcurrencyGuard`: existing methods `boolean tryAcquire()`, `void release()` preserved with existing release behavior; add `void acquire() throws InterruptedException` using a fair `Semaphore(maxConcurrentIngests)` (replaces current counter so all paths share permits; `release()` releases one permit); do not add `availablePermits()`; tests verify permit counts through tryAcquire/acquire threads and release behavior.
- `RagOrchestrator.IngestStageListener` functional interface `void onStage(String stage)` with `IngestStageListener NOOP = stage -> {}`; overload:
  `IngestOutcome ingestWithDocId(String tenantId, String requestedDocId, String filename, String contentType, byte[] bytes, Map<String,String> metadata, IngestStageListener listener)`.
  Existing overloads (tenant+metadata, tenant+default metadata, default tenant) delegate to new method with `NOOP`.
  Call `listener.onStage("parse")` before parse, `"chunk"` before chunk, `"embed"` before embed, `"index"` before index. Orchestrator invokes the listener directly and lets listener exceptions propagate (no try/catch in orchestrator); the job worker is responsible for isolating stage-update errors in `updateStageSafely` (Task 3). Tests verify order on success and failure (stages called up to failure point).
- Sync `V1Controller`/`ApiController` keep using existing overloads; concurrency guard behavior unchanged.

- [ ] **Step 1: Write failing tests:** guard blocking acquire waits until release (two threads/latch), tryAcquire fails when permit held and succeeds after release with max=2 semantics; orchestrator test with mocked clients/listener records stage order `parse,chunk,embed,index` and stops on failure; default/no-op behavior unchanged.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** fair semaphore guard + stage listener/overloads; ensure `@Value`/limits binding unchanged.
- [ ] **Step 4: Verify** relevant Java tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(ingest): share fair concurrency guard and expose stage progress"`.

---

### Task 3: IngestJobService queue, idempotency, workers, recovery, cleanup

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/JobProperties.java` (`@ConfigurationProperties(prefix="rag.jobs")`)
- Create: `gateway-java/src/main/java/com/ragv2/gateway/service/IngestJobService.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/ClockConfig.java` (`@Configuration` exposing `@Bean Clock ragClock() { return Clock.systemUTC(); }`)
- Create: `gateway-java/src/test/java/com/ragv2/gateway/IngestJobServiceTest.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java` (`@EnableConfigurationProperties` add `JobProperties`; add `@EnableScheduling` on `GatewayApplication`—not on the service/config class)
- Modify: `gateway-java/src/main/resources/application.yml` (`rag.jobs.*` env placeholders; `spring.task.scheduling` not required)
- Modify `V1Dtos.java`: add `IngestJobError`, `IngestJobResponse` records (response mapper in service/controller shared):
  `record IngestJobResponse(@JsonProperty("job_id") String jobId, String status, String stage, @JsonProperty("doc_id") String docId, String filename, Boolean created, Integer chunks, IngestJobError error, @JsonProperty("created_at") Instant createdAt, @JsonProperty("updated_at") Instant updatedAt)`
  `record IngestJobError(String code, String message)`
  static mapper `IngestJobService.toResponse(IngestJobRecord)` (or in V1Dtos); status/stage lowercase.

**Interfaces:**
- `JobProperties`: constructor validation `workers` 1..8 default 1, `queueCapacity` 1..1000 default 16, `retentionHours` >=1 default 168, `cleanupIntervalMs` >=1000 default 3600000; yml:
  `rag.jobs.workers: ${RAG_ASYNC_INGEST_WORKERS:1}`, `queue-capacity: ${RAG_ASYNC_INGEST_QUEUE_CAPACITY:16}`, `retention-hours: ${RAG_JOB_RETENTION_HOURS:168}`, `cleanup-interval-ms: ${RAG_JOB_CLEANUP_INTERVAL_MS:3600000}`.
- `IngestJobService` constructor deps: `IngestJobRepository`, `RagOrchestrator`, `IngestConcurrencyGuard`, `JobProperties`, `Clock` (Spring bean from `ClockConfig`; tests pass a fixed/mutable `Clock`). No `ObjectMapper` dependency: metadata JSON uses `MetadataJson.write/read` from 3B (on submit `MetadataJson.write(metadata)` stored; on worker processing `MetadataJson.read(record.metadataJson())` produces the metadata map, failure to parse → mark job failed `internal_error`/generic message).
- Records `record Submission(V1Dtos.IngestJobResponse job, boolean replayed)`.
- Methods:
  - `Submission submit(String tenantId, String requestedDocId, String filename, String contentType, byte[] bytes, Map<String,String> metadata, String idempotencyKey)`
  - `V1Dtos.IngestJobResponse get(String tenantId, String jobId)` throws `ApiProblemException(HttpStatus.NOT_FOUND, "not_found", "Ingest job not found.")`
  - `int queuedCount()`, `int runningCount()` (for tests/front 4 metrics)
  - `void cleanupExpired()` (deletes terminal finished older than clock.instant().minus(retentionHours))
  - lifecycle: `@PostConstruct void start()` (markRunningInterrupted with code `interrupted`/message exact from design; start `workers` threads; signal), `@PreDestroy void stop()` (set running false, signal, interrupt/await up to 30s; test hook).
  - `@Scheduled(fixedDelayString = "${rag.jobs.cleanup-interval-ms:3600000}")` cleanupExpired; enable scheduling.
  - request hash helper `static String requestHash(String requestedDocId, String filename, String contentType, Map<String,String> metadata, byte[] bytes)` SHA-256 hex over length-prefixed UTF-8 fields + sorted metadata entries + payload bytes; expose package-private/static for tests.
- Submission behavior (under queue lock):
  1. Validate idempotencyKey format if non-null (`^[A-Za-z0-9._-]{1,128}$`) → IllegalArgumentException otherwise.
  2. Compute hash with requested docId (null normalized as empty marker) etc.
  3. If key present, lookup `findByIdempotencyKey(tenant, key)`: exists → same hash return `(toResponse(current), true)`; different hash throw `ApiProblemException(HttpStatus.CONFLICT, "idempotency_conflict", "Idempotency-Key was already used with a different request.")`.
  4. If `countQueued() >= queueCapacity` → throw `ApiProblemException(HttpStatus.SERVICE_UNAVAILABLE, "service_unavailable", "Async ingest queue is full. Try again later.", Map.of("Retry-After", "5"))` before insert (import `org.springframework.http.HttpStatus`; constructor takes `HttpStatus`, not int).
  5. Resolve docId (UUID if null, validate pattern for provided; reuse same rules as orchestrator `^[A-Za-z0-9._-]{1,64}$` and reject `.`/`..`; controller already validates), generate jobId UUID, `metadataJson = MetadataJson.write(metadata)`, insert QUEUED; sign condition; return `(toResponse(record), false)`.
  6. Catch `DuplicateKeyException` (concurrent same key): re-lookup idempotency key; same hash → replay current; diff → 409; if no key (shouldn't happen) rethrow.
- Worker loop:
  - Wait under lock until running is false or queuedCount > 0 (use Condition/short wait with predicate; avoid lost signals); when queued >0: `guard.acquire()` (interruptible; if interrupted while waiting exit loop; shutdown interrupts; job stays QUEUED unless claimed; mark interrupted on next startup if RUNNING). Then under lock find oldest QUEUED, `markRunning` conditional; if none release guard and continue waiting; if claimed, process outside lock (payload bytes stored in memory; clear reference after). Permit is always acquired **before** claiming/marking RUNNING.
  - Processing: set MDC `request_id = jobId` (clear/restore in finally); `try { orchestrator.ingestWithDocId(tenantId, docId, filename, contentType, payload, metadata, stage -> updateStageSafely(tenantId, jobId, stage)); markSucceeded(...); } catch (RuntimeException ex) { map error; markFailed(...); log sanitized; } finally { guard.release(); }`
  - `updateStageSafely` catches all `RuntimeException` from stage mapping/DB update, logs a warning with job_id/request_id (never payload), and never propagates; a stage update failure must not fail the job.
  - Stage mapping: repository stores uppercase stage names (`PARSE|CHUNK|EMBED|INDEX`); service accepts only lowercase allowlist `parse|chunk|embed|index` and passes `stage.toUpperCase(Locale.ROOT)`; response mapper lowercases stored stage; unknown stage ignored/logged warn in `updateStageSafely`.
  - Error mapping pinned per design §6.1: `UpstreamServiceException` status 429/503 → code `service_unavailable`, 409 → `conflict`, else `upstream_unavailable`; detail `u.getDetail()` sanitized/truncated 1000; `PayloadTooLargeException` → `payload_too_large`; `IllegalArgumentException` → `validation_error`; unexpected → `internal_error`, message `"Ingest failed."` and log class only (no raw message). `sanitizeErrorMessage` replaces ISO control chars/CR/LF with spaces and truncates to 1000 chars; tests assert no raw secret/stack.
- Thread-safety/tests with Mockito mocked orchestrator and latches; use test `JobProperties` small workers/queue; tests might need direct `start()`/`stop()` or Spring context; unit test construct service manually + call start/stop; avoid background thread leaks with `@AfterEach stop()`.

- [ ] **Step 1: Write failing `IngestJobServiceTest` cases:**
  - Submit new job returns queued response, replayed false, persists row; auto docId non-null; provided docId preserved; idempotency replay returns original docId and replayed true (with mocked orchestrator blocked/succeeded); same key different payload/docId/metadata/filename/bytes → 409; same key in other tenant separate job; invalid idempotency key/blank tenant rejected; malformed explicit docId rejected by service validation; queue capacity: with worker blocked in orchestrator (latch), submit capacity queued jobs then next 503 with Retry-After header/exception; failed insert no row.
  - Worker processes job: stage listener updates stage (orchestrator mock invokes listener parse/chunk/embed/index), success marks SUCCEEDED/chunk_count/created, payload null; listener/DB stage-update exception is swallowed and job still succeeds; failure mapping for Upstream 503/409/404, PayloadTooLarge, IllegalArgumentException, unexpected generic; concurrency guard: with max 1, a second job waits until first finishes (mock latches), sync tryAcquire fails while async running; permit released after success/failure; MDC request_id equals job_id during processing and is cleared after; jobs are not marked RUNNING until permit acquired.
  - Startup recovery: pre-insert RUNNING row + payload, QUEUED row; start service; RUNNING becomes FAILED interrupted payload null; QUEUED processed.
  - Cleanup: expired terminal removed, recent/queued/running kept (uses injected Clock).
  - Malformed stored metadataJson on a claimed row marks job failed `internal_error` with generic message (never leaks JSON), payload cleared.
  - Shutdown: stop interrupts/joins; background threads terminated (test no hang).
  - Request hash canonical: metadata order independent; field/bytes differences change hash.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** JobProperties/yml/binding/scheduling, V1Dtos job records/mapper, IngestJobService; ensure `@PreDestroy` safe if start not called; log via SLF4J with job_id/tenant (no payload).
- [ ] **Step 4: Verify** Java tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(jobs): add persistent async ingest job service"`.

---

### Task 4: Job HTTP endpoints, validation, limits, RBAC/rate paths, docs/OpenAPI

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/JsonBodyLimitFilter.java` (`isIngestJson` includes `/v1/ingest/jobs`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/security/AuthorizationPolicy.java`, `RateLimitService.java` (verify paths already added in 3A; adjust tests)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Validation.java` (`validateJobId` canonical UUID regex; extract shared ingest validation helpers if useful)
- Modify tests: `V1ApiTest`/new `V1IngestJobsTest`, `JsonBodyLimitFilterTest`/security tests, `V1SecurityFoundationTest`, `V1OpenApiTest`, and `V1ValidationTest` (job id validation).
- Modify OpenAPI `/v1/ingest/jobs`, `/v1/ingest/jobs/{job_id}`, schemas `IngestJobResponse`, `IngestJobError`, headers Idempotency-Key/Location/Idempotent-Replayed, 202/200/409/503; `.env.example` (jobs env vars), `compose.yaml` gateway env pass-through for four job env vars, `docs/USAGE.md` async ingest section/examples.

**Interfaces:**
- `V1Controller` injects `IngestJobService`.
- Endpoints:
  - `@PostMapping(value="/ingest/jobs", consumes=APPLICATION_JSON_VALUE)` body JsonNode; parse via `V1Validation.parseIngestJson` (now metadata); run same signature/byte size checks as sync `ingestJson` (extract shared helper to avoid drift); `@RequestHeader(value="Idempotency-Key", required=false) String key`; `RequestIdentity` tenant; call `jobService.submit`; response: if replayed → status 200, header `Idempotent-Replayed: true`; else status 202; always `Location: /v1/ingest/jobs/{job_id}`; body `IngestJobResponse`.
  - `@PostMapping(value="/ingest/jobs", consumes=MULTIPART_FORM_DATA_VALUE)`: reuse/extract multipart validation from sync (declared length ≤ MAX_MULTIPART_REQUEST_BYTES, reject unknown fields allowing `file`,`doc_id`,`metadata`, file/doc/mime/size/magic validation, parse optional metadata field via `V1Validation.parseMetadataString`); submit.
  - `@GetMapping("/ingest/jobs/{job_id}")`: `V1Validation.validateJobId(jobId)` canonical UUID (36 chars hyphenated; invalid → IllegalArgumentException -> 400 validation_error); tenant from identity; `jobService.get`.
- `JsonBodyLimitFilter.isIngestJson` returns true for `/v1/ingest` and `/v1/ingest/jobs`; add test via MockMvc/unit sending oversize JSON to jobs path -> 413 before controller.
- Verify AuthorizationPolicy maps POST ingest jobs → INGEST and GET job → READ; test with query/read/ingest/admin keys; rate limit ingest bucket counts submissions and is shared with sync ingest; idempotent replay still consumes an ingest token because RateLimitService filter runs before controller (add test assertion).
- Docs/OpenAPI examples include polling loop, curl `Idempotency-Key`, replay/conflict, async metadata, retention/recovery notes; `.env.example` documents job env vars; compose gateway env only.

- [ ] **Step 1: Write failing MockMvc/integration tests (`V1IngestJobsTest` etc.):**
  - JSON submit 202 + Location + body queued/doc_id; multipart submit with metadata 202; invalid metadata/file/magic/oversize 400/413/415; bad Idempotency-Key header 400; replay 200 + `Idempotent-Replayed: true` same job; different body same key 409 code `idempotency_conflict`; GET queued/running/succeeded/failed mapping (prepare repository rows or mocked service) shape/timestamps/stage/error; GET malformed job id 400; GET other tenant/unknown 404; RBAC 403/401 via keys; JSON body limit 413; sync ingest still 201/200.
  - OpenAPI test asserts new paths/schemas/headers/status codes; existing assertions preserved.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** controller endpoints/shared validation/limit/policy/tests/OpenAPI/docs/env/compose.
- [ ] **Step 4: Verify** full Java suite (all tests), setup tests (because `.env.example` docs/tests may touch env preservation), Compose config with temp env/no real `.env`, `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java compose.yaml .env.example docs/USAGE.md && git commit -m "feat(api): expose async ingest jobs with idempotency"`.
