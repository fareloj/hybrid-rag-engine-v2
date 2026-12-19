# Front 3D — OpenAI Compatibility, Configurable CORS, and SSE Streaming Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add opt-in CORS allowlist, OpenAI-style `/v1/embeddings`, `/v1/chat/completions` (sync + SSE), `/v1/models` with OpenAI error bodies, plus SSE streaming for `/v1/query` backed by streaming generation in ai-python.

**Architecture:** `CorsProperties`/Spring `CorsFilter` plus local-origin guard integration; `OpenAiController`/validation/error envelope mapping over existing orchestrator/ai-python; Python `LlmClient.generate_stream` + `/generate/stream` SSE protocol; Java `AiPythonClient.streamGenerate` consumes that SSE and controllers emit `/v1/query` or OpenAI SSE via `StreamingResponseBody`.

**Tech Stack:** Spring MVC filters/StreamingResponseBody/MockMvc/MockWebServer, FastAPI StreamingResponse/httpx streaming, Jackson/Pydantic.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (section 7 and 10)

## Global Constraints

- English content/docs; preserve existing `/v1/query` non-stream JSON, `/v1/ingest`, documents, legacy `/api`, UI, auth/tenant/RBAC, and CORS-disabled default (no CORS headers).
- Gateway API keys never reach ai-python/Ollama; no new external dependencies beyond existing httpx/FastAPI/Spring; SSE errors sanitized, no secrets/bodies logged.
- Exact protocol shapes/statuses/headers from design §7; tenant-scoped retrieval; propagate `X-Request-Id` header on all AI calls (including streaming) from MDC when present, matching front 4's structured log contract; keep non-stream compatibility.
- TDD; local commits only; full affected Python/Java suites + `git diff --check`.
- Cross-model workflow: coordinator owns dispatch; implementers/reviewers must not dispatch subagents; every agent runs Muse Ember 1.1 or DeepSeek V4.1 Flash 1214 at max effort; DeepSeek-authored work reviewed by Ember and Ember-authored work by DeepSeek per `AGENTS.md`.

## Review Focus

- CORS preflight from allowed origins bypasses auth and returns configured headers; actual error responses (401/403/429) from filters include CORS headers; disallowed/missing origins get no CORS headers; local exposure Host/Origin guard still blocks non-allowlisted origins/evil Host; config validation rejects malformed origins/wildcards/empty tokens.
- OpenAI validation rejects unsupported fields/content arrays/tools/dimensions/base64 with 400 OpenAI error envelope; 401/403/429/5xx also use OpenAI envelope only on OpenAI paths; `/v1/query` keeps RFC 9457.
- Streaming handles chunk boundaries/malformed SSE/mid-stream upstream errors/missing keys; zero-hit query streams fallback answer; non-stream behavior byte/shape compatible; streaming thread restores/cleans MDC; client disconnect/interrupt releases resources without hanging tests.
- Tenant isolation applies to embeddings/chat/models context; no cross-tenant document content leaks; OpenAI chat ignores history except last user message and documents subset clearly.

---

### Task 1: Configurable CORS

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/CorsProperties.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/RagCorsFilter.java` (OncePerRequestFilter + Spring `DefaultCorsProcessor` subclass writing ProblemDetails on rejection)
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/CorsConfig.java`
- Modify: `gateway-java/src/main/resources/application.yml` (`rag.cors.allowed-origins`, `rag.cors.max-age-seconds`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java` (enable properties)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/LocalExposureGuardFilter.java`
- Create tests: `CorsPropertiesTest`, `CorsFilterIntegrationTest`; update `SecurityFiltersTest` constructors if needed.

**Interfaces:**
- `@ConfigurationProperties(prefix="rag.cors") record CorsProperties(String allowedOrigins, long maxAgeSeconds)`:
  - `allowedOrigins`: null/blank → empty set; otherwise comma-separated trimmed entries; reject empty entries (`a,,b`), `*`, non-http/https, missing host, path (`/`), query, fragment, userinfo, whitespace/control. Parse each origin with `java.net.URI` plus explicit authority validation that preserves bracketed IPv6 literals (e.g. `http://[::1]:3000`): require scheme `http|https`, non-empty host (including `[::1]`), optional numeric port 1–65535 (preserve explicit port; no implicit default port rewriting), empty raw path/query/fragment/userinfo; normalize scheme and host lowercase (including hex inside brackets) while preserving brackets/port; dedupe; methods `Set<String> allowedOriginSet()`, `boolean allowsOrigin(String origin)` (trim + lowercase compare; null/blank false). Tests include IPv6 `http://[::1]:3000` allowed and malformed brackets rejected.
  - `maxAgeSeconds`: yml default `${RAG_CORS_MAX_AGE_SECONDS:600}` when env missing; if bound value is outside `[0, 86400]` (negative or >86400) throw IllegalArgumentException at startup; `0` is valid; **no silent fallback default for invalid bound values**.
- `CorsConfig` registers `RagCorsFilter` as a `FilterRegistrationBean<RagCorsFilter>` at order `Ordered.HIGHEST_PRECEDENCE + 5` **only when allowlist is non-empty** (or registers disabled filter); Spring `UrlBasedCorsConfigurationSource` for `/**` with Spring `CorsConfiguration` exact header/method lists from design §7.1, allowCredentials false, maxAge configured. Custom `DefaultCorsProcessor` overrides rejection to call `ProblemDetails.write` with 403 `forbidden_origin` detail `"Origin is not allowed."` (OpenAI envelope on OpenAI paths via existing `ProblemDetails`); never emits Spring's bare 403 text. Empty allowlist means no filter registered and no CORS headers.
- `RagCorsFilter` order +5 runs after RequestContextFilter, before `JsonBodyLimitFilter` (+10), `LocalExposureGuardFilter` (+20), `AuthFilter` (+30), and filters registers; preflight handled before inner filters; actual responses get CORS headers including filter-generated 401/403/413/429.
- `LocalExposureGuardFilter` injects `CorsProperties`; existing 2-arg constructor `(SecurityProperties, ObjectMapper)` remains as compatibility constructor using empty allowlist; Spring uses 3-arg `(SecurityProperties, ObjectMapper, CorsProperties)`. Origin check allows if same-origin as before OR `corsProperties.allowsOrigin(origin)`. Host check unchanged.

- [ ] **Step 1: Write failing tests:**
  - `CorsPropertiesTest`: valid list normalization/dedupe; reject wildcard, trailing path, bad scheme, userinfo, empty item, bad max age >86400/negative; maxAge 0 accepted; blank origins allowed; missing yml maxAge default verified in Spring context.
  - `CorsFilterIntegrationTest` (`@SpringBootTest`/MockMvc properties with allowlist `http://localhost:3000,https://app.example` plus auth key/exposure to test filters):
    - Preflight `OPTIONS /v1/query` with `Origin: http://localhost:3000`, `Access-Control-Request-Method: POST`, `Access-Control-Request-Headers: Authorization,Content-Type` returns 2xx with `Access-Control-Allow-Origin`, methods/headers, max-age; no auth required and no body-limit/local-guard rejection.
    - Actual GET/POST with allowed origin has ACAO + exposed headers; filter errors 401 (AuthFilter missing key), 403 (LocalExposureGuard/Policy), 413 (JsonBodyLimitFilter oversize), 429 (rate limit) include ACAO when origin allowed.
    - Disallowed origin preflight/actual returns 403 ProblemDetails `forbidden_origin` `"Origin is not allowed."` without ACAO; on `/v1/chat/completions`/`/v1/embeddings`/`/v1/models/...` returns OpenAI error envelope; evil Host in local exposure still 403 even if Origin allowlisted.
    - Default context (no allowed origins) emits no `Access-Control-Allow-Origin` (existing V1OpenApiTest remains green).
    - Local exposure Origin equal allowlist passes LocalExposureGuardFilter (not 403 forbidden_origin).
- [ ] **Step 2: Run failing tests** in `gateway-java`.
- [ ] **Step 3: Implement** properties/validation/config/filter/guard, yml; adjust object mapper filter error handling if needed (ensure CORS headers on filter errors).
- [ ] **Step 4: Verify** full Java tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(gateway): add configurable CORS allowlist"`.

---

### Task 2: ai-python embedding usage metadata and gateway DTO

**Files:**
- Modify: `ai-python/app/llm_client.py` (`EmbedResult.usage`, cloud/ollama extraction)
- Modify: `ai-python/app/main.py` (`EmbedResponse.usage`)
- Modify: `ai-python/tests/test_api.py`, `test_llm_client.py`, `test_ollama_embeddings.py`, `test_provider_config.py` as needed
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/Dtos.java` (`EmbedResponse` optional `Map<String,Object> usage` + 3-arg constructor overload)
- Modify gateway tests (client/orchestrator constructors)

**Interfaces:**
- Python `EmbedResult(vectors, model, dim, usage: dict[str,int] | None = None)`; `EmbedResponse.usage: dict[str, int] | None = None`.
- Cloud embed: if upstream batch JSON `usage` is dict with integer (not bool) non-negative `prompt_tokens` and `total_tokens`, sum valid batch counts into usage; malformed/missing usage in a batch is ignored (do not fail embedding); if no valid batch usage exists, usage is None. Ollama: for each `/api/embed` response with non-negative int (not bool) `prompt_eval_count`, sum into prompt/total tokens; missing/malformed per-batch counts ignored; if no valid counts exist anywhere, usage is None. Demo `usage=None`. Empty texts returns usage None.
- Gateway `Dtos.EmbedResponse(List<List<Double>> vectors, String model, int dim, Map<String,Object> usage)` with 3-arg constructor `this(vectors, model, dim, null)`; Jackson ignores missing usage in old tests.

- [ ] **Step 1: Write failing tests:**
  - Python: cloud usage summed across 2 batches, malformed usage ignored (embedding still succeeds), demo/empty usage None, Ollama `prompt_eval_count` mapping/sum, boolean/negative rejected from usage; endpoint response includes `"usage": {...}`/`null`.
  - Java: `Dtos.EmbedResponse` deserializes usage map/null; existing tests compile; client roundtrip MockWebServer includes usage.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** Python helper/mapping/response and Java DTO; update existing tests only for additive assertions.
- [ ] **Step 4: Verify** Python suite `uv run --frozen pytest -v`, Java tests, `git diff --check`.
- [ ] **Step 5: Commit:** `git add ai-python gateway-java && git commit -m "feat(embed): expose optional token usage metadata"`.

---

### Task 3: ai-python streaming generation endpoint

**Files:**
- Modify: `ai-python/app/llm_client.py` (`StreamEvent`, `check_generate_ready`, `generate_stream`)
- Modify: `ai-python/app/main.py` (`POST /generate/stream`)
- Create: `ai-python/tests/test_generate_stream.py`; adjust existing tests if needed

**Interfaces:**
- Dataclass `StreamEvent` frozen:
  `kind: str` (`"delta"|"done"|"error"`), `text: str = ""`, `model: str | None = None`, `usage: dict[str, Any] | None = None`, `status: int | None = None`, `message: str | None = None`.
- `LlmClient.check_generate_ready() -> None`: demo returns immediately; cloud raises `MissingApiKeyError` if no `llm_api_key` (same message style as generate).
- `async def generate_stream(self, question: str, chunks: list[ChunkInput]) -> AsyncIterator[StreamEvent]`:
  - demo: full `demo_generate` answer sliced into 32-char non-empty deltas; then one `done` with `model=DEMO_TEXT_MODEL`, `usage=None`. (For empty answer emit no deltas then done.)
  - cloud: build same payload as `generate` + `"stream": true` + `"stream_options": {"include_usage": true}`; use `self._client_scope()` and `client.stream("POST", self._settings.chat_url, headers=..., json=payload)` with headers identical to `_post_json` (`Authorization`, `Content-Type`, `User-Agent`, `x-opencode-session`).
    - transport `httpx.HTTPError` → yield single error event `status=503`, `message="Chat completion streaming service is unavailable."` (sanitized).
    - HTTP >=400 → read response body safely, extract detail via `_extract_error_detail`, sanitize with settings, yield error `status=response.status_code`, `message=sanitized`; preserve upstream status; tests check sanitized secrets and detail.
    - parse lines: strip `\r`; ignore empty/comment/event lines; process lines starting `data:`; trim; `[DONE]` ends the stream successfully and is required before `done`; EOF before `[DONE]` → error event 502 `"Chat completion streaming API ended unexpectedly."` and no done; parse JSON; if not dict → error event 502 `"Chat completion streaming API returned malformed data."`; `choices` must be list; empty list is allowed only when `usage` is a valid dict (OpenAI final `stream_options.include_usage` chunk), otherwise malformed; for non-empty choices, first must be dict; absent `delta` is treated as an empty dict, non-dict non-null `delta` is malformed; `content` missing or JSON `null` is skipped (common providers send null deltas); non-null non-string content → malformed error 502; yield delta event for non-empty content; update resolved model from chunk `model` only when it is a non-empty string (empty string or missing keeps prior/configured model; non-string → error 502); capture `usage` when dict containing integer non-bool non-negative `prompt_tokens`/`completion_tokens`/`total_tokens`; malformed usage is ignored and keeps previous valid usage; after loop, only if `[DONE]` was seen, emit done event with resolved (non-empty updates only) or configured model and captured usage (if dict else None). Never yield done after error; return immediately on error.
  - Reuse sanitization; no secrets in messages.
- FastAPI `POST /generate/stream`:
  - request `GenerateRequest`; call `client.check_generate_ready()` catching `MissingApiKeyError` → HTTPException 503 detail (same as `/generate`); no `DemoModeUnsupportedError` here.
  - return `StreamingResponse(_events(), media_type="text/event-stream", headers={"Cache-Control":"no-cache","X-Accel-Buffering":"no"})`.
  - `_events()` async generator iterates `client.generate_stream(...)`; serialize each event as compact JSON (`json.dumps(..., ensure_ascii=False, separators=(",", ":"))`) into `data: <json>\n\n` with payload fields: delta → `{"type":"delta","text":...}`; done → `{"type":"done","model":...,"usage":...}` (include usage key with null if None); error → `{"type":"error","status":...,"message":...}`.
- Tests: demo response stream join of delta texts equals non-stream `/generate` answer and ends done; headers content type `text/event-stream`, `Cache-Control`, `X-Accel-Buffering`; cloud mock SSE (via respx or MockTransport) asserts request payload includes `"stream": true` and `"stream_options": {"include_usage": true}`, covers role-only chunk, `delta: {"content": null}` skipped chunk, content chunks, final `choices: []` usage chunk with model/usage, `[DONE]`; EOF without `[DONE]` yields 502 error event `"Chat completion streaming API ended unexpectedly."` and no done; empty `model` string does not override/falsely set resolved model (falls back configured); malformed JSON/shape/non-string non-null content error event; HTTP 429/503 detail sanitized; transport timeout error event 503; missing key returns 503 JSON before stream; empty chunks 422; secret key not in output/log; multiple chunks split across line boundaries handled by aiter_lines; usage missing stays null.

- [ ] **Step 1: Write failing tests** (`test_generate_stream.py` with respx streaming or httpx MockTransport async stream; FastAPI TestClient streaming `.iter_lines()`).
- [ ] **Step 2: Run failing tests** in `ai-python`.
- [ ] **Step 3: Implement** StreamEvent/check/generate_stream and endpoint; ensure existing `/generate` unchanged; update `client.aclose` still works.
- [ ] **Step 4: Verify** `uv run --frozen pytest -v` (record count), existing provider tests; `git diff --check`.
- [ ] **Step 5: Commit:** `git add ai-python && git commit -m "feat(python): add SSE streaming generation endpoint"`.

---

### Task 4: Gateway OpenAI error envelope, `/v1/embeddings`, `/v1/models`

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiErrors.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiValidation.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiController.java` (embeddings + models; chat added Task 6; endpoints can share controller)
- Create: `gateway-java/src/main/java/com/ragv2/gateway/model/OpenAiDtos.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/ProblemDetails.java` (route OpenAI paths to OpenAI JSON error for `write` and `responseEntity`)
- Create tests: `OpenAiErrorEnvelopeTest`, `OpenAiEmbeddingsModelsTest`, `OpenAiValidationTest`; update `V1OpenApiTest` later.

**Interfaces:**
- `OpenAiErrors.isOpenAiPath(String path)` true for exact `/v1/embeddings`, `/v1/chat/completions`, and `/v1/models` or paths starting `/v1/models/` (unknown model subpaths get OpenAI error envelope).
- Error map: `{"error":{"message":detail,"type":type,"param":null,"code":code}}`; type mapping: 429 `rate_limit_error`; >=500 `server_error`; else `invalid_request_error`. `ProblemDetails.write`/`responseEntity` check path from request (strip context path); for OpenAI path use `Content-Type: application/json` (not problem+json), body from OpenAiErrors, status/headers preserved; all existing ProblemDetails fields/responses unchanged for other paths. All filters that write errors via ProblemDetails (Auth, RateLimit, LocalExposureGuard, RagCorsFilter rejection) therefore produce the OpenAI envelope on OpenAI paths; RagCorsFilter is ordered before body-limit/auth so no CORS rejection bypasses this.
- `OpenAiDtos`:
  - `record EmbeddingData(String object, int index, List<Double> embedding)`
  - `record EmbeddingResponse(String object, List<EmbeddingData> data, String model, @JsonInclude(NON_NULL) Map<String,Object> usage)`; JSON property names snake_case inside usage map from ai-python (already snake_case); usage omitted when null.
  - `record ModelEntry(String id, String object, long created, @JsonProperty("owned_by") String ownedBy)`
  - `record ModelList(String object, List<ModelEntry> data)`
  - Chat records are added in Task 6 (not in this task).
- `OpenAiValidation`:
  - `EmbeddingInput parseEmbeddingRequest(JsonNode body)` record `EmbeddingInput(List<String> inputs, String model)`; fields allowed `model,input,encoding_format,dimensions,user`; unknown error `"Unknown field '<safe>' is not allowed."` (same safe field pattern), null optional fields treated as absent: `input` required string or array of non-empty/non-blank strings (`"Field 'input' must be a non-empty string or array of non-empty strings."` if string blank or any item not non-empty non-blank string), array length 1..256 (`"Too many embedding inputs. Maximum is 256."`), model optional string 1..128 (non-null; null = absent) else error; `encoding_format` non-null non-string → `"Field 'encoding_format' must be a string."`; non-null string != `"float"` → `"encoding_format '<safe>' is not supported; use 'float'."` with `safe = strip ISO control chars, truncate to 32 chars` (never echo raw control/long value); dimensions if non-null error `"dimensions is not supported by this embedding model."`; user if non-null string ≤256 else error.
  - Shared safe-field helper for Task 6 chat validation; throw `IllegalArgumentException` → ApiExceptionHandler -> 400 OpenAI envelope via ProblemDetails.
- `OpenAiController`:
  - `@RestController` with methods:
    - `@PostMapping("/v1/embeddings") ResponseEntity<OpenAiDtos.EmbeddingResponse> embeddings(@RequestBody JsonNode body, HttpServletRequest request)`:
      validate -> `AiPythonClient.embed(inputs)`; validate response vectors non-null/count equals inputs count and each vector non-empty (ai-python validates dims); mismatch/null throws `UpstreamServiceException(502, "ai-python", "Embedding response did not match request.")`; build data index/object/embedding vectors in input order; response object `"list"`; model = response.model nonblank else request model nonblank else `"ragv2"`; usage map = response.usage when non-null and non-empty else null; return 200.
    - `@GetMapping("/v1/models") OpenAiDtos.ModelList models()`: best-effort `aiPythonClient.health()` (catch exceptions/Map null/status unreachable); extract `embedding_model`, `text_model` strings nonblank; list `ragv2` first then unique nonblank embedding/text (skip if equals `"ragv2"`); each `created=0`, `owned_by="hybrid-rag-engine-v2"`; if client throws still return ragv2.
      Permission read via policy.
- Tests:
  - Error envelope across endpoints: 400 validation, 401 invalid auth, 403 read-only key POST `/v1/embeddings`/`/v1/chat/completions` OpenAI envelope (`/v1/models` read key allowed), unknown `/v1/models/foo` 404 OpenAI envelope vs unknown `/v1/unknown` RFC 9457, `/v1/embeddings` 429 rate limit uses OpenAI envelope + CORS if configured, `/v1/query` 400 stays ProblemDetails.
  - Validation/endpoint tests with mocked AiPythonClient: string input, array inputs order/index, usage present/omitted via JSON path, model resolution, upstream count mismatch 502, invalid fields cases, max 256, unknown fields; models list with health models/dedup/unreachable; auth roles; X-Request-Id preserved.
- [ ] **Step 1: Write failing tests** above.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** OpenAiErrors/ProblemDetails integration, validation, DTOs, controller embeddings/models, tests; keep existing routes.
- [ ] **Step 4: Verify** Java full suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(api): add OpenAI error envelope, embeddings and models endpoints"`.

---

### Task 5: Gateway streaming client, orchestrator retrieval/query outcome, `/v1/query` SSE

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/AiPythonClient.java` (`StreamHandler`, `streamGenerate`, direct exchange error translation helper)
- Create: `gateway-java/src/main/java/com/ragv2/gateway/controller/StreamClientDisconnectedException.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java` (`RetrievalResult`, `retrieve`, `queryWithUsage`, `QueryOutcome`, `streamAnswer` helper)
- `gateway-java/.../model/Dtos.java`: no changes required (keep public response shapes unchanged; `QueryOutcome` is internal to `RagOrchestrator`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/V1Dtos.java` (`QueryRequest` add `Boolean stream`; response records unchanged)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Validation.java` (allow `stream`, boolean validation)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java` (query returns `ResponseEntity<?>`, sync unchanged body, stream SSE)
- Modify: `gateway-java/src/main/resources/application.yml` (`spring.mvc.async.request-timeout: ${RAG_STREAM_TIMEOUT_MS:180000}`)
- Create tests: `AiPythonClientStreamTest` (MockWebServer SSE), `V1QueryStreamTest`; update `QueryRequest` constructor tests/`V1ValidationTest`/`V1ApiTest`/`RagOrchestratorTest`.

**Interfaces:**
- `AiPythonClient`:
  ```java
  public interface StreamHandler {
      void onDelta(String text);
      void onDone(String model, Map<String, Object> usage);
  }
  public void streamGenerate(String question, List<Dtos.GenerateChunk> chunks, StreamHandler handler)
  ```
  Uses `RestClient.post().uri("/generate/stream").contentType(APPLICATION_JSON).accept(TEXT_EVENT_STREAM).body(new Dtos.GenerateRequest(question, chunks)).exchange((req,res) -> { ... })` (or equivalent using injected RestClient) so MockWebServer constructor works.
  - **Exchange error path pinned:** `exchange` does not throw `RestClientResponseException`; if status non-2xx, read body bytes (bounded, e.g., 64 KiB) as UTF-8, extract `detail` from JSON with existing Jackson logic or fall back to status text/body snippet, and construct `UpstreamServiceException(statusCode.value(), SERVICE, detail)` directly via a new `translateStatus(int status, String raw, String statusText)` helper shared with `translate(RestClientResponseException)`. No call to `translate(RestClientResponseException)` in exchange mode.
  - 2xx: read body as `InputStream`/`BufferedReader` UTF-8 line by line; parse `data:` lines (ignore blank/other); JSON parse with Jackson; `type=delta` text string → `onDelta`; `type=done` model nullable string/usage map → `onDone`; `type=error` status int/message string → throw `UpstreamServiceException(status or 502, "ai-python", message)`; malformed JSON/line/unknown type → throw 502 `"Streaming generation API returned malformed data."`; EOF without done/error → throw 502 `"Streaming generation API ended unexpectedly."`; call `onDone` exactly once on success; no logging of content/secrets.
  - **Disconnect contract pinned:** define `com.ragv2.gateway.controller.StreamClientDisconnectedException extends RuntimeException` (constructors for message/cause). Controllers wrap writes to the response `OutputStream` in a helper that catches `IOException` and throws `StreamClientDisconnectedException`; `StreamHandler` callbacks may throw runtime exceptions. `streamGenerate` invokes callbacks directly without a broad catch: let `StreamClientDisconnectedException` (and any handler runtime exception) propagate unchanged; translate only client parse/transport/upstream-error paths into `UpstreamServiceException`. Controllers catch `StreamClientDisconnectedException` first and return silently (no error SSE chunk/`[DONE]`/error event) as client disconnect; log at debug/info without payload. Propagate `X-Request-Id` header from MDC when present (front 4 Task 4 completes/asserts propagation).
- `RagOrchestrator`:
  - Add internal `record RetrievalResult(String question, String mode, List<Dtos.SearchHit> hits, List<Dtos.SourceCitation> sources, long embedMs, long searchMs)`; `public RetrievalResult retrieve(String tenantId, Dtos.QueryRequest request)` contains existing validation/topK/mode/docIds/embed/search logic (all 3B filters/weights/rerank forwarded) and returns sources/hits even if empty; does NOT call generate.
  - `record QueryOutcome(Dtos.QueryResponse response, Map<String,Object> usage)`; `public QueryOutcome queryWithUsage(String tenantId, Dtos.QueryRequest request)`: calls retrieve; if hits empty returns existing fallback QueryResponse/mode/sources empty/timings usage null; else builds genChunks and calls `aiPythonClient.generate`, returns response + generated.usage; existing `query(...)` delegates and returns response (public shape unchanged).
  - `public List<Dtos.GenerateChunk> generateChunks(RetrievalResult result)` helper; `public void streamAnswer(RetrievalResult result, AiPythonClient.StreamHandler handler)` calls `aiPythonClient.streamGenerate(result.question(), generateChunks(result), handler)`.
- `V1Validation.parseQueryJson`: allowed fields add `"stream"`; missing/JSON `null` treated as absent/false; if present non-null must boolean JSON (`isBoolean()`), non-boolean → `"Field 'stream' must be a boolean."`; `V1Dtos.QueryRequest` add `Boolean stream` (default false) and existing fields; all constructor usages updated.
- `V1Controller.query`:
  - signature `public ResponseEntity<?> query(@RequestBody JsonNode body, HttpServletRequest request)`; parse; identity tenant; `Dtos.QueryRequest internal` built from fields.
  - If not `Boolean.TRUE.equals(request.stream())`: call `orchestrator.query(tenantId, internal)`, return `ResponseEntity.ok(response)` (same JSON/status as before).
  - If stream true: call `orchestrator.retrieve(tenantId, internal)` synchronously (restoration/validation errors propagate normally before headers); capture `requestId = ProblemDetails.requestId(request)` and locals; return `ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("X-Accel-Buffering","no").body((StreamingResponseBody) out -> { ... })`, write UTF-8/flush:
    - Set MDC `request_id`; finally remove.
    - Write `event: sources\ndata: <mapper JSON {"mode":mode,"sources":sources}>\n\n`.
    - If hits empty: write one `event: delta\ndata: {"text":"No relevant passages found in the indexed knowledge base to answer this question."}\n\n` then `event: done\ndata: {"model":null,"mode":mode,"usage":null}\n\n`; return.
    - Else write done after stream: call `orchestrator.streamAnswer(result, new StreamHandler(){ onDelta -> write event delta JSON {"text": text}; onDone -> write event done JSON {"model":..., "mode":..., "usage":...} } )`; output write helper wraps `IOException` in `StreamClientDisconnectedException`; catch `StreamClientDisconnectedException` first and return silently without writing error event (client disconnect), then catch `UpstreamServiceException`/RuntimeException during generation: write `event: error\ndata: {"code":"upstream_unavailable","detail":"Upstream generation failed."}\n\n` with disconnect exception swallowed again if socket dead (log sanitized class/request id, not secrets), flush; finally close/return. Use ObjectMapper for JSON escaping. Zero-hit fallback constant should match orchestrator fallback (extract shared constant in RagOrchestrator `NO_HITS_ANSWER`).
  - Pinned: if ai-python returns non-2xx before stream events (e.g., missing key 503), `streamGenerate` throws `UpstreamServiceException` inside the streaming lambda after HTTP 200 SSE headers were committed; controller catches it and emits the SSE error event per protocol (documented in OpenAPI/USAGE; tests assert).
- Tests:
  - `AiPythonClientStreamTest`: MockWebServer SSE delta chunks, done with usage/model; malformed JSON; error event with status/message; non-2xx JSON `detail` and plain-text/status fallback constructs `UpstreamServiceException` directly; missing done EOF → 502; handler throwing `StreamClientDisconnectedException` propagates unchanged (not converted to 502); header Content-Type; request body question/chunks; ensure handler callbacks order; no secret in exception; X-Request-Id header if MDC set (pin test).
  - Streaming controller tests include output-stream disconnect (handler/writer throwing `StreamClientDisconnectedException`/IOException wrapper) asserting no SSE error event or `[DONE]` after disconnect and no propagated failure.
  - `V1ValidationTest`: stream true/false/non-boolean; existing tests updated for QueryRequest constructor if needed.
  - `V1QueryStreamTest` pinned: `@SpringBootTest` + MockMvc + `@MockitoBean RagOrchestrator` (and existing mocked upstream clients as needed); stub `orchestrator.retrieve` returning `RetrievalResult` with/without hits and `orchestrator.streamAnswer` using Mockito `doAnswer` to invoke `handler.onDelta`/`handler.onDone`; use asyncDispatch; assert content type text/event-stream, X-Accel-Buffering, sources/delta/done events exact JSON/order, zero hits fallback, mid-stream error writes error event, non-stream response unchanged JSON, retrieval error returns normal ProblemDetails status before stream (e.g., retrieve throws UpstreamServiceException 503 → JSON not SSE), RBAC/rate limit applies (stream POST uses query bucket), `request_id` MDC present inside stream callback and cleared after completion on streaming thread/test thread, disconnect exception handled silently. Also assert async result resolved without timeout.
- [ ] **Step 1: Write failing tests** above.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** client stream method, orchestrator retrieval/outcome/refactor, validation/controller SSE/yml timeout; keep existing sync tests green.
- [ ] **Step 4: Verify** full Java suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(query): add SSE streaming and shared retrieval pipeline"`.

---

### Task 6: `/v1/chat/completions` sync and streaming

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/OpenAiDtos.java` (chat records with `@JsonInclude(NON_NULL)` where needed)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiValidation.java` (chat request parser)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiController.java` (add chat endpoint)
- Create tests: `OpenAiValidationTest`, `V1ChatCompletionsTest` (sync + stream MockMvc/MockWebServer), update `OpenAiErrorEnvelopeTest`.
- OpenAPI later task; controller error mapping already handled.

**Interfaces:**
- `OpenAiValidation.parseChatRequest(JsonNode body, LimitsProperties limits) -> ChatInput(String model, String question, boolean stream)` rules exact design §7.4:
  - allowed fields: `model,messages,stream,stream_options,temperature,top_p,max_tokens,max_completion_tokens,presence_penalty,frequency_penalty,seed,stop,user,n`; explicit unsupported `tools,functions,response_format,logprobs,modalities,audio` → `IllegalArgumentException("Field '<field>' is not supported.")`; any other unknown field → `"Unknown field '<safe>' is not allowed."` (same safe field pattern as V1Validation). JSON `null` for optional fields treated as absent.
  - `messages`: required array of 1–32 elements; each element object with exactly fields `role` (string in `system|user|assistant`) and `content` (string ≤32000 chars); missing/non-string/unsupported role/content array/unknown message fields → descriptive validation_error; at least one user message with non-blank content (last one used); extract `question = last user content`; validate length ≤ `limits.maxQueryChars` via `parseChatRequest(JsonNode body, LimitsProperties limits)`; question blank/empty error.
  - `model`: optional string length 1..128; `stream`: optional boolean default false; `stream_options`: if present (non-null) must JSON object (accepted/ignored; non-object error); `temperature`/`top_p`/`presence_penalty`/`frequency_penalty` if non-null must JSON number finite; `max_tokens`/`max_completion_tokens` positive integers; `seed` if non-null must integral JSON number fitting signed 64-bit (negative allowed; non-integral/bool/string/out-of-range → error); `stop` string ≤256 chars or non-empty array of 1–4 strings each ≤256 chars (empty array/too many/non-string/non-text → error); `user` string ≤256; `n` if present (non-null) must integral 1 else error `"Field 'n' must be 1."`; JSON `null` for any optional field is treated as absent (same as `V1Validation` `top_k` pattern).
- Response DTOs:
  - `ChatMessage(String role, String content)`
  - `ChatChoice(int index, ChatMessage message, @JsonProperty("finish_reason") String finishReason)`
  - `ChatCompletionResponse(String id, String object, long created, String model, List<ChatChoice> choices, @JsonInclude(NON_NULL) Map<String,Object> usage)`
  - `ChatDelta(String role, String content)` with `@JsonInclude(NON_NULL)` (so role-only/content-only chunks omit null) ; `ChatChunkChoice(int index, ChatDelta delta, @JsonProperty("finish_reason") String finishReason)`; `ChatCompletionChunk(String id, String object, long created, String model, List<ChatChunkChoice> choices, @JsonInclude(NON_NULL) Map<String,Object> usage)`.
  - For streaming usage map: pass upstream generation usage if present; keys already snake_case.
- `OpenAiController`:
  - `@PostMapping("/v1/chat/completions") public ResponseEntity<?> chatCompletions(@RequestBody JsonNode body, HttpServletRequest request)`:
    - parse/validate with limits; identity tenant; build internal `new Dtos.QueryRequest(question, null, null, null)` (4-arg constructor defaults advanced options; orchestrator applies default topK 5/hybrid mode).
    - `id = "chatcmpl-" + UUID.randomUUID()`, `created = Instant.now().getEpochSecond()`, resolve model after generation: helper `resolveModel(actual, requested)`: actual nonblank → actual; else requested nonblank → requested; else `"ragv2"`.
    - Non-stream: `QueryOutcome outcome = orchestrator.queryWithUsage(tenantId, queryReq)`; content = outcome.response().answer(); usage = outcome.usage() when non-null and non-empty (else null/omitted); build response 200 JSON.
    - Stream: call `orchestrator.retrieve(tenantId, queryReq)` synchronously; capture requestId, id, created, requested model, result; return `ResponseEntity.ok().contentType(TEXT_EVENT_STREAM).header("X-Accel-Buffering","no").body(streaming body)` writing OpenAI SSE using ObjectMapper; capture MDC; write role chunk `delta:{role:"assistant"}`, `finish_reason:null`; if hits empty emit one content chunk with `NO_HITS_ANSWER` then final (no upstream call); else stream via `orchestrator.streamAnswer`; onDelta emit content chunk; onDone capture usage; then final finish chunk `delta:{}`, `finish_reason:"stop"`, plus usage when non-null; then `data: [DONE]\n\n`. Output write helper wraps `IOException` in `StreamClientDisconnectedException`; catch `StreamClientDisconnectedException` first and return silently (no error event/`[DONE]`); other mid-stream errors write `data: {"error":{"message":"Upstream generation failed.","type":"server_error","code":"upstream_unavailable"}}\n\n` + `data: [DONE]\n\n`; log without secrets; no duplicate done. **Streaming model pinned:** all chunks use the same `id`/`created`/`model` = requested model when non-blank else `"ragv2"` (upstream model arrives only in done; non-stream still resolves actual generated model). Tests assert consistency and document streaming model semantics.
    - `usage` for streaming final from onDone; if null omit.
  - Tests:
    - Validation table: valid minimal, system+assistant+user picks last user, content array rejected, missing user rejected, tools/functions/etc rejected, n=2 rejected, unknown fields rejected, numeric types checked, max_tokens positive, stream non-boolean rejected, stop array/string accepted, question length limit.
    - Non-stream with mocked orchestrator `queryWithUsage` answer/model/usage; usage present/omitted; model fallback requested/ragv2; zero-hit fallback; error mapping 400/401/403/429/502 OpenAI envelope; tenant passed.
    - Stream MockMvc with mocked orchestrator retrieve/streamAnswer calling handler deltas/done: parse SSE lines; assert chunk sequence role → content chunks → finish stop (+usage) → `[DONE]`, same id/created/model (requested or ragv2); zero hits fallback content chunk; mid-stream error envelope + [DONE]; handler/controller output IOException → `StreamClientDisconnectedException` caught silently with no error payload/[DONE]; retrieval error before stream returns normal JSON error status (OpenAI envelope, content type JSON); headers; RBAC query role; rate limit query bucket; MDC cleanup/request_id header.
- [ ] **Step 1: Write failing tests** above.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** validation/DTOs/controller chat sync+stream; reuse helpers from Task 5; full Java suite.
- [ ] **Step 4: Verify** full Java suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(api): add OpenAI-compatible chat completions with streaming"`.

---

### Task 7: Config, OpenAPI, docs integration

**Files:**
- Modify: `compose.yaml` gateway env with explicit shell defaults so empty env values do not break primitive binding: `RAG_CORS_ALLOWED_ORIGINS: "${RAG_CORS_ALLOWED_ORIGINS:-}"`, `RAG_CORS_MAX_AGE_SECONDS: "${RAG_CORS_MAX_AGE_SECONDS:-600}"`, `RAG_STREAM_TIMEOUT_MS: "${RAG_STREAM_TIMEOUT_MS:-180000}"`; no changes to ai-python/Ollama env.
- Modify: `.env.example` (CORS config, streaming timeout docs, OpenAI compatibility examples; no secrets)
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml`: paths `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`; `/v1/query` adds `stream` and SSE response; QueryRequest fields metadata/weights/rerank (JSON null = absent); OpenAI request/response/error schemas (incl. chat message/stop limits and streaming model requested/`ragv2` note); security/roles; CORS/streaming descriptions; note compatibility subset and no webhooks.
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1OpenApiTest.java` (add coverage assertions; preserve existing assertions, update description assertions if any old text says no CORS/unknown fields list).
- Modify: `docs/USAGE.md` (CORS/streaming/OpenAI section with curl examples sync/stream, model alias, limitations; config reference), `README.md` (short feature bullet if space).
- No setup-script code changes are required in this task (unrelated env-line preservation is covered in front 1/3A tests).

**Interfaces:**
- Compose pass-through only gateway; OpenAPI reflects all new endpoints/fields/error envelope; docs include examples that work against dev compose demo mode (embeddings/chat).
- Final cross-check: existing test `/v1/query` non-stream unchanged; `/v1/openapi.yaml` public; OpenAI endpoints auth optional only when open-local (like other protected endpoints).

- [ ] **Step 1: Add failing OpenAPI/docs assertions** (OpenAPI paths/schemas/responses; `.env.example` mentions vars; Compose config with vars unset renders gateway env defaults `RAG_CORS_MAX_AGE_SECONDS=600`, `RAG_STREAM_TIMEOUT_MS=180000`, empty `RAG_CORS_ALLOWED_ORIGINS`, explicit values preserved, and ai-python env has no CORS vars).
- [ ] **Step 2: Update Compose/.env.example/OpenAPI/docs** consistent with design §7; update OpenAPI description from "No CORS headers are sent" to configurable default-disabled wording.
- [ ] **Step 3: Verify:** OpenAPI test, full Java suite, Compose config with temp env/no real `.env`, Python/benchmark harness unaffected, `node --check` static JS, setup tests if touched, `git diff --check`.
- [ ] **Step 4: Commit:** `git add ... && git commit -m "docs: document OpenAI compatibility, CORS and streaming"`.
