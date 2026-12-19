# Front 4 — Observability and Operations Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make all services observable and operable: Prometheus `/metrics`, structured JSON logs with propagated `X-Request-Id`, alert rules, automated backup/restore, gateway-level soak tests, and a Linux/Windows CI test matrix.

**Architecture:** Gateway uses Actuator/Micrometer with an optional bearer token; ai-python uses `prometheus-client` plus JSON logging middleware; engine-rust hand-rolls a small metrics registry and structured tracing JSON with request-id middleware. Ops assets live under `ops/monitoring`; portable backup/restore scripts use Docker helper containers with the gateway image; a stdlib soak harness targets the published gateway; GitHub Actions runs unit suites on Ubuntu/Windows and nightly Docker soak.

**Tech Stack:** Micrometer/Actuator, prometheus-client, Rust atomics/tracing-subscriber, Bash/PowerShell + Docker CLI, Python stdlib/httpx, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (section 8 and 10)

## Global Constraints

- English-only content/docs; never log/print API keys, authorization headers, request bodies, document text, or raw `.env`; tests use temp env/stub docker.
- Preserve existing `/v1` + `/api` behavior; `/metrics` additions are additive; CORS-disabled default and existing headers unchanged.
- No new host-published Compose ports; no Docker socket mounts; no model weights; no destructive volume deletion in scripts or tests except CI `down -v` cleanup on disposable dev stacks.
- Follow TDD; run affected suites + `git diff --check`; local commits only.
- Cross-model workflow: coordinator owns dispatch; implementers/reviewers must not dispatch subagents; every agent runs Muse Ember 1.1 or DeepSeek V4.1 Flash 1214 at max effort; DeepSeek-authored work reviewed by Ember and Ember-authored work by DeepSeek per `AGENTS.md`.
- Heavy Docker/Ollama validation is CI; local verification must respect ~1.6 GB free disk.

## Review Focus

- `/metrics` must not create high-cardinality labels from doc IDs/query strings; disabled/token-protected gateway metrics behave correctly; alerts reference actual exported metric names/labels.
- Structured logs remain valid single-line JSON even with quotes/newlines in messages; request_id is echoed/generated consistently and propagated gateway→ai-python/engine-rust and preserved across streaming threads; auth keys/secrets never appear.
- Backup/restore must detect checksum/archive corruption before stopping services, stop only stateful services, restart exactly those previously running, preserve uid 10001 ownership on restore, and never invoke `down -v` or archive `.env`.
- Soak harness must count non-2xx/network errors and expected statuses accurately, clean up docs best-effort, never print the API key, and fail on p95/error thresholds.
- Windows/Linux matrix must actually run the same assertions; fix path/shell assumptions without weakening tests; PowerShell 5.1 compatibility preserved where claimed.

---

### Task 1: Gateway `/metrics` with Micrometer and optional token

**Files:**
- Modify: `gateway-java/pom.xml` (`spring-boot-starter-actuator`, `micrometer-registry-prometheus`)
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/MetricsProperties.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/MetricsStartupValidator.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/MetricsTokenFilter.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/service/GatewayMetrics.java`
- Modify: `gateway-java/src/main/resources/application.yml` (management exposure/base-path/path-mapping, `rag.metrics.enabled/token`, common tags)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java` (enable MetricsProperties)
- Modify: `V1Controller`, `ApiController`, `RagOrchestrator`, `RateLimitService`, `IngestJobService` (terminal outcome only), `AiPythonClient`/`EngineRustClient` error paths (instrumentation points; AuthFilter is NOT instrumented)
- Modify existing public-exposure test contexts so the new fail-closed rule does not trip them: add `rag.metrics.token=test-metrics-token-123` (or `rag.metrics.enabled=false` where metrics are not under test) to `ApiKeyAuthIntegrationTest.java` and any other public-exposure Spring test context (grep `exposure=public`/`RAG_EXPOSURE`); in `SecurityPropertiesTest.java` startup tests that assert the exact legacy API-key startup message, set `rag.metrics.token=test-metrics-token-123` (or disable metrics) so `MetricsStartupValidator` cannot mask the API-key error by bean order—preserve all existing assertions.
- Create tests: `GatewayMetricsTest`, `MetricsTokenFilterTest`, `MetricsExposureTest`, `MetricsStartupValidatorTest`; adjust existing tests for new beans/constructors minimally.

**Interfaces:**
- `MetricsProperties(boolean enabled, String token)` bound `rag.metrics` with yml `${RAG_METRICS_ENABLED:true}`, `${RAG_METRICS_TOKEN:}`; token trimmed; when non-empty must be 16–256 chars with no whitespace/control characters (IllegalArgumentException otherwise at startup); docs recommend ≥32; token is never logged or exposed to ai-python/Ollama.
- `MetricsStartupValidator` bean (depends `MetricsProperties`, `SecurityProperties`) fails startup when `metrics.enabled && !securityProperties.isLocalExposure() && metrics.token.isBlank()` with `IllegalStateException("RAG_METRICS_TOKEN is required when metrics are enabled and RAG_EXPOSURE is not local.")`. Public exposure + token passes; local exposure without token passes; disabled metrics without token passes. Public-exposure tests configure a valid `RAG_API_KEY` so the API-key startup rule does not mask the metrics-token assertion.
- Application yml:
  ```yaml
  management:
    endpoints:
      web:
        base-path: /
        exposure:
          include: prometheus
        path-mapping:
          prometheus: metrics
    endpoint:
      prometheus:
        enabled: ${RAG_METRICS_ENABLED:true}
  ```
  Verify only `/metrics` exposed (no `/actuator` surprise; tests GET `/actuator/prometheus` → 404, GET `/metrics` → 200 `text/plain; version=0.0.4; charset=utf-8`).
- `MetricsTokenFilter extends OncePerRequestFilter` order `Ordered.HIGHEST_PRECEDENCE + 26` (after RagCorsFilter at +5 so CORS headers wrap its errors, after LocalExposureGuard at +20, before AuthFilter at +30). When `metrics.enabled=false`, filter skips (Actuator returns 404); when token non-blank and path exactly `/metrics` (strip context): require `Authorization: Bearer <token>` constant-time compare (`MessageDigest.isEqual` on UTF-8 bytes); failure write 401 ProblemDetails `unauthorized` detail `"Authentication required."` + `WWW-Authenticate: Bearer realm=\"ragv2-metrics\"`; no auth-failure rate-limit consumption (not in RateLimitService); success pass.
- `GatewayMetrics` wraps `MeterRegistry` (Micrometer) and takes `ObjectProvider<IngestJobService>` (to avoid a circular dependency when `IngestJobService` injects `GatewayMetrics` to record outcomes; gauges resolve the provider lazily returning 0 if absent/errored); methods called by services/controllers/filters:
  - `recordIngestOutcome(boolean success, IngestTimings timings, long measuredTotalMs)` → counter `rag.ingest.requests` tag `outcome=success|failure` (final Prometheus `rag_ingest_requests_total`) **always incremented once per sync ingest outcome**; `rag.ingest.stage` timers: for success with non-null timings record `parse|chunk|embed|index` from timings and `stage=total` from `timings.total`; for failure or missing timings record only `stage=total` from `measuredTotalMs` (never record zero/absent stage timers). Async jobs do not record ingest stage timers.
  - `recordQueryStages(Long embedMs, Long searchMs, Long generateMs)` → timer `rag.query.stage` tags stage embed/search/generate; only non-null stage values are recorded. Sync query records all three after generate/zero-hit; streaming query records embed+search after retrieve and generate duration on stream completion/error.
  - `recordUpstreamFailure(String service)` → counter `rag.upstream.failures` tag service (client error paths only).
  - `recordRateLimitRejection(RateLimitService.Category)` → counter `rag.rate.limit.rejections` tag category lowercase (`query|ingest|auth_failure`); **only** `RateLimitService.tryConsume` calls this when returning `allowed=false` (429 denials); AuthFilter does not inject metrics and allowed 401 failures are not counted.
  - `recordJobOutcome(String status)` → counter `rag.ingest.jobs` tag outcome `succeeded|failed` called by `IngestJobService` terminal transitions.
  - gauges `rag.ingest.jobs.queued`, `rag.ingest.jobs.running` registered via `Gauge.builder` with suppliers calling `IngestJobService.queuedCount()/runningCount()` (guard null/exception returning 0); names final `rag_ingest_jobs_queued`, `rag_ingest_jobs_running`.
  - Note Micrometer converts dots to underscores; verify exact Prometheus names in tests.
- Instrumentation points (pinned; no optional/ambiguous behavior):
  - `V1Controller.ingest`/sync and legacy `ApiController.uploadDocument` call `recordIngestOutcome(success, timings, measuredTotalMs)` with response `IngestTimings` on success and `measuredTotalMs` from request timing; failure calls `recordIngestOutcome(false, null, measuredTotalMs)`. `IngestJobService` terminal transitions call `recordJobOutcome("succeeded"|"failed")`; gauges read service counts via `ObjectProvider`.
  - `RagOrchestrator.queryWithUsage`/`query` records `embedMs/searchMs/generateMs` on sync completion (including zero-hit where generateMs=0L); streaming records embed+search immediately after `retrieve` (non-null values only) and generate duration in `streamAnswer` completion/error wrapper (`Long` generateMs). No stage timer for missing values.
  - `AiPythonClient`/`EngineRustClient`: catch/translate paths for upstream failures call `metrics.recordUpstreamFailure(SERVICE)` when the nullable test-constructor metrics field is non-null; Spring `@Autowired` constructors inject `GatewayMetrics`. Existing `RestClient` test constructors remain and set metrics null.
  - `RateLimitService`: Spring `@Autowired` constructor `(LimitsProperties, ObjectMapper, GatewayMetrics)` using `System::nanoTime`; keep existing test constructor `(LimitsProperties, ObjectMapper, LongSupplier)` with metrics null; add `(LimitsProperties, ObjectMapper, LongSupplier, GatewayMetrics)` for tests; call `metrics.recordRateLimitRejection(category)` inside `tryConsume` only when returning `allowed=false` (guard null metrics). AuthFilter receives no metrics dependency and does not record rejection metrics.
  - `IngestJobService` constructor takes `GatewayMetrics`; tests construct real `GatewayMetrics` with `new SimpleMeterRegistry()` and an `ObjectProvider` stub/Mockito or Spring test context; no nullable metrics in the Spring bean.
- Tests: metrics endpoint includes names/tags after actions; no doc IDs in `/metrics` output (make request with doc id token; assert not present); token 401/200/constant behavior; disabled 404; actuator path 404; public+no-token fails startup, public+token passes, local+no-token passes, disabled public+no-token passes; token format/blank rules; gauge values reflect queued/running; rate-limit rejection counter increments only on 429 deny and NOT on allowed 401 attempts (single count); stage timers recorded only for present timings/counter always; UI root `/` still serves the static index (management base-path `/` does not shadow it); **assert every service metric+label name referenced by `ops/monitoring/alerts.yml` appears in actual `/metrics` exposition** (`http_server_requests_seconds_count` with labels `status`, `uri`; `http_server_requests_seconds_bucket` with `le`; `rag_ingest_jobs_queued`; `rag_ingest_jobs_total` with label `outcome`; `rag_upstream_failures_total` with label `service`); existing tests green.

- [ ] **Step 1: Write failing tests** above (MockMvc + mocked upstreams as in existing tests; mock registry via Spring context).
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** dependencies/config/properties/filter/GatewayMetrics/instrumentation; update existing tests/constructors minimally.
- [ ] **Step 4: Verify** full Java suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(metrics): expose Prometheus metrics on gateway"`.

---

### Task 2: ai-python `/metrics`

**Files:**
- Modify: `ai-python/pyproject.toml` (add `prometheus-client>=0.20.0`), regenerate `ai-python/uv.lock` via `uv lock` (or `uv add` equivalent; commit lock)
- Create: `ai-python/app/metrics.py`
- Modify: `ai-python/app/main.py` (middleware wiring, `/metrics` route, instrument client calls/operations)
- Modify: `ai-python/app/llm_client.py` (increment counters/timers for embed/generate/stream/image describe; ollama model missing)
- Create: `ai-python/tests/test_metrics.py`; update existing tests if response/content changes (none expected).

**Interfaces:**
- `app/metrics.py` defines module-level Prometheus `CollectorRegistry` or default registry:
  - `http_requests_total = Counter("rag_http_requests_total", ..., ["method","route","status"])`
  - `http_request_duration_seconds = Histogram("rag_http_request_duration_seconds", ..., ["method","route"], buckets=(0.005,0.01,0.025,0.05,0.1,0.25,0.5,1,2.5,5,10))`
  - `upstream_requests_total = Counter("rag_upstream_requests_total", ..., ["operation","outcome"])` outcome success|error
  - `upstream_request_duration_seconds = Histogram("rag_upstream_request_duration_seconds", ..., ["operation"], same buckets)`
  - `ollama_model_missing_total = Counter("rag_ollama_model_missing_total", ...)`
  - `stream_requests_total = Counter("rag_stream_requests_total", ...)`
  - helper functions `observe_http(method, route, status, duration_s)`, `observe_upstream(operation, outcome, duration_s)`, `normalize_route(path) -> one of /parse,/embed,/generate,/generate/stream,/health,/metrics else other`, `render_metrics() -> tuple[bytes, str]` (`generate_latest` + `CONTENT_TYPE_LATEST`).
- ASGI middleware class `MetricsMiddleware` wrapping `app` (pure ASGI so streaming not buffered): capture start time; wrap send to record final status (start status 200; on `http.response.start` record status); after app call returns/finishes, if path != `/metrics` observe `method`, `normalize_route(path)`, `status`, duration. Ensure exceptions still count status 500 and re-raise. Install with `app.add_middleware(MetricsMiddleware)`; Task 5 adds `RequestContextMiddleware` afterward so it is outermost (Starlette last-added wraps outermost), giving request id/logging around metrics.
- `/metrics` route returns `Response(content=body, media_type=content_type)`; route itself excluded from metrics.
- Upstream instrumentation:
  - `LlmClient.embed` cloud per batch and ollama `_embed_ollama` operation `"embed"`; `generate` `"generate"`; `generate_stream` `"generate_stream"`; `describe_image` `"image_describe"`. Count upstream attempts only when an HTTP request is attempted: missing API key raises `MissingApiKeyError` before any request and is NOT counted; transport/HTTP/malformed-response errors count `outcome=error` once per attempted operation; demo mode does not increment upstream counters; Ollama HTTP 404 increments `rag_ollama_model_missing_total` in addition to error outcome. `rag_stream_requests_total` increments once per `/generate/stream` request after readiness/validation passes (before returning StreamingResponse).
  - `stream_requests_total` increments once per `/generate/stream` request after request validation and `check_generate_ready()` succeed, immediately before returning the streaming response; missing-key/validation failures before that are HTTP errors not counted as stream requests (HTTP request metric still counts them).
- Tests: `/metrics` 200 content-type; use deltas around operations or unique route labels (prometheus default registry is process-global across tests; do not assume zero counters at start); assert names/labels present and increments after parse/embed/generate/stream with mocked upstreams; `/metrics` excluded from http counter; route normalization for unknown path → `other`; 404 counted with route `other`; streaming response counted once with final status; missing key errors increment HTTP request metric (not upstream/stream counters); ollama 404 increments model missing and upstream error; no secrets in metrics output.

- [ ] **Step 1: Write failing tests** and add dependency/lock update.
- [ ] **Step 2: Run failing tests** (`uv sync --frozen` after lock; `uv run --frozen pytest -v`).
- [ ] **Step 3: Implement** metrics module/middleware/route/instrumentation.
- [ ] **Step 4: Verify** full Python suite (record count), benchmark harness unaffected, `git diff --check`.
- [ ] **Step 5: Commit:** `git add ai-python && git commit -m "feat(metrics): expose Prometheus metrics in ai-python"`.

---

### Task 3: engine-rust `/metrics`

**Files:**
- Create: `engine-rust/src/metrics.rs`
- Modify: `engine-rust/src/lib.rs` (state with metrics; route `/metrics`; middleware layer), `routes.rs` (AppState), `main.rs` (build state/logging handoff later)
- Modify/add tests in `engine-rust/src/routes.rs` / `engine-rust/tests` (existing HTTP tests adapt)
- Do not modify `Cargo.toml`/`Cargo.lock` in this task (no new crates for metrics; Task 6 later adds `uuid` and tracing json features).

**Interfaces:**
- `metrics.rs`:
  - `pub struct Metrics` with `new()`, `record_http(method: &str, route: &str, status: u16, duration_s: f64)`, `record_search(status: &str)`, `record_index_change(op: &str)`, `record_chunk()`, `render(&self, docs: usize, chunks: usize, embedding_dim: Option<usize>) -> String`.
  - Prometheus exposition:
    - `rag_http_requests_total{method,route,status}` counter;
    - `rag_http_request_duration_seconds_bucket{method,route,le}`, `_sum`, `_count` histogram buckets `[0.005,0.01,0.025,0.05,0.1,0.25,0.5,1,2.5,5]`;
    - `rag_search_requests_total{status}` counters success/error;
    - `rag_index_changes_total{operation}` operation upsert|delete;
    - `rag_chunk_requests_total` counter (chunk handler);
    - gauges `rag_documents`, `rag_chunks`, `rag_embedding_dim` (0 if None);
    - include `# HELP`/`# TYPE`; escape label values backslash/quote/newline; sort label keys deterministically for stable tests.
  - Thread safe with Mutex/atomics; bucket logic `le` cumulative at render or increment all >= duration (choose increment per observation; document).
- `AppState { pub index: SharedIndex, pub metrics: Arc<Metrics> }`; handlers take `State<AppState>` (access `state.index`/`state.metrics`). `build_app(storage_path)` keeps its existing signature and creates `AppState` internally; metrics handler reads state. Tests that call `build_app(path)` and hit HTTP are unchanged.
- Axum middleware pinned: `axum::middleware::from_fn_with_state(state.clone(), observe_request)` applied with `.layer(...)` on the router. It captures method/raw path/start instant, calls `next`, then resolves route template via a public helper `route_template(&Method, &str) -> &'static str` mapping `/health`, `/chunk`, `/index`, `/search`, `/metrics`, `/documents/<id>` (any non-empty segment → `/documents/{doc_id}`), else `unknown` (does not rely on `MatchedPath` availability); excludes `/metrics` from HTTP metrics; records status/duration. Record search/chunk/index domain metrics in handlers.
- `/metrics` handler returns `(StatusCode::OK, [("content-type","text/plain; version=0.0.4; charset=utf-8")], body)` with state snapshot index counts/dim.
- Tests: `/metrics` 200/content type/names; after `/search` POST count increments with route `/search`, status 200; `/documents/secret-id` delete increments route `/documents/{doc_id}` and secret id not in body; `/metrics` not counted; chunk/index counters; gauges match health/current index; unit test render escaping quotes/newlines/backslashes in label values via direct `Metrics::record_http`/`render` call; persisted snapshot tests unaffected.

- [ ] **Step 1: Write failing tests.**
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** metrics module/state/middleware/handlers; keep API behavior unchanged.
- [ ] **Step 4: Verify** `cargo test --locked`; `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust && git commit -m "feat(metrics): expose Prometheus metrics in engine-rust"`.

---

### Task 4: Gateway request-id propagation and structured JSON logs

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/AiPythonClient.java`, `EngineRustClient.java` (send `X-Request-Id` from MDC on all calls, including streaming)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/RequestContextFilter.java` (completion log with duration/status; keep MDC/headers)
- Modify: `gateway-java/src/main/resources/application.yml` (structured logging config `logging.structured.format.console: logstash` or verified equivalent; service name/tag if supported)
- Modify tests: client MockWebServer tests add header assertions; `RequestContextFilterTest`/new `StructuredLoggingTest`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/StructuredLoggingTest.java`

**Interfaces:**
- Upstream calls add header `X-Request-Id: <MDC request_id>` when present; no header if MDC empty; never send API keys to Rust (existing behavior).
- `RequestContextFilter`: record `long start = System.nanoTime()`; in finally log `LOG.info("request completed method={} path={} status={} duration_ms={}", method, pathWithoutQuery, response.getStatus(), elapsedMs)` while MDC still set; then remove MDC. Ensure path excludes query string.
- Structured JSON logs: every log line emitted to stdout is JSON with timestamp, level, logger, message, and a top-level `request_id` field from MDC. Pin implementation: set `logging.structured.format.console: logstash` (Spring Boot built-in structured logging) and verify the acceptance test below; configure a minimal Logback XML/custom structured formatter only if needed to guarantee the top-level field. Tests:
  - `StructuredLoggingTest` with `@SpringBootTest`/`@AutoConfigureMockMvc` and `@ExtendWith(OutputCaptureExtension.class)` (or Logback `ListAppender`) perform `GET /healthz` with `X-Request-Id: req-log-test`; captured stdout contains a line parseable as JSON with `"request_id":"req-log-test"`, message containing `request completed`, level INFO, method/path/status fields in message or structured fields; parse all lines of the request log line, no raw secrets.
  - Existing security headers/behavior tests unchanged (including no CORS default).
  - Client tests: with MDC `request_id=req-123`, MockWebServer captured request has `X-Request-Id: req-123` for parse/embed/generate/search/index/delete/streamGenerate; no MDC → header absent; ensure no key sent to engine.
- Note: structured logging default makes tests logs JSON; existing tests should not parse logs; adjust if any test depends on plain log text (none expected).

- [ ] **Step 1: Write failing tests.**
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** header propagation, completion log, structured logging config; verify test captures real stdout/logback.
- [ ] **Step 4: Verify** full Java suite; `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(logging): propagate request id and emit structured gateway logs"`.

---

### Task 5: ai-python request-id middleware and structured JSON logs

**Files:**
- Create: `ai-python/app/logging_config.py`
- Modify: `ai-python/app/main.py` (configure logging, request-id/log middleware, set header; avoid duplicate access logs)
- Modify: `ai-python/Dockerfile` (append `--no-access-log` to runtime uvicorn CMD; retains `PYTHONPATH=/app` from front 1)
- Modify: `compose.benchmark.yaml` (append `--no-access-log` to ai-python command list)
- Create: `ai-python/tests/test_logging.py`; update `test_metrics.py`/`test_generate_stream.py` expectations if headers added (assert X-Request-Id too).

**Interfaces:**
- `logging_config.py`:
  - `REQUEST_ID_PATTERN = ^[A-Za-z0-9._-]{1,64}$`; `request_id_var: ContextVar[str | None]`; `get_request_id()`.
  - `JsonFormatter(logging.Formatter).format(record)` returns single-line JSON object with `timestamp` UTC ISO-8601 (e.g., `2026-...Z` or `+00:00`), `level` (`record.levelname`), `service: "ai-python"`, `logger` (`record.name`), `message` (`record.getMessage()`), plus `request_id` if contextvar set, plus any extra fields attached (`method`, `path`, `status`, `duration_ms`) if present; default=str for non-JSON-serializable extras; ensure_ascii=False.
  - `configure_logging()` configures root logger level INFO with one StreamHandler(sys.stdout) using JsonFormatter; removes/avoids duplicate handlers; clears handlers on `uvicorn`, `uvicorn.error`, `uvicorn.access`, sets `uvicorn`/`uvicorn.error` propagate=True to the JSON root handler, and disables `uvicorn.access` (no duplicate unstructured lines). Called in `create_app` (idempotent). Runtime Dockerfile/compose.benchmark pass `--no-access-log` so real uvicorn startup cannot reintroduce plain access lines; tests include a real uvicorn subprocess launched with `--no-access-log` on an ephemeral port, sending `/health` and `/metrics`, asserting stdout lines are JSON and no plain `"GET /health HTTP/1.1"` access line appears (process terminated cleanly).
- ASGI `RequestContextMiddleware`:
  - read `x-request-id` header; if matches pattern use it else generate `uuid.uuid4()`; set contextvar; wrap send to inject `X-Request-Id` response header on `http.response.start` (replace/add header); on completion/finally log completion record via logger `"app.request"` at INFO with message `"request completed"` and extra `request_id`, `method`, `path` (path without query), `status`, `duration_ms`, then reset contextvar; exceptions: record status 500 if response not started, log, re-raise; streaming: log completion in `finally` after the ASGI app call returns (Starlette StreamingResponse awaits body streaming before returning), with captured request id. Header is added on `/metrics` too.
  - Ordering pinned: install MetricsMiddleware first, then RequestContextMiddleware via `app.add_middleware` so RequestContext is outermost (Starlette last-added wraps outermost); logs/request-id surround metrics.
  - Existing endpoint behavior/headers unchanged; CORS not in python.
- Tests:
  - Unit formatter: record with request_id extra/message containing quotes/newlines → valid single-line JSON, fields exact, no secrets; contextvar reset.
  - TestClient: request with valid `X-Request-Id` echoed; absent/invalid generated UUID regex; log capture via custom handler (attach logging handler capturing formatted output using JsonFormatter) asserts completion log JSON has request_id/method/path/status/duration_ms and no query string; error path status 500 logged; streaming `/generate/stream` response header and completion log; uvicorn access log not duplicated (configure root handler count 1); subprocess uvicorn test as above.
- [ ] **Step 1: Write failing tests.**
- [ ] **Step 2: Run failing tests.**
- **Step 3: Implement** logging config/middleware/wiring; ensure `create_app` tests don't duplicate handlers across app instances (configure only once/idempotent; formatter tests independent). Existing tests full suite.
- [ ] **Step 4: Verify** `uv run --frozen pytest -v`, `git diff --check`.
- [ ] **Step 5: Commit:** `git add ai-python && git commit -m "feat(logging): add structured JSON logs and request id middleware"`.

---

### Task 6: engine-rust request-id middleware and structured JSON logs

**Files:**
- Modify: `engine-rust/Cargo.toml` (add `uuid = { version = "1", features = ["v4"] }`, `tracing-subscriber = { ..., features = ["env-filter","json"] }`), update `Cargo.lock`
- Create: `engine-rust/src/request_id.rs` (or module in lib)
- Modify: `engine-rust/src/lib.rs` (middleware/layer ordering with metrics; response header), `src/main.rs` (JSON subscriber)
- Modify `src/routes.rs` handlers logs as needed; tests additions.

**Interfaces:**
- Request-id middleware (Axum `from_fn` or custom layer) applied outer to routes/metrics:
  - read `x-request-id` header if valid pattern `^[A-Za-z0-9._-]{1,64}$`, else UUID v4; attach extension/struct; wrap response headers to add `X-Request-Id`; record start; after response call `emit_request_completed(id, method, path_without_query, status, duration_ms)` which emits `tracing::info!(target: "request", request_id = %id, method = %method, path = %path, status = status, duration_ms = duration_ms, "request completed")`; ensure error responses from handlers inherit header; skip logging `/metrics` requests to avoid scrape noise (still add `X-Request-Id` header). Docs note the skipped path.
- `main.rs`: initialize `tracing_subscriber::fmt().json().with_env_filter(...).init()` writing JSON to stdout; `tracing-subscriber` JSON default format outputs one JSON object per event: `{"timestamp":...,"level":"INFO","fields":{"message":"request completed","request_id":"...","method":"...","path":"/search","status":200,"duration_ms":1},"target":"request"}` (fields nested under `fields`; pin exact paths in test). Docs list fields accordingly.
- Middleware tests via build_app with tower oneshot: response has X-Request-Id echoed when valid; invalid/absent → generated UUID v4 format; header present on handler errors (e.g., invalid JSON 400/422, 404); metrics unaffected; `/metrics` request gets header but no completion log; route path has no query string logged (unit helper).
- Tests avoiding log capture from middleware (pinned): implement `pub fn emit_request_completed(request_id: &str, method: &str, path: &str, status: u16, duration_ms: u64)` in the request-id/logging module, called by middleware; test builds `tracing_subscriber::fmt().json().with_writer(buffer).finish()` and calls `tracing::subscriber::with_default(subscriber, || emit_request_completed("req-1","GET","/health",200,1))`, parses JSON and asserts `fields.message == "request completed"` and `fields.request_id == "req-1"` plus method/path/status/duration_ms; middleware test asserts valid header echo/invalid → UUID v4, error responses carry header, `/metrics` no completion log (skip).

- [ ] **Step 1: Write failing tests** (request id header echo/generate/invalid; error response header; JSON log helper parse; existing tests updated if headers don't conflict).
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** uuid dependency/lock, request-id middleware headers/logging, JSON subscriber in main, helper for testable event; ensure middleware ordering with metrics doesn't double-log/break.
- [ ] **Step 4: Verify** `cargo test --locked`; `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust && git commit -m "feat(logging): add request id correlation and JSON logs"`.

---

### Task 7: Monitoring assets and alert rules

**Files:**
- Create: `ops/monitoring/prometheus.yml`
- Create: `ops/monitoring/alerts.yml`
- Create: `scripts/test_monitoring.py`
- Create: `docs/OPERATIONS.md` (metrics/logs/alerts/backup/restore/soak/CI matrix — backup/soak sections may be expanded in later tasks)
- Modify: `README.md` (short link to OPERATIONS), `docs/USAGE.md` (links/section pointer)

**Interfaces:**
- `prometheus.yml`: global scrape_interval 15s; scrape_configs jobs `gateway-java` target `gateway-java:8080` metrics_path `/metrics`, `ai-python:8001`, `engine-rust:8002`; comments for `RAG_METRICS_TOKEN` bearer token credentials file (no inline secret).
- `alerts.yml`: rule group `ragv2` with exact alert names/expressions/labels from design §8.3 and labels `severity`, `summary`, `description`; expressions reference metrics implemented:
  - `RagServiceDown`: `expr: up == 0`, `for: 2m`, severity critical.
  - `RagGatewayHigh5xxRate`: `sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m])) / clamp_min(sum(rate(http_server_requests_seconds_count[5m])), 1e-9) > 0.05`, for 5m, warning.
  - `RagGatewayHighLatencyP95`: `histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/metrics.*"}[10m]))) > 2`, for 10m, warning.
  - `RagIngestQueueBacklog`: `rag_ingest_jobs_queued > 10`, for 10m, warning.
  - `RagIngestJobFailures`: `increase(rag_ingest_jobs_total{outcome="failed"}[15m]) > 3`, for 0m/warning.
  - `RagUpstreamFailures`: `increase(rag_upstream_failures_total[5m]) > 5`, warning.
- `scripts/test_monitoring.py` (stdlib): read YAML as text; assert required alert names, metric names referenced, and every referenced metric is in the explicit whitelist of metrics exported by the services plus Prometheus-added `up`; assert Prometheus-level label names used (`status`, `uri`, `le`, `outcome`) match the label names present in the gateway `/metrics` scrape fixture/known export contract; no inline `token:`/Bearer secrets/password; validate Prometheus scrape jobs/targets; check docs mention `/metrics`, `X-Request-Id`. The gateway metrics test (Task 1) asserts live exposition contains the same metric+label names. Run in Python CI harness tests or compose-config (`python scripts/test_monitoring.py`).

- [ ] **Step 1: Write failing test** `python scripts/test_monitoring.py`.
- [ ] **Step 2: Run failing test** (missing files fail).
- [ ] **Step 3: Create ops files/docs**; link README/USAGE; ensure alert metric names match exact Post-Task 1–3 exposition (verify by running tests/string grep in test).
- [ ] **Step 4: Verify** `python scripts/test_monitoring.py`; `git diff --check`.
- [ ] **Step 5: Commit:** `git add ops scripts/test_monitoring.py docs/OPERATIONS.md README.md docs/USAGE.md && git commit -m "docs(ops): add Prometheus scrape config, alerts and operations guide"`.

---

### Task 8: Backup and restore scripts (Bash) with stub tests

**Files:**
- Create: `scripts/backup.sh`, `scripts/restore.sh`
- Create: `scripts/test_backup_restore.sh`
- Modify: `docs/OPERATIONS.md`, `docs/USAGE.md` section 12 (link/replace manual commands with scripts + keep manual fallback)

**Interfaces:**
- Shared conventions:
  - Scripts resolve `REPO_ROOT` from script location. Resolve `project` from `--project`/`-Project` if set, else non-empty `COMPOSE_PROJECT_NAME`, else empty. Compose discovery always runs `docker compose --project-directory "$REPO_ROOT" [-p "$project"] -f "$REPO_ROOT/compose.yaml" ps -q gateway-java` (same for `engine-rust`); require non-empty IDs. Derive image via `docker inspect -f '{{.Image}}' "$gateway_id"`; actual project via `docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$gateway_id"`; volumes via `docker inspect -f '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}}:{{.Destination}}{{"\n"}}{{end}}{{end}}' <container>` pick destination `/data` (gateway/engine). For `--include-ollama`/`-IncludeOllama`, find ollama container via `docker ps -aq --filter label=com.docker.compose.project=<project> --filter label=com.docker.compose.service=ollama` (require non-empty) and pick `/root/.ollama` volume.
  - Running state detection via `docker inspect -f '{{.State.Running}}' <id>`.
  - Bash helper runner streams data without mounting host output directories: backup `docker run --rm --user 0 --entrypoint tar -v "<volume>:/data:ro" "$gateway_image" -C /data -czf - . > "$backup_dir/<file>"` (host shell creates the file as the calling user); restore/validation `docker run --rm -i --user 0 --entrypoint sh -v "<volume>:/data" "$gateway_image" -c '...; tar -C /data -xzf -; chown -R 10001:10001 /data' < "$backup_dir/<file>"` and `tar -tzf -` for integrity. Container names use named volume IDs, no host bind mounts, so Windows Git Bash path conversion is irrelevant. Manifest JSON is read/written with `python3` (fallback `python`), required and documented; tests stub docker and provide python.
  - Logging functions; error exits; no secret printing; cleanup temp.
- `backup.sh` CLI flags: `--output DIR` (default `$REPO_ROOT/backups`; create dir), `--project NAME`, `--include-ollama`, `--dry-run`, `--yes`, `--help`. Project resolution: `project` = `--project` value if set, else non-empty `COMPOSE_PROJECT_NAME` env if set, else empty; compose discovery always includes `--project-directory "$REPO_ROOT"` and `-p "$project"` when non-empty; for `--include-ollama`, find the ollama container **only** via label filter (`docker ps -aq --filter label=com.docker.compose.project=<resolved-project> --filter label=com.docker.compose.service=ollama`), require non-empty, and derive its `/root/.ollama` volume by inspect (pinned; no compose overlay discovery). Confirmation: interactive prompt `Proceed? [y/N]` when not `--yes`/dry-run; non-TTY without `--yes` dies with `Use --yes for non-interactive backup.` (no prompt hang).
  - Steps: discover gateway/engine containers via compose project args (`docker compose --project-directory ... [-p ...] -f compose.yaml ps -q`); derive project from container label; derive volumes from mounts; if `--include-ollama`, find ollama container via `docker ps -aq --filter label=com.docker.compose.project=<project> --filter label=com.docker.compose.service=ollama` and require non-empty, derive `/root/.ollama` volume; timestamp `date -u +%Y%m%d-%H%M%S`; backup dir `ragv2-backup-<timestamp>` with numeric suffix loop if exists; dry-run prints planned stop/archive/restart actions/volumes/project and exits 0 without creating files/stopping.
  - Stop running gateway/engine (`docker stop <id>`; record only those running); trap/finally restart on error; create backup dir; archive each volume via helper streaming stdout (`tar -C /data -czf - . > <file>`) with `-v "<volume>:/data:ro"`; optional ollama container/volume if `--include-ollama` (require container; stop/restore/restart it only when it was running and included); compute checksum host-side `sha256sum` fallback `shasum -a 256`; sizes from host files; write manifest JSON with format_version 1, created_at UTC, volumes map service->volume name, files name/bytes/sha256, include_ollama, services_running array; restart previously running containers with `docker start <id>` and wait health via loop `docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' <id>` until `healthy` (timeout 120s, poll 2s); on failure message and nonzero; print backup dir. No `down -v`.
- `restore.sh` CLI: `--from DIR` (required), `--project NAME`, `--dry-run`, `--yes`, `--help`. Confirmation: interactive `Restore will overwrite gateway/engine data from <dir>. Continue? [y/N]`; non-TTY without `--yes` dies with instruction. Use `python3` (fallback `python`) for manifest JSON parsing/validation; fail cleanly if unavailable; checksums via host `sha256sum`/`shasum`.
  - Discover current containers/volumes using `--project`/`COMPOSE_PROJECT_NAME` rules (same helper as backup); current volumes must all exist and each current service volume name must equal manifest `volumes` entry for gateway-data and rust-index-data (and ollama-data when manifest `include_ollama`/archive present); any mismatch/missing aborts before stop with explicit error `Backup volume name '<manifest>' does not match current volume '<current>' for <service>.` (or missing service/volume message). Restore targets only currently discovered volume names.
  - Validation before stop: manifest exists/format_version 1; gateway-data.tar.gz + rust-index-data.tar.gz exist and listed; each file bytes/sha256 matches; tar integrity via helper `docker run --rm -i --user 0 --entrypoint sh "$gateway_image" -c 'tar -tzf - >/dev/null' < "$absbackup/<file>"`; dry-run validates (including project/volume match) then prints actions without stop/extract.
  - Stop only running gateway/engine (+ollama if ollama-data.tar.gz listed and ollama container exists); extract each listed archive: helper mounts target volume `/data` (ollama `/root/.ollama`) and reads archive from stdin: `sh -c 'rm -rf /data/* /data/.[!.]* /data/..?* 2>/dev/null || true; tar -C /data -xzf -; chown -R 10001:10001 /data' < "$absbackup/<file>"` for gateway/rust; for Ollama omit chown (image runs as root; extracted files root-owned). Restart previously running containers, wait healthy; print summary; trap restart on failure.
- Stub test `scripts/test_backup_restore.sh`: temp bin with fake `docker` (records invocations/log; handles compose ps/inspect fields/stop/start/inspect health; for helper `docker run` calls: for tar-to-stdout backup commands emits deterministic tar-like bytes or copies fixture bytes, for stdin validation/extract commands consumes stdin to a temp log, and for failure injection exits nonzero) plus fake/fixture checksums; tests:
  - backup dry-run no docker stop/start, no file created;
  - backup without --yes non-TTY fails; with --yes stops only running services, invokes tar helper for gateway/rust(/ollama), writes manifest format/checksums/volumes/services_running, restarts only previously running;
  - backup failure during archive restarts previously running and leaves non-zero;
  - restore validation rejects missing manifest/wrong format/checksum mismatch/byte mismatch/corrupt tar before any `docker stop`;
  - restore aborts before stop when current discovered volume names differ from manifest (e.g., recreated/renamed project or missing ollama volume) with explicit error;
  - restore with --yes validates/compares volumes then stops/extracts/restarts only previously running, passes chown 10001, no `down -v` string in docker log;
  - `--project custom` and `COMPOSE_PROJECT_NAME=custom` are forwarded as `-p custom` (and `--project-directory` points at repo root) in compose discovery invocations;
  - `restore --dry-run` no stop/start/extract;
  - confirmation non-TTY without --yes fails;
  - help flags.
- [ ] **Step 1: Write failing stub tests** `bash scripts/test_backup_restore.sh`.
- [ ] **Step 2: Run failing test** (scripts missing).
- [ ] **Step 3: Implement** bash scripts with robust quoting/error handling (`--project`/`COMPOSE_PROJECT_NAME`, `--project-directory`, current-vs-manifest volume match, streaming stdin/stdout helpers, Python manifest handling); docs section 12 updates (keep manual commands as reference; note backup stops gateway/engine, requires Python 3 for manifest, excludes .env/ollama default, restore requires --yes/checksum verification, `--project` usage, PowerShell real mounts manual/stub-only).
- [ ] **Step 4: Verify** stub tests, shellcheck if available, `git diff --check`.
- [ ] **Step 5: Commit:** `git add scripts/backup.sh scripts/restore.sh scripts/test_backup_restore.sh docs/OPERATIONS.md docs/USAGE.md && git commit -m "feat(ops): add validated backup and restore scripts"`.

---

### Task 9: Backup and restore scripts (PowerShell) with stub tests

**Files:**
- Create: `scripts/backup.ps1`, `scripts/restore.ps1`
- Create: `scripts/test_backup_restore.ps1`
- Modify: `docs/OPERATIONS.md` (PowerShell examples)

**Interfaces:**
- PowerShell mirror of Task 8 behavior/CLI:
  - `backup.ps1` params `[string]$Output`, `[string]$Project`, `[switch]$IncludeOllama`, `[switch]$DryRun`, `[switch]$Yes`; `restore.ps1` params `[Parameter(Mandatory=$true)][string]$From`, `[string]$Project`, `[switch]$DryRun`, `[switch]$Yes` (invalid values reject with clear errors).
  - Project resolution: `-Project` if set else non-empty `COMPOSE_PROJECT_NAME`, passed as `-p` with `--project-directory`; same compose discovery, current-vs-manifest volume match abort in restore, stop/start/wait-health, trap/finally restart, chown 10001, no `.env` backup, no `down -v`.
  - Uses `Get-FileHash -Algorithm SHA256`, `[System.IO.FileInfo].Length`; native `ConvertTo-Json`/`ConvertFrom-Json` (depth 10) for manifest (no Python dependency).
  - Per design §8.4, PowerShell helpers use a bind-mounted backup directory rather than binary stdin/stdout pipelines: resolve absolute host dir with `[System.IO.Path]::GetFullPath`; convert backslashes to forward slashes for Docker (`$bind = $absDir -replace '\\','/'`, e.g., `C:/.../backup`) and pass `-v "${bind}:/backup"` with `--user 0` and gateway image; backup helper writes `/backup/<file>.tar.gz` via `tar -C /data -czf /backup/<file>.tar.gz .`; validation uses `tar -tzf /backup/<file>.tar.gz`; restore helper runs `sh -c 'rm -rf /data/* ...; tar -C /data -xzf /backup/<file>.tar.gz; chown -R 10001:10001 /data'` (omit chown for Ollama). Docker Desktop maps host output files to the user on Windows; tests use stub docker without real mounts, and docs state Bash/Ubuntu Docker E2E is the reference (PowerShell real mounts manually validated/stubbed only in CI).
- Stub tests `scripts/test_backup_restore.ps1` (run on Ubuntu pwsh, Windows pwsh, and Windows PowerShell 5.1): create temp `docker`/`docker.cmd` stub script/executable matching existing setup test harness style (stub records args and handles compose ps/inspect/run/stop/start/health; for helper script args create mock archive files/checksums); cover same scenarios as Task 8 (dry-run, confirmation, checksum mismatch abort before stop, volume mismatch abort, `-Project`/`COMPOSE_PROJECT_NAME` forwarding, forward-slash bind mount arg assertion, stop/start order/running-only, manifest format/checksums, no down -v, help/param errors). Keep script PowerShell 5.1-compatible (no ternary/null-coalescing/`??` operators, no PS7-only params); use native JSON.
- [ ] **Step 1: Write failing tests** `scripts/test_backup_restore.ps1`.
- [ ] **Step 2: Run failing test** (`pwsh -NoProfile -File` and Windows PowerShell if available).
- [ ] **Step 3: Implement** backup.ps1/restore.ps1; update docs PowerShell examples.
- [ ] **Step 4: Verify** tests on pwsh (and Windows if available), `git diff --check`.
- [ ] **Step 5: Commit:** `git add scripts/backup.ps1 scripts/restore.ps1 scripts/test_backup_restore.ps1 docs/OPERATIONS.md && git commit -m "feat(ops): add PowerShell backup and restore scripts"`.

---

### Task 10: Backup/restore E2E in Docker smoke CI

**Files:**
- Modify: `.github/workflows/ci.yml` (smoke job steps after existing smoke test before cleanup)
- Modify: `docs/OPERATIONS.md` (E2E behavior/notes)

**Interfaces:**
- Consumes: dev Compose demo stack running in smoke job; scripts from Tasks 8/9.
- Produces: CI E2E validating real archive/restore against non-root/read-only stack.

- [ ] **Step 1: Add CI step** in `smoke` job:
  - `bash scripts/smoke.sh` already creates/deletes `smoke-*` doc; use dedicated docs:
    - Ingest JSON doc `backup-doc` via curl into `/v1/ingest` (201).
    - Run `bash scripts/backup.sh --output "$RUNNER_TEMP/rag-backups" --yes`; capture backup directory path newest.
    - Ingest second doc `after-backup-doc` via curl (201); assert appears in `/v1/documents/after-backup-doc` 200.
    - Run `bash scripts/restore.sh --from "$backup_dir" --yes`; wait; assert `/healthz` 200, `/api/health` ok, `/v1/documents/backup-doc` 200, `/v1/documents/after-backup-doc` 404, and a `POST /v1/query` with `{"question":"<unique token in backup-doc>","mode":"bm25","top_k":5}` returns sources containing `backup-doc` (verifies Rust index restoration, not just H2 metadata).
  - On failure print backup directory listing and manifest summary (no secrets; manifest has only volume names/checksums/timestamps); existing cleanup always step; timeout sufficient.
- [ ] **Step 2: Validate locally** compose config/YAML and workflow YAML syntax only; do NOT run Docker E2E locally (disk constraint)—CI smoke job is the E2E gate; record this deferral; `git diff --check`.
- [ ] **Step 3: Commit:** `git add .github/workflows/ci.yml docs/OPERATIONS.md && git commit -m "ci: validate backup and restore on docker smoke stack"`.

---

### Task 11: Gateway soak harness, tests, and nightly workflow

**Files:**
- Create: `scripts/soak_test.py`
- Create: `scripts/test_soak.py`
- Create: `.github/workflows/nightly.yml`
- Modify: `.github/workflows/ci.yml` (run soak harness unit tests in Python job)
- Modify: `docs/OPERATIONS.md`, `README.md`/`docs/USAGE.md` (soak usage and existing `RAG_RATE_LIMIT_*` overrides; no `.env.example` changes required)

**Interfaces:**
- `scripts/soak_test.py` stdlib only (`argparse`, `urllib.request`, `threading`, `time`, `json`, `statistics`, `uuid`, `signal`):
  - CLI per design §8.5: `--base-url`, `--api-key` (or `RAG_API_KEY` env), `--duration` >0 default 30, `--concurrency` >0 default 4, `--interval` ≥0 default 0.2, `--ingest-every` ≥1 default 5, `--max-error-rate` 0..1 default 0.01, `--max-p95-ms` >0 default 2000, `--json-report PATH`, `--no-ingest`. Validate args (exit 2/1 with clear message; zero duration/concurrency rejected).
  - HTTP helper using `urllib.request` with fixed 10s timeout, adds `Authorization: Bearer` if key present, `Content-Type: application/json` for POST; returns status; never logs/prints key or headers; handles `HTTPError` status and `URLError`/timeout as error.
  - Worker loop until shared deadline event: cycle counter; each cycle GET `/v1/health` (expect 200 and body status "ok"), POST `/v1/query` JSON `{"question":"soak-no-match-zzz","mode":"bm25","top_k":5}` expect 200; if ingest enabled and cycle % ingest_every == 0: POST `/v1/ingest` JSON `{"text":"soak document <id> unique token <id>","filename":"soak-<id>.md","doc_id":"<id>"}` expect 200/201, GET `/v1/documents/<id>` expect 200, DELETE `/v1/documents/<id>` expect 204; record each request latency/status/ok; on delete failure queue cleanup at end best-effort. Sleep interval (interruptible via stop event; skip sleep after deadline). Use unique run id short uuid; doc_id pattern safe `soak-<8hex>-<worker>-<n>` (≤64 chars).
  - Results/JSON report schema pinned: top-level `config` (base_url, duration, concurrency, interval, ingest_every, thresholds; never api_key), `generated_at` UTC, `summary` (total_requests, cycles, errors, error_rate, rps, p50_ms, p95_ms, p99_ms, status_counts map), and `by_endpoint` map of method+path-template (e.g., `GET /v1/health`, `POST /v1/query`, `POST /v1/ingest`, `GET /v1/documents/{id}`, `DELETE /v1/documents/{id}`) to `{requests, errors, p50_ms, p95_ms, p99_ms}`. Exit 0 iff total_requests > 0 and error_rate <= max_error_rate and overall p95_ms <= max_p95_ms; else exit 1 with summary printed. Write report atomically via tempfile + `os.replace`.
  - SIGINT: set stop event, join workers, print partial summary, exit 130 without writing a success report; no traceback.
- `scripts/test_soak.py` stdlib unittest + ThreadingHTTPServer fake gateway:
  - fake handles `/v1/health`, `/v1/query`, `/v1/ingest`, `/v1/documents/<id>` GET/DELETE tracking state/requests/authorization header; tests invoke `soak_test.py` as subprocess with `--duration 0.5 --concurrency 2 --interval 0 --ingest-every 2 --json-report tmp` against fake server: exit 0, report schema (`config`,`generated_at`,`summary`,`by_endpoint`) has requests/cycles/errors 0/percentiles, docs cleaned up (fake active docs empty), auth header sent and not in output/report; threshold failure tests: fake returns 500 for query or injects sleep > `--max-p95-ms` to exit nonzero; `--no-ingest` only health/query; `--api-key` not printed; argument validation; failed DELETE counts error and queues one cleanup attempt; KeyboardInterrupt path not required in subprocess test (unit-test stop event).
- CI pinned: Python job keeps `python -m unittest discover -s scripts -p "test_benchmark.py" -v` and adds explicit steps `python -m unittest discover -s scripts -p "test_soak.py" -v` and `python scripts/test_monitoring.py` (do not glob all `test_*.py`).
- Nightly workflow `.github/workflows/nightly.yml`: schedule cron daily e.g. `0 3 * * *`, workflow_dispatch; permissions contents read; job ubuntu-latest timeout 30m; checkout; **setup-python action (`actions/setup-python@v5`, python 3.12)**; start dev compose demo with high rate limit env (`RAG_RATE_LIMIT_QUERY_PER_MINUTE=10000`, `RAG_RATE_LIMIT_INGEST_PER_MINUTE=10000`, `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE=10000`, `GATEWAY_BIND=127.0.0.1`, `GATEWAY_PORT=8080`) `docker compose -f compose.yaml -f compose.dev.yaml up -d --build --wait --wait-timeout 300`; run `python scripts/soak_test.py --base-url http://localhost:8080 --duration 15 --concurrency 4 --json-report soak-report.json` directly (no smoke step in nightly); upload artifact `soak-report.json` always if exists; show logs on failure; cleanup `down -v --remove-orphans` always.
- Docs: OPERATIONS soak section with local commands, thresholds, raised rate limits needed (`RAG_RATE_LIMIT_*` env), nightly workflow description; link existing load_test.py/benchmarks.

- [ ] **Step 1: Write failing tests** `scripts/test_soak.py`.
- [ ] **Step 2: Run failing test** (`python -m unittest discover -s scripts -p "test_soak.py" -v` — currently no file/fail).
- [ ] **Step 3: Implement** `scripts/soak_test.py`, tests, CI step, nightly workflow, docs. (Note test uses stdlib python; script must not import third-party.)
- [ ] **Step 4: Verify** tests pass; validate workflow YAML; `git diff --check`.
- [ ] **Step 5: Commit:** `git add scripts/soak_test.py scripts/test_soak.py .github/workflows/ci.yml .github/workflows/nightly.yml docs/OPERATIONS.md README.md docs/USAGE.md && git commit -m "feat(ops): add gateway soak harness and nightly workflow"`.

---

### Task 12: Linux/Windows test matrix and cross-platform fixes

**Files:**
- Modify: `.github/workflows/ci.yml` (matrix for python/java/rust + setup/backup script test jobs + windows steps)
- Modify any cross-platform failing tests/code discovered while running on Windows (preserve assertions; document each fix in report)
- Modify: `docs/USAGE.md` section 13 (testing matrix), `docs/OPERATIONS.md` (CI overview)

**Interfaces:**
- CI matrix:
  - `python` job `strategy.matrix.os: [ubuntu-latest, windows-latest]`; run `uv run --frozen pytest -v` with `OPENCODE_SESSION_ID=""`, benchmark/soak/monitoring harness tests; working-directory commands compatible PowerShell (avoid multiline bash-only `env`? use `run:` single commands; set shell appropriately).
  - `java` job matrix os both; setup-java 21 temurin cache maven; run `sh ./mvn-retry.sh test` with `shell: bash` (Git Bash available on windows-latest); ensure `mvn-retry.sh` line endings/executable via `sh`.
  - `rust` job matrix os both; `dtolnay/rust-toolchain@1.85.0`, rust-cache, `cargo test --locked`.
  - `scripts` job matrix include:
    - ubuntu-latest bash: `bash scripts/test_mvn_retry.sh`, `bash scripts/test_setup.sh`, `bash scripts/test_backup_restore.sh`, `python scripts/test_monitoring.py`
    - ubuntu-latest pwsh: `pwsh -NoProfile -File scripts/test_setup.ps1`, `pwsh -NoProfile -File scripts/test_backup_restore.ps1`
    - windows-latest pwsh: same two PowerShell test scripts
    - windows-latest **Windows PowerShell 5.1** (`shell: powershell`, mandatory): same two PowerShell test scripts to prove 5.1 compatibility; scripts must be written 5.1-compatible (no PS7-only syntax).
  - Keep compose-config/smoke/ollama-smoke/backup E2E Ubuntu-only.
  - Set `timeout-minutes` each job; PR concurrency from front 1 preserved.
- Cross-platform fixes: run the full suites on Windows host locally to discover path/CRLF/temp-dir issues (Python setup tests are already Windows-capable; Java `FileSignatureValidator`/multipart temp paths and Rust temp/path tests are candidates); fix code/tests preserving each assertion. Note actual Linux CI results; do not push.
- Docs testing matrix table (Linux Ubuntu Docker E2E + all units; Windows unit tests + PowerShell scripts, no Docker E2E).

- [ ] **Step 1: Update CI matrix/jobs**; run locally on Windows host: Python `uv run --frozen pytest -v` (from ai-python) or available interpreter, Java `sh ./mvn-retry.sh test` (if Maven available), Rust `cargo test --locked`, PowerShell setup/backup tests (`pwsh` and `powershell` if installed), Bash tests via Git Bash if available; collect failures.
- [ ] **Step 2: Fix cross-platform failures** with targeted TDD/tests (no weakening); repeat local runs.
- [ ] **Step 3: Verify** `git diff --check`; validate workflow YAML; record local evidence + note CI-only Linux/Docker verification remaining.
- [ ] **Step 4: Update docs** testing/dev sections.
- [ ] **Step 5: Commit:** `git add .github/workflows/ci.yml ... docs && git commit -m "ci: add Linux/Windows unit test matrix"`.
