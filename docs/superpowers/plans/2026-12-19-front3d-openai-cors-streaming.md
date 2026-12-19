# Front 3D — OpenAI Compatibility, Configurable CORS, and SSE Streaming Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add opt-in CORS allowlist, OpenAI-style `/v1/embeddings`, `/v1/chat/completions` (sync + SSE), `/v1/models` with OpenAI error bodies, plus SSE streaming for `/v1/query` backed by streaming generation in ai-python.

**Architecture:** `CorsProperties`/Spring `CorsFilter` plus local-origin guard integration; `OpenAiController`/validation/error envelope mapping over existing orchestrator/ai-python; Python `LlmClient.generate_stream` + `/generate/stream` SSE protocol; Java `AiPythonClient.streamGenerate` consumes that SSE and controllers emit `/v1/query` or OpenAI SSE via `StreamingResponseBody`.

**Tech Stack:** Spring MVC filters/StreamingResponseBody/MockMvc/MockWebServer, FastAPI StreamingResponse/httpx streaming, Jackson/Pydantic.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (section 7 and 10)

## Global Constraints

- English content/docs; preserve existing `/v1/query` non-stream JSON, `/v1/ingest`, documents, legacy `/api`, UI, auth/tenant/RBAC, and CORS-disabled default (no CORS headers).
- Gateway API keys never reach ai-python/Ollama; no new external dependencies beyond existing httpx/FastAPI/Spring; SSE errors sanitized, no secrets/bodies logged.
- Exact protocol shapes/statuses/headers from design §7; tenant-scoped retrieval; request-id propagation header `X-Request-Id` from front 4? propagate when available if implemented; keep compatible.
- TDD; local commits only; full affected Python/Java suites + `git diff --check`.

## Review Focus

- CORS preflight from allowed origins bypasses auth and returns configured headers; actual error responses (401/403/429) from filters include CORS headers; disallowed/missing origins get no CORS headers; local exposure Host/Origin guard still blocks non-allowlisted origins/evil Host; config validation rejects malformed origins/wildcards/empty tokens.
- OpenAI validation rejects unsupported fields/content arrays/tools/dimensions/base64 with 400 OpenAI error envelope; 401/403/429/5xx also use OpenAI envelope only on OpenAI paths; `/v1/query` keeps RFC 9457.
- Streaming handles chunk boundaries/malformed SSE/mid-stream upstream errors/missing keys; zero-hit query streams fallback answer; non-stream behavior byte/shape compatible; streaming thread restores/cleans MDC; client disconnect/interrupt releases resources without hanging tests.
- Tenant isolation applies to embeddings/chat/models context; no cross-tenant document content leaks; OpenAI chat ignores history except last user message and documents subset clearly.

---

### Task 1: Configurable CORS

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/CorsProperties.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/CorsConfig.java`
- Modify: `gateway-java/src/main/resources/application.yml` (`rag.cors.allowed-origins`, `rag.cors.max-age-seconds`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java` (enable properties)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/LocalExposureGuardFilter.java`
- Create tests: `CorsPropertiesTest`, `CorsFilterIntegrationTest`; update `SecurityFiltersTest` constructors if needed.

**Interfaces:**
- `@ConfigurationProperties(prefix="rag.cors") record CorsProperties(String allowedOrigins, long maxAgeSeconds)`:
  - constructor default `allowedOrigins=""`, `maxAgeSeconds=600` if null/invalid? Validate `0 <= maxAgeSeconds <= 86400` else IllegalArgumentException at startup; parse comma-separated trimmed entries; reject empty origin entries (`a,,b`), `*`, non-http/https, missing host, path (`/`), query, fragment, userinfo, whitespace/control; normalize scheme/host lowercase (preserve port); dedupe; method `Set<String> allowedOriginSet()`, `boolean allowsOrigin(String origin)` (trim + lowercase compare against normalized set; null/blank false).
  - yml placeholders `${RAG_CORS_ALLOWED_ORIGINS:}` and `${RAG_CORS_MAX_AGE_SECONDS:600}`.
- `CorsConfig` provides `FilterRegistrationBean<CorsFilter>` with order `Ordered.HIGHEST_PRECEDENCE + 25`; when allowlist non-empty config per design §7.1 using Spring `CorsConfiguration` + `UrlBasedCorsConfigurationSource` registered for `/**`; when empty registration disabled (`setEnabled(false)`) or no filter bean (ensure no CORS headers). Header lists exact from design. Max age set. Allow credentials false.
- `LocalExposureGuardFilter` injects `CorsProperties`; existing 3-arg constructor remains (uses empty allowlist) for tests/back-compat; Spring uses 4-arg constructor. Origin check allows if same-origin as before OR `corsProperties.allowsOrigin(origin)`. Host check unchanged.

- [ ] **Step 1: Write failing tests:**
  - `CorsPropertiesTest`: valid list normalization/dedupe; reject wildcard, trailing path, bad scheme, userinfo, empty item, bad max age >86400/negative; empty allowed.
  - `CorsFilterIntegrationTest` (`@SpringBootTest`/MockMvc properties with allowlist `http://localhost:3000,https://app.example` plus auth key/exposure public or api_key to test filters):
    - Preflight `OPTIONS /v1/query` with `Origin: http://localhost:3000`, `Access-Control-Request-Method: POST`, `Access-Control-Request-Headers: Authorization,Content-Type` returns 200/204 with `Access-Control-Allow-Origin`, methods/headers, max-age; no auth required.
    - Actual GET/POST with allowed origin has ACAO + exposed headers; 401 from AuthFilter missing key and 429/403 responses include ACAO when origin allowed.
    - Disallowed origin preflight 403 without ACAO; evil Host in local exposure still 403 even if Origin allowlisted? (Host guard independent; test).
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
- Cloud embed: if upstream batch JSON `usage` is dict with integer (not bool) non-negative `prompt_tokens` and `total_tokens`, sum across batches into usage; malformed/missing omits usage (do not fail). Ollama: for each `/api/embed` response, `prompt_eval_count` non-negative int (not bool) → sum into prompt/total tokens; missing/malformed omits? If any batch has missing, decide: sum available only if at least one valid count; if malformed ignore that batch (spec best-effort). Demo `usage=None`. Empty texts returns usage None.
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
  - cloud: build same payload as `generate` + `"stream": true`; use `self._client_scope()` and `client.stream("POST", self._settings.chat_url, headers=..., json=payload)` with headers identical to `_post_json` (`Authorization`, `Content-Type`, `User-Agent`, `x-opencode-session`).
    - transport `httpx.HTTPError` → yield single error event `status=503`, `message="Chat completion streaming service is unavailable."` (sanitized).
    - HTTP >=400 → read response body safely, extract detail via `_extract_error_detail`, sanitize with settings, yield error `status=response.status_code`, `message=sanitized`; status normalization? preserve upstream status; tests check sanitized secrets and detail.
    - parse lines: strip `\r`; ignore empty/comment/event lines; process lines starting `data:`; trim; `[DONE]` ends; parse JSON; if not dict or choices malformed/non-list → error event 502 `"Chat completion streaming API returned malformed data."`; for each valid chunk take `choices[0]` (if dict): `delta` dict `content` if present must be str (else malformed error 502); yield delta event for non-empty content; update model from chunk `model` (must str if present else malformed? ignore non-str or error 502; pin error), capture `usage` dict if valid; finish after loop with done event model resolved or configured, usage captured (if dict else None). Never yield done after error; return immediately on error.
  - Reuse sanitization; no secrets in messages.
- FastAPI `POST /generate/stream`:
  - request `GenerateRequest`; call `client.check_generate_ready()` catching `MissingApiKeyError` → HTTPException 503 detail (same as `/generate`); no `DemoModeUnsupportedError` here.
  - return `StreamingResponse(_events(), media_type="text/event-stream", headers={"Cache-Control":"no-cache","X-Accel-Buffering":"no"})`.
  - `_events()` async generator iterates `client.generate_stream(...)`; serialize each event as compact JSON (`json.dumps(..., ensure_ascii=False, separators=(",", ":"))`) into `data: <json>\n\n` with payload fields: delta → `{"type":"delta","text":...}`; done → `{"type":"done","model":...,"usage":...}` (include usage key with null if None); error → `{"type":"error","status":...,"message":...}`.
- Tests: demo response stream join of delta texts equals non-stream `/generate` answer and ends done; headers content type `text/event-stream`, `Cache-Control`, `X-Accel-Buffering`; cloud mock SSE (via respx or MockTransport) with role-only chunk, content chunks, final model/usage; `[DONE]`; malformed JSON/shape error event; HTTP 499/429 detail sanitized; transport timeout error event 503; missing key returns 503 JSON before stream; empty chunks 422; secret key not in output/log; multiple chunks split across line boundaries handled by aiter_lines.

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
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java`? no; `GatewayApplication` no new props unless.
- Create tests: `OpenAiErrorEnvelopeTest`, `OpenAiEmbeddingsModelsTest`, `OpenAiValidationTest`; update `V1OpenApiTest` later.

**Interfaces:**
- `OpenAiErrors.isOpenAiPath(String path)` true for exact `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`.
- Error map: `{"error":{"message":detail,"type":type,"param":null,"code":code}}`; type mapping: 429 `rate_limit_error`; >=500 `server_error`; else `invalid_request_error`. `ProblemDetails.write`/`responseEntity` check path from request (strip context path); for OpenAI path use `Content-Type: application/json` (not problem+json), body from OpenAiErrors, status/headers preserved; all existing ProblemDetails fields/responses unchanged for other paths. Ensure filters (Auth/RateLimit/LocalExposure/Cors invalid?) that call ProblemDetails.write get envelope. CORS filter may reject before ProblemDetails plain; out of scope.
- `OpenAiDtos`:
  - `EmbeddingRequest` not bound directly (validation manual tree).
  - `record EmbeddingData(String object, int index, List<Double> embedding)`
  - `record EmbeddingUsage(Integer promptTokens, Integer completionTokens, Integer totalTokens)`? Keep `Map<String,Object>`? Pin typed-ish: build response with `@JsonInclude(NON_NULL)` on `usage` map: `record EmbeddingResponse(String object, List<EmbeddingData> data, String model, @JsonInclude(NON_NULL) Map<String,Object> usage)`; JSON property names snake_case: `prompt_tokens` etc. inside map from ai-python already snake_case.
  - `record ModelEntry(String id, String object, long created, @JsonProperty("owned_by") String ownedBy)`
  - `record ModelList(String object, List<ModelEntry> data)`
  - Chat records added Task 6 (leave placeholders? Plan tasks sequential; Task 6 adds).
- `OpenAiValidation`:
  - `EmbeddingInput parseEmbeddingRequest(JsonNode body)` record `EmbeddingInput(List<String> inputs, String model)`; rules from design §7.3: fields allowed `model,input,encoding_format,dimensions,user`; unknown error `"Unknown field '<safe>' is not allowed."` (same safe field pattern); `input` required string or array homogeneous non-empty strings; non-empty/non-blank? design says non-empty/non-blank input/items rejected: `"Field 'input' must be a non-empty string or array of non-empty strings."`; array length 1..256 (`"Too many embedding inputs. Maximum is 256."`), total? body limit handles; model optional string 1..128 else error; encoding_format if present must string `"float"` else error; dimensions if present non-null error; user if present string ≤256 else error.
  - `ModelList parseModelList` not needed; helper safe field name; shared future chat validation.
  - Throw `IllegalArgumentException` → ApiExceptionHandler -> 400 OpenAI envelope via ProblemDetails.
- `OpenAiController`:
  - `@RestController` with methods:
    - `@PostMapping("/v1/embeddings") ResponseEntity<OpenAiDtos.EmbeddingResponse> embeddings(@RequestBody JsonNode body, HttpServletRequest request)`:
      validate -> `AiPythonClient.embed(inputs)`; validate response vectors count equals inputs count and dims? ai-python validates; if null/mismatch throw `UpstreamServiceException(502, "ai-python", "Embedding response did not match request.")`; build data index/object/embedding vectors; response object `"list"`; model = response.model nonblank else request model nonblank else `"ragv2-embeddings"`? Pin fallback `"ragv2"`? design says model comes from ai-python resolved model; if blank use request model or `"ragv2"`. Usage map: only include supported numeric keys from response.usage? Pass map as-is if non-null and non-empty; else null. Return 200.
      Permission query enforced by AuthorizationPolicy from 3A; tenant doesn't affect embeddings but auth required; audit? no.
    - `@GetMapping("/v1/models") OpenAiDtos.ModelList models()`: best-effort `aiPythonClient.health()` (catch exceptions/Map null/status unreachable); extract `embedding_model`, `text_model` strings nonblank; list `ragv2` first then unique nonblank embedding/text (skip if equals `"ragv2"`); each `created=0`, `owned_by="hybrid-rag-engine-v2"`; if client throws still return ragv2.
      Permission read via policy.
- Tests:
  - Error envelope across endpoints: 400 validation, 401 invalid auth, 403 read-only key POST query endpoint? For `/v1/models` read key ok; POST embeddings with read key 403 OpenAI envelope; 404 unknown? Unknown `/v1/unknown` not OpenAI path stays ProblemDetails; `/v1/embeddings` 429 rate limit via repeated calls with low limit uses OpenAI envelope + CORS if configured; `/v1/query` 400 stays ProblemDetails.
  - Validation/endpoint tests with mocked AiPythonClient: string input, array inputs order/index, usage present/omitted via JSON path, model resolution, upstream count mismatch 502, invalid fields cases, max 256, unknown fields; models list with health models/dedup/unreachable; auth roles; X-Request-Id preserved.
- [ ] **Step 1: Write failing tests** above.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** OpenAiErrors/ProblemDetails integration, validation, DTOs, controller embeddings/models, tests; keep existing routes.
- [ ] **Step 4: Verify** Java full suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(api): add OpenAI error envelope, embeddings and models endpoints"`.

---

### Task 5: Gateway streaming client, orchestrator retrieval/query outcome, `/v1/query` SSE

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/AiPythonClient.java` (`StreamHandler`, `streamGenerate`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java` (`RetrievalResult`, `retrieve`, `queryWithUsage`, `QueryOutcome`, `streamAnswer` helper)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/Dtos.java` (only if needed internal records—public shapes unchanged)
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
  Uses `RestClient.post().uri("/generate/stream").contentType(APPLICATION_JSON).accept(TEXT_EVENT_STREAM).body(new Dtos.GenerateRequest(question, chunks)).exchange((req,res) -> { ... })` (or equivalent using injected RestClient) so MockWebServer constructor works; non-2xx reads error body and throws `translate` style `UpstreamServiceException` (reuse JSON `detail` extraction; ai-python returns FastAPI JSON for pre-stream errors); 2xx: read body as `InputStream`/`BufferedReader` UTF-8 line by line; parse `data:` lines (ignore blank/other); JSON parse with Jackson; `type=delta` text string → `onDelta`; `type=done` model nullable string/usage map → `onDone`; `type=error` status int/message string → throw `UpstreamServiceException(status or 502, "ai-python", message)`; malformed JSON/line/unknown type → throw 502 `"Streaming generation API returned malformed data."`; EOF without done → treat as failure 502? Pin: if no done/error received before EOF throw 502 `"Streaming generation API ended unexpectedly."`; call onDone exactly once on success; no logging of content/secrets. Propagate `X-Request-Id` header from MDC in Task 4 of front 4? If front 4 not yet implemented, set header if MDC key present now (optional); plan front 4 ensures.
- `RagOrchestrator`:
  - Add internal `record RetrievalResult(String question, String mode, List<Dtos.SearchHit> hits, List<Dtos.SourceCitation> sources, long embedMs, long searchMs)`; `public RetrievalResult retrieve(String tenantId, Dtos.QueryRequest request)` contains existing validation/topK/mode/docIds/embed/search logic (all 3B filters/weights/rerank forwarded) and returns sources/hits even if empty; does NOT call generate.
  - `record QueryOutcome(Dtos.QueryResponse response, Map<String,Object> usage)`; `public QueryOutcome queryWithUsage(String tenantId, Dtos.QueryRequest request)`: calls retrieve; if hits empty returns existing fallback QueryResponse/mode/sources empty/timings usage null; else builds genChunks and calls `aiPythonClient.generate`, returns response + generated.usage; existing `query(...)` delegates and returns response (public shape unchanged).
  - `public List<Dtos.GenerateChunk> generateChunks(RetrievalResult result)` helper; `public void streamAnswer(RetrievalResult result, AiPythonClient.StreamHandler handler)` calls `aiPythonClient.streamGenerate(result.question(), generateChunks(result), handler)`.
- `V1Validation.parseQueryJson`: allowed fields add `"stream"`; if present must boolean JSON (`isBoolean()`), non-boolean → `"Field 'stream' must be a boolean."`; `V1Dtos.QueryRequest` add `Boolean stream` (default false) and existing fields; all constructor usages updated.
- `V1Controller.query`:
  - signature `public ResponseEntity<?> query(@RequestBody JsonNode body, HttpServletRequest request)`; parse; identity tenant; `Dtos.QueryRequest internal` built from fields.
  - If not `Boolean.TRUE.equals(request.stream())`: call `orchestrator.query(tenantId, internal)`, return `ResponseEntity.ok(response)` (same JSON/status as before).
  - If stream true: call `orchestrator.retrieve(tenantId, internal)` synchronously (restoration/validation errors propagate normally before headers); capture `requestId = ProblemDetails.requestId(request)` and locals; return `ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("X-Accel-Buffering","no").body((StreamingResponseBody) out -> { ... })`, write UTF-8/flush:
    - Set MDC `request_id`; finally remove.
    - Write `event: sources\ndata: <mapper JSON {"mode":mode,"sources":sources}>\n\n`.
    - If hits empty: write one `event: delta\ndata: {"text":"No relevant passages found in the indexed knowledge base to answer this question."}\n\n` then `event: done\ndata: {"model":null,"mode":mode,"usage":null}\n\n`; return.
    - Else write done after stream: call `orchestrator.streamAnswer(result, new StreamHandler(){ onDelta -> write event delta JSON {"text": text}; onDone -> write event done JSON {"model":..., "mode":..., "usage":...} } )`; catch `UpstreamServiceException`/RuntimeException during generation: write `event: error\ndata: {"code":"upstream_unavailable","detail":"Upstream generation failed."}\n\n` (log sanitized class/request id, not secrets), flush; finally close/return. Use ObjectMapper for JSON escaping. Zero-hit fallback constant should match orchestrator fallback (extract shared constant in RagOrchestrator `NO_HITS_ANSWER`).
  - `AiPythonClient.generateStream` errors status? If missing key at stream start, streamGenerate sees non-2xx 503 before events → controller already streaming; writes SSE error event (HTTP 200). Document; tests.
- Tests:
  - `AiPythonClientStreamTest`: MockWebServer SSE delta chunks, done with usage/model; malformed JSON; error event with status/message; non-2xx FastAPI detail; missing done EOF; header Content-Type; request body question/chunks; ensure handler callbacks order; no secret in exception; X-Request-Id header if MDC set (pin test).
  - `V1ValidationTest`: stream true/false/non-boolean; existing tests updated for QueryRequest constructor if needed.
  - `V1QueryStreamTest` MockMvc: stream=true with mocked orchestrator hits & mocked client stream? Could mock orchestrator or Mockito `streamAnswer` invoking handler; assert content type text/event-stream, X-Accel-Buffering, sources/delta/done events exact JSON/order, zero hits fallback, mid-stream error writes error event, non-stream response unchanged JSON, retrieval error returns normal ProblemDetails status before stream (e.g., embed upstream throws -> 503 JSON not SSE), RBAC/rate limit applies (stream POST uses query bucket), MDC cleanup after stream (capture log or check MDC? unit test controller via direct call maybe), async dispatch result.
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
- `OpenAiValidation.parseChatRequest(JsonNode body) -> ChatInput(String model, String question, boolean stream)` rules exact design §7.4:
  - allowed fields: `model,messages,stream,stream_options,temperature,top_p,max_tokens,max_completion_tokens,presence_penalty,frequency_penalty,seed,stop,user,n`; unknown/unsupported fields (explicitly `tools,functions,response_format,logprobs,modalities,audio` and all others) → `IllegalArgumentException("Field '<safe>' is not supported.")` for known unsupported? Simplify: unknown → `"Unknown field '<safe>' is not allowed."`; hidden tests may expect clear 400; pin message for tools etc.: `"Field '<field>' is not supported."` for the explicit list `tools,functions,response_format,logprobs,modalities,audio`; other unknown → `"Unknown field '<safe>' is not allowed."`.
  - `messages`: required non-empty array; each element object with exactly `role` (string in system/user/assistant) and `content` (string); unknown message fields rejected? Pin allow only role/content; missing/non-string/unsupported role/content array → descriptive validation_error; at least one user message with non-blank content (last one used); extract `question = last user content`; validate length ≤ `limits.maxQueryChars` (need LimitsProperties injected into OpenAiValidation/controller; current `V1Validation` static takes limits; make OpenAiValidation methods accept `LimitsProperties` or instance component; plan specify `parseChatRequest(JsonNode body, LimitsProperties limits)`); question blank/empty error.
  - `model`: optional string length 1..128; `stream`: optional boolean default false; `stream_options`: if present must object (no field check strict? accept object; ignore); numeric parameters if present must JSON number finite (for temperature/top_p maybe range? don't overconstrain beyond finite; presence_penalty etc. finite); `max_tokens`/`max_completion_tokens` integral >0; `seed` integral? accept integral number; `stop` string ≤? or array strings max 4? accept string or array of strings; `user` string ≤256; `n` if present must integral 1 else error `"Field 'n' must be 1."`.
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
    - Non-stream: `QueryOutcome outcome = orchestrator.queryWithUsage(tenantId, queryReq)`; content = outcome.response().answer(); usage = outcome.usage() (non-null & non-empty? include if non-null); build response 200 JSON.
    - Stream: call `orchestrator.retrieve(tenantId, queryReq)` synchronously; capture requestId, id, created, requested model, result; return `ResponseEntity.ok().contentType(TEXT_EVENT_STREAM).header("X-Accel-Buffering","no").body(streaming body)` writing OpenAI SSE using ObjectMapper; capture MDC; write role chunk `delta:{role:"assistant"}`, `finish_reason:null`; if hits empty generate fallback answer: emit as one content chunk? Design says retrieval zero hits fallback answer as assistant content; emit delta content = `NO_HITS_ANSWER` then final; no upstream call; else stream via `orchestrator.streamAnswer`; onDelta emit content chunk; onDone capture model/usage; then final finish chunk `delta:{}`, `finish_reason:"stop"`, plus usage when non-null; then `data: [DONE]\n\n`. On exception mid-stream: write `data: {"error":{"message":"Upstream generation failed.","type":"server_error","code":"upstream_unavailable"}}\n\n` + `data: [DONE]\n\n`; log without secrets; no duplicate done. Ensure model in role/delta chunks resolved: actual model unknown until done; use requested model or `"ragv2"` for initial/delta chunks and final done model? OpenAI chunks model should be consistent; ai-python SSE done provides model at end only. Use resolved placeholder `requested model or "ragv2"` for all chunks; on done if actual model non-null differs? We could use requested/ragv2 consistently; design says all chunks same id/created/model; choose model = request model nonblank else `"ragv2"` for streaming chunks and final (upstream actual maybe omitted? We could buffer? no). Wait non-stream model resolves actual. Spec 7.4 says "All chunks same id/created/model"; doesn't require actual name; choose requested or `"ragv2"`; final usage included. Tests assert consistency. Update design? design 7.4 model resolution for non-stream; streaming chunks use requested/ragv2. Fine.
    - `usage` for streaming final from onDone; if null omit.
  - Tests:
    - Validation table: valid minimal, system+assistant+user picks last user, content array rejected, missing user rejected, tools/functions/etc rejected, n=2 rejected, unknown fields rejected, numeric types checked, max_tokens positive, stream non-boolean rejected, stop array/string accepted, question length limit.
    - Non-stream with mocked orchestrator `queryWithUsage` answer/model/usage; usage present/omitted; model fallback requested/ragv2; zero-hit fallback; error mapping 400/401/403/429/502 OpenAI envelope; tenant passed.
    - Stream MockMvc with mocked orchestrator retrieve/streamAnswer calling handler deltas/done: parse SSE lines; assert chunk sequence role → content chunks → finish stop (+usage) → `[DONE]`, same id/created/model; zero hits fallback content chunk; mid-stream error envelope + [DONE]; retrieval error before stream returns normal JSON error status (OpenAI envelope, content type JSON); headers; RBAC query role; rate limit query bucket; MDC cleanup/request_id header.
- [ ] **Step 1: Write failing tests** above.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** validation/DTOs/controller chat sync+stream; reuse helpers from Task 5; full Java suite.
- [ ] **Step 4: Verify** full Java suite + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(api): add OpenAI-compatible chat completions with streaming"`.

---

### Task 7: Config, OpenAPI, docs integration

**Files:**
- Modify: `compose.yaml` (gateway env `RAG_CORS_ALLOWED_ORIGINS`, `RAG_CORS_MAX_AGE_SECONDS`, optional `RAG_STREAM_TIMEOUT_MS`; no changes to ai-python/Ollama env)
- Modify: `.env.example` (CORS config, streaming timeout docs, OpenAI compatibility examples; no secrets)
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml`: paths `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`; `/v1/query` adds `stream` and SSE response; QueryRequest fields metadata/weights/rerank; OpenAI request/response/error schemas; security/roles; CORS/streaming descriptions; note compatibility subset and no webhooks.
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1OpenApiTest.java` (add coverage assertions; preserve existing assertions, update description assertions if any old text says no CORS/unknown fields list).
- Modify: `docs/USAGE.md` (CORS/streaming/OpenAI section with curl examples sync/stream, model alias, limitations; config reference), `README.md` (short feature bullet if space).
- Modify `scripts/test_setup.sh`/`.ps1` regression that CORS lines preserved? optional if existing unrelated preservation tests cover; no setup script changes otherwise.

**Interfaces:**
- Compose pass-through only gateway; OpenAPI reflects all new endpoints/fields/error envelope; docs include examples that work against dev compose demo mode (embeddings/chat).
- Final cross-check: existing test `/v1/query` non-stream unchanged; `/v1/openapi.yaml` public; OpenAI endpoints auth optional only when open-local (like other protected endpoints).

- [ ] **Step 1: Add failing OpenAPI/docs assertions** (OpenAPI paths/schemas/responses; `.env.example` mentions vars; Compose config gateway env contains CORS vars and ai-python does not).
- [ ] **Step 2: Update Compose/.env.example/OpenAPI/docs** consistent with design §7; update OpenAPI description from "No CORS headers are sent" to configurable default-disabled wording.
- [ ] **Step 3: Verify:** OpenAPI test, full Java suite, Compose config with temp env/no real `.env`, Python/benchmark harness unaffected, `node --check` static JS, setup tests if touched, `git diff --check`.
- [ ] **Step 4: Commit:** `git add ... && git commit -m "docs: document OpenAI compatibility, CORS and streaming"`.
