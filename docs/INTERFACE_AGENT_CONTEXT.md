# Hybrid RAG Engine v2 — Interface Context

State snapshot: 2026-12-22
Project version: `0.3.1` (tag `v0.3.1`)
Repository: `fareloj/hybrid-rag-engine-v2`
License: MIT

This document is a descriptive snapshot of the project state and its
interface-facing structure. It contains no implementation instructions.

## 1. What the project is

Hybrid RAG Engine v2 is a polyglot Retrieval-Augmented Generation system with
three services and a built-in web interface:

| Service | Runtime | Role | Port |
| --- | --- | --- | --- |
| `gateway-java` | Java 21 / Spring Boot 3.5.16 / H2 + Flyway | Public HTTP surface, `/v1` and legacy `/api`, static web UI, auth/RBAC, limits, rate limits, CORS, orchestration, metadata, async jobs | `8080` (only published port) |
| `ai-python` | Python 3.12 / FastAPI / uvicorn / uv | Document parsing (`.pdf`, `.md`, `.txt`; images through a vision-capable provider), embeddings, grounded answer generation and streaming, offline demo mode | `8001` (internal) |
| `engine-rust` | Rust 1.85 / Axum | Unicode chunker, exact cosine similarity, Okapi BM25, Reciprocal Rank Fusion, deterministic MMR reranking, metadata/tenant filtering, index persistence | `8002` (internal) |

The default stack runs with no keys and no `.env` in offline demo mode:

- Embeddings: deterministic 384-d token-hash vectors, model `demo-embedding-384`.
- Generation: extractive snippets with inline `[n]` citations, model
  `demo-extractive`, answer prefix `[DEMO extractive, no LLM]`.
- Images: unsupported in demo; `ai-python` returns `501`, `/v1/ingest` maps it to
  `422 unprocessable_entity`, legacy `/api` preserves `501`.
- Zero query hits: `200` with fallback answer, `model: null`, `sources: []`.

Provider configuration is backend-side only (`ai-python`); API keys and provider
URLs are not exposed to the browser or included in sanitized health responses.
Provider modes are `AI_MODE=auto|demo|external` with optional per-capability
overrides `EMBEDDING_PROVIDER=auto|demo|cloud|ollama` and
`LLM_PROVIDER=auto|demo|cloud`. Effective modes reported by health are
`embedding_mode` (`demo|cloud|ollama`) and `generation_mode` (`demo|cloud`).

## 2. Current built-in web interface

Static assets live in `gateway-java/src/main/resources/static/` and are served by
the gateway at the root path. There is no frontend package manager, bundler,
framework, or build step.

| Path | Role |
| --- | --- |
| `/` (`index.html`) | Single-page interface markup |
| `/styles.css` | Dark-theme styles, responsive two-column layout |
| `/app.js` | Fetch calls, upload/list/delete/query behavior, rendering |
| `/ui-status.js` | Effective-mode-to-label mapping used by the health pills |

Current UI state:

- Header health pills call `GET /api/health` and display Java gateway status,
  Python AI mode label, and Rust engine chunk count/status.
- Document panel: drag/drop or click upload to `POST /api/documents`
  (multipart `file`), accepted extensions `.pdf`, `.md`, `.txt`, `.png`, `.jpg`,
  `.jpeg`, `.webp`, UI hint up to 20 MB; document list from
  `GET /api/documents`; per-document delete via `DELETE /api/documents/{id}`;
  checkboxes select documents for query filtering (`doc_ids`).
- Query controls: mode (`hybrid`, `vector`, `bm25`), `top_k` (`1..20`, default
  `5`), and an API key field.
- API key state: stored in the tab's `sessionStorage` under key `ragv2.apiKey`
  and sent as `Authorization: Bearer <key>`; it is not stored in URLs.
- Query flow: synchronous `POST /api/query` only; answer, sources, and per-stage
  timings (`embed`, `search`, `generate`, `total`) are rendered.
- Not present in the current UI: SSE streaming, async ingest jobs/progress,
  metadata filters, vector/BM25 weights, MMR/rerank controls, document
  pagination, multi-key/tenant selection, OpenAI-compatible endpoint screens,
  readiness reasons, provider configuration, or server-side UI preferences.

UI static paths and `/api/health` are public; data endpoints under `/api/**`
and `/v1/**` are protected when authentication is enabled.

## 3. Interface-facing repository structure

```text
gateway-java/
  src/main/resources/static/
    index.html, app.js, styles.css, ui-status.js   current built-in UI
    v1/openapi.yaml                                 OpenAPI 3.1.1 contract
  src/main/java/com/ragv2/gateway/
    controller/   V1Controller, ApiController, OpenAiController, HealthController,
                  AuthFilter, LocalExposureGuardFilter, RagCorsFilter,
                  JsonBodyLimitFilter, RateLimitService, RequestContextFilter,
                  ApiExceptionHandler, V1Validation, OpenAiValidation,
                  OpenAiErrors, ProblemDetails, RequestPaths
    model/        V1Dtos, Dtos, OpenAiDtos, UpstreamServiceException
    security/     ApiKeyIdentity, ApiKeyRegistry, ApiKeyProperties, ApiRole,
                  ApiPermission, AuthorizationPolicy, RequestIdentity
    config/       AppProperties, LimitsProperties, TimeoutProperties,
                  SecurityProperties, ApiKeysProperties, CorsProperties,
                  JobProperties, MetricsProperties
    service/      RagOrchestrator, IngestJobService, IngestConcurrencyGuard,
                  DocumentCursor, HealthProbeService, ReadinessService,
                  GatewayMetrics
    client/       AiPythonClient, EngineRustClient
  src/main/resources/application.yml
  src/main/resources/db/migration/   Flyway V1..V4

ai-python/
  app/            main.py, config.py, llm_client.py, demo_mode.py, logging/middleware
  tests/

engine-rust/
  src/            HTTP routes, index/search, chunker, models, persistence

scripts/          smoke, setup, backup/restore, benchmark, soak, UI-status tests
setup.cmd         Windows guided-setup wrapper
compose.yaml      release stack (GHCR images, default tag 0.3.1)
compose.dev.yaml  local source-build overlay
compose.ollama.yaml  optional internal-only Ollama embeddings overlay
compose.benchmark.yaml  benchmark worker override
.env.example      minimal provider starter (AI_MODE + provider blocks)
docs/
  USAGE.md, INTEGRATION.md, ENV_REFERENCE.md, OPERATIONS.md, BENCHMARKS.md
.github/workflows/  ci.yml, security.yml, codeql.yml, nightly.yml, release.yml
```

Runtime/build facts:

- Release images are multi-arch (`linux/amd64`, `linux/arm64`) and published to
  GHCR on `v*` tags; default Compose tag is `0.3.1`.
- Release images run as non-root uid/gid `10001`, with read-only root
  filesystems, dropped capabilities, and `no-new-privileges`.
- Named state volumes: `gateway_data` (H2 metadata + async jobs) and
  `rust_index_data` (index snapshot); both are required together. There is no
  HA cluster or shared state.
- Only `gateway-java` publishes a host port (`127.0.0.1:8080` default);
  `ai-python` and `engine-rust` are internal Compose-network services.
- `ui-status.js` has a Node test at `scripts/test_ui_status.mjs` (CI runs it).

## 4. Authentication, exposure, and security state

Default binding is loopback: `GATEWAY_BIND=127.0.0.1` (mapped by Compose to
`RAG_EXPOSURE`), `GATEWAY_PORT=8080`.

| `RAG_AUTH_MODE` | Current behavior |
| --- | --- |
| `auto` (default) | Loopback with no configured key: auth not required. Any configured key: auth required. Non-loopback exposure without a valid key: startup fails closed. |
| `api_key` | Valid key required even on loopback; missing key fails startup. |
| `off` | Auth explicitly disabled; startup logs a warning. |

Auth mechanics:

- Accepted headers: `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`.
  Bearer wins when both are present. Keys in query strings are ignored/rejected.
- Key length: 32-256 characters, no whitespace or control characters. Keys are
  compared by SHA-256 in constant time; only hashes are retained.
- Legacy keys: `RAG_API_KEY` maps to identity `legacy` (tenant `default`, role
  `admin`); `RAG_API_KEY_PREVIOUS` supports rotation as `legacy-previous`.
- Multi-key registry: `RAG_API_KEYS` (JSON array, 1-256 entries) or
  `RAG_API_KEYS_FILE` (UTF-8 JSON file, mode 600), not both. Entries have exactly
  `name`, `key`, `tenant`, `roles`. Names/tenants match
  `^[a-z0-9][a-z0-9._-]{0,31}$`; keys/names are unique across all entries.
- Roles/permissions: `admin` grants `read`, `ingest`, `query`, `delete`;
  `ingest` grants `ingest` + `read`; `query` grants `query` + `read`; `read`
  grants `read`. Protected paths outside the mapped endpoints require `admin`.
- Endpoint permission mapping: ingest endpoints require `ingest`; query endpoints
  require `query`; document reads require `read`; deletes require `delete`
  (admin only); `/v1/models` requires `read`; unknown protected paths require
  `admin`.
- Tenant isolation: each key belongs to one tenant; document list/get/delete,
  ingest, query, and jobs are tenant-scoped. Health counts are deployment-wide
  aggregates. `doc_ids` and `metadata_filters` are retrieval filters, not
  authorization boundaries.
- Public paths: `/healthz`, `/readyz`, `/api/health`, `/v1/health`,
  `/v1/openapi.yaml`, and static UI paths.
- No OAuth/OIDC, cookies, login sessions, refresh tokens, or runtime key
  management UI/API exist; static keys are loaded at boot.

Exposure/CORS state:

- Local exposure enforces `Host` against `RAG_ALLOWED_HOSTS` (default
  `localhost,127.0.0.1,[::1],gateway-java,host.docker.internal`), otherwise
  `403 forbidden_host`.
- An `Origin` header in local exposure must match the request's same
  `scheme://Host` or appear in `RAG_CORS_ALLOWED_ORIGINS`, otherwise
  `403 forbidden_origin`.
- CORS is disabled by default (empty `RAG_CORS_ALLOWED_ORIGINS` sends no CORS
  headers). Configured origins are exact `http/https` origins; wildcards, paths,
  queries, fragments, and userinfo are rejected at startup.
- `RAG_CORS_MAX_AGE_SECONDS` defaults to `600` (`0..86400`).
- Public/non-loopback exposure requires `RAG_API_KEY` (or multi-key registry) and,
  while metrics are enabled, `RAG_METRICS_TOKEN` or
  `RAG_METRICS_ENABLED=false`; startup fails closed otherwise. The gateway does
  not terminate TLS.
- `/metrics` is gateway-only, default enabled, optional bearer token; it is not
  an interface data endpoint.
- API responses include `Cache-Control: no-store`,
  `X-Content-Type-Options: nosniff`, and `Referrer-Policy: no-referrer`.
- `X-Request-Id` matching `[A-Za-z0-9._-]{1,64}` is echoed; otherwise the
  gateway generates a UUID. It appears in Problem Details and logs.
- Error bodies and health responses omit stack traces, SQL, internal URLs/hosts,
  class names, models, and provider billing messages on `/v1`.

## 5. API surface

Base URL: `http://localhost:8080`.
Authoritative contract: `gateway-java/src/main/resources/static/v1/openapi.yaml`
and `GET /v1/openapi.yaml` (OpenAPI 3.1.1, version `0.3.1`).
JSON fields are `snake_case`. Content types: `application/json`,
`multipart/form-data`, `text/event-stream`, `application/problem+json`.

Public endpoints:

| Method/path | Response |
| --- | --- |
| `GET /healthz` | Liveness: `{"status":"ok"}` |
| `GET /readyz` | Readiness: `200 {"status":"ready"}` or `503 {"status":"not_ready","reasons":[...]}`; reasons: `ai_python_unreachable`, `engine_rust_unreachable`, `embedding_provider_config_missing`, `generation_provider_config_missing`, `provider_config_unknown` |
| `GET /v1/health` | `{status, documents, chunks}`; `200` healthy, `503` `status: "degraded"` |
| `GET /api/health` | Sanitized legacy aggregate health: `status`, `gateway {status, documents_in_db}`, `ai_python {status, api_key_configured, llm_api_key_configured, embedding_api_key_configured, mode, embedding_mode, generation_mode}`, `engine_rust {status, document_count, chunk_count, embedding_dim}` |
| `GET /v1/openapi.yaml` | Static OpenAPI YAML (`application/yaml`, `Cache-Control: no-store`) |

`/v1` endpoints:

| Method/path | Permission | Current contract summary |
| --- | --- | --- |
| `POST /v1/ingest` | `ingest` | JSON (`text`, `filename`, `doc_id`, optional flat string `metadata`) or multipart (`file`, optional `doc_id`, optional metadata JSON string). Returns `201` new / `200` replace with `{doc_id, filename, status, chunks, created}`. Supports `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`; magic-byte/UTF-8 validation; image ingestion requires vision provider. |
| `POST /v1/ingest/jobs` | `ingest` | Same JSON/multipart ingest payloads asynchronously. New job: `202` + `Location: /v1/ingest/jobs/{job_id}`. Optional `Idempotency-Key` (`^[A-Za-z0-9._-]{1,128}$`, tenant-scoped): replay same request → `200` + `Idempotent-Replayed: true`; different request → `409 idempotency_conflict`; full queue → `503` + `Retry-After: 5`. |
| `GET /v1/ingest/jobs/{job_id}` | `read` | Tenant-scoped job polling; canonical UUID only. Fields: `job_id`, `status` (`queued|running|succeeded|failed`), `stage` (`parse|chunk|embed|index` or null), `doc_id`, `filename`, `created`, `chunks`, `error` (`{code, message}` or null), `created_at`, `updated_at`. |
| `POST /v1/query` | `query` | JSON question (`1..4000` chars), optional `top_k` (`1..20`, default 5, clamped), `mode` (`hybrid` default, `vector`, `bm25`), `doc_ids` (up to 100), flat `metadata_filters` (AND match, up to 32 entries), `vector_weight`/`bm25_weight` (`0..100`, default `1.0`; effective sum > 0), `rerank` (`none` default or `mmr`; MMR requires `vector`/`hybrid`), `rerank_lambda` (`0..1`, default `0.7`, only with `rerank=mmr`), `stream` (boolean, default false). Unknown fields → `400`. |
| `GET /v1/documents` | `read` | Bare JSON array of tenant documents ordered `created_at DESC, doc_id DESC`; always `X-Total-Count`. Optional `limit` (`1..200`) and opaque `cursor` (valid only with limit); `Link: </v1/documents?limit=...&cursor=...>; rel="next"` when more rows exist. |
| `GET /v1/documents/{doc_id}` | `read` | One tenant document (`doc_id`, `filename`, `content_type`, `size_bytes`, `status`, `chunk_count`, `created_at`, `metadata`). |
| `DELETE /v1/documents/{doc_id}` | `delete` (admin) | Deletes tenant document and index entries; `204` on success. |
| `POST /v1/embeddings` | `query` | OpenAI-compatible subset: `input` string or array 1..256 strings, optional `model` alias, `encoding_format` only `"float"`, `dimensions` absent/null, optional `user`; returns OpenAI list with `data` and model. |
| `POST /v1/chat/completions` | `query` | OpenAI-compatible RAG subset: `messages` 1..32 objects (`role` system/user/assistant, string content), last user message is the RAG question; optional `model`, `stream`, sampling params validated but ignored; unsupported fields (`tools`, `functions`, `response_format`, `logprobs`, `modalities`, `audio`) → `400`. |
| `GET /v1/models` | `read` | OpenAI list; always includes `ragv2`; in healthy cloud/ollama modes adds effective embedding/text models; demo/unknown/blank modes add nothing else. |
| `GET /v1/openapi.yaml` | public | Static contract. |

Legacy `/api` endpoints (current UI compatibility surface):

| Method/path | Behavior |
| --- | --- |
| `GET /api/health` | Public sanitized health shape above; `200` when both upstreams `ok`, else `503` `status: "degraded"`. |
| `GET /api/documents` | Unpaginated full tenant list; legacy `DocumentRecord` adds `error_message`; ignores pagination params. |
| `POST /api/documents` | Multipart `file` only; returns `201` with `{document, timings_ms}` (legacy timings: parse, chunk, embed, index, total); filename path components sanitized on legacy path. |
| `DELETE /api/documents/{docId}` | Always `204` on success. |
| `POST /api/query` | Synchronous only; request fields `question`, `top_k`, `mode`, `doc_ids` (valid-typed advanced fields are ignored/defaulted; malformed advanced field types → `400`). Returns `{answer, model, mode, sources, timings_ms}`; sources include `citation_id`, `doc_id`, `filename`, `chunk_index`, `score`, `vector_score`, `bm25_score`, `snippet`. |

Error response shapes:

- Non-OpenAI `/v1` paths: RFC 9457 `application/problem+json` with `type`,
  `title`, `status`, `detail`, `code`, `request_id`, `instance`.
- OpenAI paths (`/v1/embeddings`, `/v1/chat/completions`, `/v1/models`):
  `application/json` envelope `{"error":{"message","type","param","code"}}`.
- Legacy `/api`: Problem Details JSON with additive legacy `detail`/`service`
  fields; legacy upstream status behavior preserved.
- Common `/v1` codes: `validation_error` (400), `unauthorized` (401),
  `forbidden`/`forbidden_host`/`forbidden_origin` (403), `not_found` (404),
  `method_not_allowed` (405), `not_acceptable` (406), `conflict` (409),
  `payload_too_large` (413), `unsupported_media_type` (415),
  `unprocessable_entity` (422), `rate_limited` (429), `internal_error` (500),
  `upstream_unavailable` (502), `service_unavailable` (503).
- `/v1/ingest` sync/async parse mappings: upstream `415` →
  `unsupported_media_type` / `Unsupported file type.`; upstream `422` →
  `unprocessable_entity` / `The document could not be parsed.`; demo image
  `501` → `unprocessable_entity` /
  `Image ingestion is not supported in demo mode; configure a vision-capable provider.`

## 6. Streaming and event shapes

`POST /v1/query` with `"stream": true`:

- `200 text/event-stream`, headers include `X-Accel-Buffering: no`,
  `X-Request-Id`, `Cache-Control: no-store`.
- Validation, embedding, search, and zero-hit detection occur before SSE starts,
  so pre-stream failures use normal HTTP errors.
- Ordered events: `event: sources` (`{mode, sources}`), `event: delta`
  (`{text}` per chunk; zero-hit fallback is one delta), `event: done`
  (`{model, mode, usage}`, nullable fields; zero-hit model/usage null).
- Mid-stream failure: `event: error` with
  `{"code":"upstream_unavailable","detail":"Upstream generation failed."}` and
  close without `done`; client disconnect stops silently.
- Lifetime bounded by `RAG_STREAM_TIMEOUT_MS` (default 180000 ms).

`POST /v1/chat/completions` with `"stream": true`:

- `200 text/event-stream` with `X-Accel-Buffering: no`.
- Compact `data: <json>` lines (no `event:` names): initial chunk with
  `delta:{"role":"assistant"}`, content chunks with `delta:{"content":"..."}`,
  final chunk with `finish_reason:"stop"` and optional `usage`, then
  `data: [DONE]`.
- Mid-stream upstream error: `data: {"error":{"message":"Upstream generation
  failed.","type":"server_error","code":"upstream_unavailable"}}` followed by
  `data: [DONE]`; no finish chunk.
- Both SSE endpoints are HTTP `POST` with JSON bodies; browser `EventSource` is
  GET-only and cannot set an `Authorization` header.

## 7. Data and mode details relevant to rendering

Query response (`/v1/query` non-stream):

```json
{
  "answer": "Warranty policy: the warranty period is 12 months for all products. [1]",
  "model": "demo-extractive",
  "mode": "hybrid",
  "sources": [
    {
      "citation_id": 1,
      "doc_id": "faq",
      "filename": "faq.md",
      "chunk_index": 0,
      "snippet": "Warranty policy: the warranty period is 12 months for all products.",
      "score": 0.032
    }
  ]
}
```

Legacy query response adds `timings_ms {embed, search, generate, total}` and
source fields `vector_score` and `bm25_score`.

Async job states: `queued`, `running`, `succeeded`, `failed`; terminal success
populates `created` (boolean) and `chunks`; failure `error` has only sanitized
`code` and `message`. `Idempotency-Key` records and terminal jobs expire after
`RAG_JOB_RETENTION_HOURS` (default 168); expired/unknown jobs return `404`.

Health mode labels used by the current UI (`ui-status.js`):

| `embedding_mode` / `generation_mode` | Label | Pill |
| --- | --- | --- |
| `demo` / `demo` | `DEMO (extractive)` | warn |
| `ollama` / `demo` | `Local embeddings · DEMO` | ok |
| `ollama` / `cloud` | `Local embeddings · Cloud generation` | ok/warn by LLM key |
| `cloud` / `demo` | `Cloud embeddings · Demo generation` | ok/warn by embedding key |
| `cloud` / `cloud` | `Cloud embeddings · Cloud generation` | ok/warn by both keys |
| `demo` / `cloud` | `Demo embeddings · Cloud generation` | ok/warn by LLM key |

Current limits/defaults (all configurable; full reference in
`docs/ENV_REFERENCE.md`):

- File/text cap 20 MiB; multipart request cap 25 MiB; ingest JSON cap 21 MiB;
  JSON body cap 64 KiB; max chunks per document 1000; query max chars 4000;
  max doc ids 100; max concurrent ingests 1.
- Rate limits: query 60/min, ingest 10/min, failed auth 30/min; query/ingest
  accept `0` = unlimited; failed-auth must be >= 1.
- Async jobs: workers 1 (1-8), queue capacity 16 (1-1000), retention 168 h,
  cleanup interval 3600000 ms.
- Chunking: `CHUNK_SIZE=800`, `CHUNK_OVERLAP=120`, `EMBED_BATCH_SIZE=32`.
- Timeouts: `AI_PYTHON_TIMEOUT_MS=120000`, `ENGINE_RUST_TIMEOUT_MS=60000`,
  `RAG_HEALTH_PROBE_TIMEOUT_MS=2000`, `RAG_STREAM_TIMEOUT_MS=180000`,
  `LLM_TIMEOUT_SECONDS=60`, `EMBEDDING_TIMEOUT_SECONDS=60`.
- Embedding dimension is persisted by the Rust index; switching embedding
  provider/model with incompatible dimensions returns `409 conflict` until the
  index is reset or re-ingested.

## 8. Source documents in the repository

| Path | Content |
| --- | --- |
| `docs/USAGE.md` | Full deployment, modes, API reference, auth/security, limits, backup/restore, testing, troubleshooting |
| `docs/INTEGRATION.md` | Backend integration examples (curl, Python, Node) and deployment checklist |
| `docs/ENV_REFERENCE.md` | Complete annotated environment variable reference |
| `docs/OPERATIONS.md` | Metrics, structured logs, backup/restore scripts, soak tests |
| `docs/BENCHMARKS.md` | Reproducible benchmark harness and v0.1.0 results |
| `gateway-java/src/main/resources/static/v1/openapi.yaml` | Authoritative OpenAPI 3.1.1 contract |
| `README.md` | Current quick start, release notes, image sizes, and documentation links |
