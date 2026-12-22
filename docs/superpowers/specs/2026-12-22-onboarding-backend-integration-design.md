# Onboarding and Backend Integration Design

**Date:** 2026-12-22
**Status:** Cross-family design review complete (Ready, 0 Critical / 0 Important / 5 Minor folded in; pending user approval)
**Author:** DeepSeek V4.1 Flash 1214 (coordinator)
**Base:** `main` at `1f2eab8` (`v0.2.0` released)

## 1. Context and intent

Two independent read-only audits (Muse Ember 1.1 for install/download; DeepSeek V4.1 Flash 1214 for backend integration) found the same overall picture:

- The demo stack itself is easy once the repository is already checked out: `docker compose up -d --wait` starts a working demo without `.env` or keys, and the public GHCR `0.2.0` images are anonymously pullable.
- The zero-to-running journey is not yet easy enough: there is no documented download/clone step, the release has no assets, `setup.cmd` defaults to a cloud mode that requires an API key, prerequisites are thin, pull cost/time is undocumented, and several examples have Windows/`--dev` traps.
- Backend integration is easy for a single-tenant prototype using JSON/curl, but has friction for a real backend: no runnable examples or SDK, hand-maintained OpenAPI drift, misleading `502` mapping for client-side parse errors, fixed upstream timeouts, demo-tuned limits with silent fallback to defaults, weak readiness semantics, and undocumented effective ingest limits.
- A follow-up security review found cross-provider credential fallback in `ai-python/app/config.py`: independent key and URL fallbacks could send `LLM_API_KEY` to the default OpenCode embedding endpoint, or `OPENCODE_GO_KEY` to a custom `LLM_CHAT_URL` host. This is addressed in §6.8.

The intent is to make the path **download -> run -> integrate into a backend** simple and predictable for new users and single-tenant backends, without turning this release into a production multi-tenant/HA platform.

## 2. Goals, non-goals, and anti-goals

### Goals

1. A new user can go from no local checkout to a running demo stack by following one documented, copy-pasteable path on Windows (PowerShell 5.1 and PowerShell 7) and Linux/macOS.
2. The guided setup scripts default to a no-key demo experience, detect Docker daemon/Compose problems with actionable messages, and isolate demo execution from any existing `.env`.
3. Documentation states prerequisites, download options, approximate first-pull cost, Windows command differences, mode switching, and stop/reset behavior consistently.
4. A backend developer can copy runnable examples for auth, synchronous and asynchronous ingest, idempotent job polling, query/streaming, error handling, and retry policy.
5. The OpenAPI contract is validated in CI and matches documented behavior and actual controllers.
6. Client-side parse/format failures are distinguishable from upstream outages for synchronous and asynchronous `/v1/ingest` without changing other `/v1` paths or legacy `/api`.
7. Upstream, health-probe, and stream timeouts are configurable, validated, and documented with per-endpoint semantics.
8. Limit configuration is validated instead of silently defaulted; rate limits support an explicit unlimited option for query/ingest while auth-failure throttling remains mandatory.
9. A readiness endpoint tells a backend whether the gateway is ready to serve requests, with bounded probes and sanitized, deterministic reasons.
10. Existing `/v1` and legacy `/api` contracts, demo mode, and security boundaries are preserved except for explicitly documented error-response, readiness, and model-discovery corrections.

### Non-goals (deferred to a later phase)

- Dynamic key/tenant management, key rotation APIs, per-document ACLs, or production multi-tenant architecture.
- High availability, externalized state, distributed queue/rate-limit storage, or index/metadata reconciliation.
- Retrieval-only/search endpoint or `generate: false`; richer OpenAI chat parameters; job listing/cancel; signed webhooks; official SDK/generated client (evaluation deferred to Phase 3).
- Custom release asset bundles, new release tags, or publishing releases. Download guidance uses Git clone and the GitHub source ZIP; existing tags remain immutable.

### Anti-goals

- Do not hide required setup steps behind "works on my machine" assumptions.
- Do not weaken security defaults (auth, loopback binding, rate limits) to make demos easier.
- Do not silently ignore invalid configuration values.
- Do not leak secrets, provider URLs, or internal details in health/readiness/error responses.
- Do not break legacy `/api` behavior while improving `/v1`.

## 3. Constraints

- Repository content, docs, UI, comments, and commits remain in English.
- Preserve `/v1` and legacy `/api` contracts and existing tests unless a task explicitly changes them. The intentional `/v1` behavior changes are the ingest error mappings, `/readyz` addition, OpenAPI/doc corrections, model-discovery/streaming-label corrections, limit-validation changes in §6.5, and credential/endpoint pairing validation in §6.8 described below.
- Never read, print, or commit the real `.env`; tests use `.env.example` and temporary files under `.superpowers/` or system temp.
- `RAG_API_KEY` and provider keys must never reach `ai-python`/Ollama; no model weights or secrets in Git/images.
- No Ollama model/image pulls in local tests; no release/tag/push without explicit approval.
- Cross-family review workflow applies: coordinator-authored design/plan reviewed by Muse Ember 1.1 max effort; implementation reviewed cross-family; user approval required before implementation.
- Work on Windows PowerShell 5.1 and PowerShell 7, plus Bash (Linux; macOS best effort).

## 4. Approaches considered

| Approach | Scope | Trade-offs | Decision |
| --- | --- | --- | --- |
| **A - First-use excellence** | Onboarding/download plus single-tenant backend integration fixes and developer experience | Directly fixes both audited problems; small, phased, low contract risk; does not solve multi-tenant/HA | **Chosen by user** |
| B - Multi-tenant production first | Dynamic keys/tenants, ACLs, external state/HA, per-tenant queues, webhooks | Large architectural change; delays basic usability; would require major contract work | Rejected for this phase |
| C - Onboarding only | Download/setup/docs/scripts only | Fastest, but leaves backend integration friction unresolved | Rejected as standalone; Phase 1 of A covers this subset |

Phase 3 items from approach A remain optional and are not part of the approved implementation scope until separately requested.

## 5. Phase 1 design - Download and run

### 5.1 Download and quickstart documentation

- Add an explicit **Download** step before the quick start in `README.md` and `docs/USAGE.md`:
  - `git clone https://github.com/fareloj/hybrid-rag-engine-v2.git` followed by `cd hybrid-rag-engine-v2`;
  - alternative: download the GitHub source ZIP and extract it;
  - no custom release asset bundle is added in this phase.
- Expand prerequisites:
  - Docker Desktop (Windows/macOS) or Docker Engine with Docker Compose v2 (Linux), with the daemon running;
  - support for `docker compose up --wait`;
  - supported image architectures (`linux/amd64`, `linux/arm64`);
  - approximate first-pull download size and disk footprint for the three `0.2.0` images, measured from registry manifest/layer metadata during implementation and dated. Record `linux/amd64` and `linux/arm64` figures separately (or label the measured architecture explicitly); avoid invented numbers.
- Keep the canonical demo command `docker compose up -d --wait`, with an optional `docker compose pull` first for visible progress.
- Add Windows-specific quick-start notes:
  - use `curl.exe` or `Invoke-RestMethod` in Windows PowerShell 5.1;
  - smoke script command `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke.ps1` (works on PS 5.1; `pwsh` is an alternative, not a prerequisite);
  - PowerShell equivalent for the expose/API-key example instead of bash-only `openssl rand`.
- Make stop/reset instructions consistent:
  - release-only start: `docker compose down`;
  - dev overlay start: `docker compose -f compose.yaml -f compose.dev.yaml down`;
  - `-v` is explicitly destructive and deletes volumes.
- Document mode switching (`409 conflict` on embedding dimension changes) and the reset/re-ingest requirement; keep existing warnings.

### 5.2 Guided setup scripts

Both `scripts/setup.ps1` and `scripts/setup.sh` (and therefore `setup.cmd`) gain a demo mode:

- Add `-Mode demo` / `--mode demo` and make it the first interactive option: **Quick start demo (no keys)**. For a fresh setup it is the default; if an existing `.env` already selects Ollama/local embeddings, preserve the current local-selection default so existing users are not surprised.
- Reading `.env` for the interactive menu default is a single pre-menu exception: it happens only when no explicit `-Mode`/`--mode` is supplied, only to choose the default selection, and never during demo execution. Explicit `-Mode demo`/`--mode demo` skips reading `.env` entirely.
- Demo mode execution semantics:
  - do not create, read, backup, or modify `.env` after mode selection;
  - reject explicit provider/tier/generation/env-file options in demo mode with a clear message;
  - create a temporary empty env file, pass it via `docker compose --env-file <empty-temp-file>` so the repository `.env` is not auto-loaded, and set `AI_MODE=demo`, `EMBEDDING_PROVIDER=demo`, `LLM_PROVIDER=demo` only for the Compose child process; restore the caller environment afterwards and delete the temp file in a `finally`/trap block;
  - use published release images by default; `-Dev`/`--dev` remains the explicit local-build override (still using the empty temp env file and demo overrides);
  - support `-DryRun`/`--dry-run` (prints the Compose command, performs no Docker calls, does not touch `.env`); for demo mode the printed `--env-file` argument is a `<temporary-empty-env-file>` placeholder (or a temp path kept only for the preview) alongside the three demo overrides;
  - print the summary using `GATEWAY_PORT` from the process environment or `8080` (never from `.env`), plus UI/OpenAPI/health URLs;
  - reuse the existing Compose project/volumes; print a note that existing data volumes are reused and that a `409 conflict` after switching embedding modes requires the documented reset (`docker compose down -v`, destructive) or re-ingest. Never delete volumes automatically.
- Prerequisite checks:
  - keep the existing `docker` CLI and `docker compose version` checks;
  - add a `docker info` daemon check in both scripts with actionable messages for Docker Desktop/daemon not running and Linux permission/docker-group problems;
  - skip Docker checks in dry-run; keep Compose file existence checks.
- Non-interactive documentation examples:
  - remove `--dev`/`-Dev` from happy-path examples so they use published images;
  - show local-build overlay commands separately as an explicit opt-in with its build cost;
  - document `-Mode demo`/`--mode demo` and dry-run behavior accurately.
- Clarify `--dry-run`/`-DryRun` in docs: it updates the env file (when in cloud/local mode) and prints commands without executing Docker; in demo mode it does not touch `.env`.
- Update PowerShell/Bash setup test harnesses for demo mode, daemon-check failures, and option validation. Stub-docker tests must capture Compose arguments and child environment, asserting `--env-file` points to an empty temp file, the three demo overrides are set, the temp file is cleaned up, and no `.env`/backup file is created or modified.

### 5.3 Phase 1 acceptance criteria

- README/USAGE contain a complete download -> prerequisites -> demo start -> verify -> stop path with no missing step.
- `setup.cmd`/`setup.ps1`/`setup.sh` demo mode works without keys and without reading/creating/modifying `.env` after mode selection; tests assert empty `--env-file`, demo overrides, cleanup, and no env/backup writes.
- Daemon/Compose prerequisite failures produce actionable errors in both PowerShell and Bash tests.
- Happy-path docs no longer require `--dev`, `pwsh`, or bash-only commands on Windows.
- Existing setup/backup/safety tests and PS 5.1/pwsh/Bash suites pass; no real `.env` is touched.

## 6. Phase 2 design - Backend integration

### 6.1 Integration guide and runnable examples

Add `docs/INTEGRATION.md` (linked from README and USAGE) with task-oriented, copy-pasteable examples in curl, Python 3 standard library, and Node 18+ `fetch`:

- Configure auth (`RAG_API_KEY` 32+ chars, `RAG_AUTH_MODE=api_key` recommended) and start the stack; note loopback default and static key/tenant boundaries.
- Synchronous ingest (`POST /v1/ingest`) with deterministic `doc_id` and metadata.
- Asynchronous ingest (`POST /v1/ingest/jobs`) with `Idempotency-Key`, `202` + `Location`, polling until terminal state, `409 idempotency_conflict`, `503` + `Retry-After`, queue-full behavior, and job retention (168h default).
- Query (`POST /v1/query`) with filters/weights/MMR, zero-hit behavior, and SSE event sequence (`sources`, `delta`, `done`, `error`).
- OpenAI-compatible subset (`/v1/embeddings`, `/v1/chat/completions`, `/v1/models`) with explicit caveats about ignored parameters and unsupported features.
- Error/retry policy: retry only `429`/`503` honoring `Retry-After`; `409` non-retryable; `400/413/415/422` request errors; `502` reserved for transport/5xx/timeouts; send/log `X-Request-Id`.
- Security/deployment checklist: always set a key; static keys/tenants (max 256) are loaded at boot; use one gateway per security boundary or pre-provision `RAG_API_KEYS`/`RAG_API_KEYS_FILE` (mode 600); configure allowed hosts/CORS; metrics token for non-loopback; single gateway instance and paired volumes; backup/restore expectations.
- Effective ingest limits: 20 MiB file cap vs default 1000-chunk cap (~0.6-0.8 MB text), supported formats, no OCR, and how to split/raise `RAG_MAX_CHUNKS_PER_DOC`.
- Verification: execute the curl, Python, and Node examples against a local demo stack during implementation (dev-only execution, no installs in design phase) and record the pass/evidence in the task report; examples must use only standard library/runtime built-ins so they remain copy-pasteable.

### 6.2 OpenAPI validation and contract reconciliation

- Reconcile docs/spec/controllers for known drift:
  - **USAGE multipart filename:** `docs/USAGE.md` currently says path components are stripped/sanitized; `/v1` rejects path separators with `400 validation_error` and only legacy `/api` sanitizes path components. Update USAGE to describe both accurately.
  - **USAGE error table:** add RBAC `403 forbidden` to the `403` row (OpenAPI already documents `Forbidden`), and add a `406 not_acceptable` row. OpenAPI has no 406 component: add a `NotAcceptable` response component and include it on JSON/OpenAI operations that can negotiate content type (at least `/v1/ingest`, `/v1/ingest/jobs`, `/v1/query`, `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`, `/v1/documents`).
  - **USAGE `/v1/query` sources:** `docs/USAGE.md` claims MMR preserves `vector_score`/`bm25_score`; `/v1` sources expose only `score` (`V1Dtos.Source`/OpenAPI `Source` are already score-only), while legacy `/api` preserves the extra fields. Clarify the doc; no YAML change needed for `Source`.
  - **`/v1/models` OpenAPI:** remove the `429` and `503` response entries because `GET /v1/models` is not rate-limited and does not produce those responses; keep `200/401/403/405/500` consistent with the controller.
  - **DELETE response list:** OpenAPI `DELETE /v1/documents/{doc_id}` already lists 502/503; add `500 internal_error` if not covered by a shared component/response audit, and reconcile any other operation missing handler-reachable responses without inventing unreachable codes (do not add 409 unless the controller actually emits it).
  - **Readiness/health docs:** add `/readyz` to OpenAPI/docs and document SSE event payloads plus request/response examples.
- Add deterministic OpenAPI 3.1 validation in CI using a pinned validator (exact package/version and CI step are implementation details) and contract tests for the corrected behavior.

### 6.3 Error mapping for `/v1/ingest`

Scope the new upstream mapping strictly to **sync `POST /v1/ingest`** plus the **async ingest job mapper** (`IngestJobService.mapError`). All other non-legacy `/v1` paths (`/v1/query`, `/v1/embeddings`, `/v1/chat/completions`, documents, etc.) keep today's fallback (409/429/503 special cases, otherwise 502). Legacy `/api` keeps its raw upstream status/detail behavior. Add a contract test pinning that an upstream 422 on `/v1/query` still maps to `502 upstream_unavailable`.

| Upstream (`ai-python`) | `/v1/ingest` sync response | Async job error (`code` / `message`) |
| --- | --- | --- |
| `409` | `409 conflict` (existing) | existing conflict mapping |
| `415` | `415 unsupported_media_type`, detail `Unsupported file type.` | `unsupported_media_type` / `Unsupported file type.` |
| `422` | `422 unprocessable_entity`, detail `The document could not be parsed.` | `unprocessable_entity` / `The document could not be parsed.` |
| `501` (images in demo mode) | `422 unprocessable_entity`, detail `Image ingestion is not supported in demo mode; configure a vision-capable provider.` | `unprocessable_entity` / `Image ingestion is not supported in demo mode; configure a vision-capable provider.` |
| `429` / `503` | `503 service_unavailable` + `Retry-After: 1` (existing) | existing service-unavailable mapping |
| Other upstream 4xx (e.g., provider 400, Ollama-model 404), transport, 5xx, timeouts | `502 upstream_unavailable` (existing generic detail) | `upstream_unavailable` |

- These fixed client-facing details are part of the contract; log technical cause only in structured server logs with `request_id`.
- Update `IngestJobError`/OpenAPI job error enums (`unsupported_media_type`, `unprocessable_entity`) and docs/tests that previously expected `502` for images/parse failures.

### 6.4 Configurable and aligned timeouts

All new numeric values are validated as positive finite numbers (milliseconds/seconds as named); invalid values fail startup with a clear message.

| Layer | Variable | Default | Semantics |
| --- | --- | --- | --- |
| ai-python provider LLM | `LLM_TIMEOUT_SECONDS` | `60` | Per provider LLM HTTP call: non-stream generation, image description (`describe_image`), and streaming LLM request/read-gap timeout. |
| ai-python provider embedding | `EMBEDDING_TIMEOUT_SECONDS` | `60` | Per provider embedding HTTP call/batch, including Ollama embedding calls. |
| gateway -> ai-python | `AI_PYTHON_TIMEOUT_MS` | `120000` | Read timeout for one gateway HTTP request to ai-python. For `/embed`, this covers the whole request, including sequential provider batches (`ceil(chunks / EMBED_BATCH_SIZE)`); for streaming it is the shared gateway client's read timeout. |
| gateway -> engine-rust | `ENGINE_RUST_TIMEOUT_MS` | `60000` | Read timeout for one gateway HTTP request to engine-rust. |
| gateway health/readiness probe | `RAG_HEALTH_PROBE_TIMEOUT_MS` | `2000` | Total per-upstream budget for `/readyz` probes and the streaming chat model probe; timeout is treated as unreachable. |
| gateway SSE lifetime | `RAG_STREAM_TIMEOUT_MS` | `180000` | Existing servlet async timeout for the full SSE response. |

- Expose all variables in `application.yml`/`Settings`, `compose.yaml`, and `.env.example`; keep existing defaults when unset.
- Sizing guidance replaces any single-deadline ordering rule:
  - single-call requests: keep `LLM_TIMEOUT_SECONDS * 1000 < AI_PYTHON_TIMEOUT_MS` so provider timeouts surface before the gateway read timeout;
  - embedding requests: size `AI_PYTHON_TIMEOUT_MS` to cover expected total batch time `ceil(maxChunksPerDoc / EMBED_BATCH_SIZE) * expected batch latency`, not one batch;
  - streaming: streaming uses the same gateway `AiPythonClient` read timeout (`AI_PYTHON_TIMEOUT_MS`, no separate streaming client in this phase) and is also bounded in total by `RAG_STREAM_TIMEOUT_MS`; `RAG_STREAM_TIMEOUT_MS` should exceed `LLM_TIMEOUT_SECONDS * 1000`;
  - gateway logs a startup warning (not a hard failure) when `RAG_STREAM_TIMEOUT_MS < AI_PYTHON_TIMEOUT_MS`; the gateway cannot read the ai-python `LLM_TIMEOUT_SECONDS` value directly, so the LLM-to-stream comparison is documented guidance rather than a gateway startup check.
- Document that Ollama embedding uses `EMBEDDING_TIMEOUT_SECONDS`, image description uses `LLM_TIMEOUT_SECONDS`, and `EMBED_BATCH_SIZE` is validated as an integer in `1..256` (default `32`).

### 6.5 Limits validation and backend tuning guidance

Replace silent fallback-to-default behavior with explicit validation. Existing tests that pass `0`/`-1` to trigger defaults must be updated to pass explicit defaults or assert startup/constructor failures.

| Class / env | Field | Rule | Default |
| --- | --- | --- | --- |
| `LimitsProperties` | `maxQueryChars` | `> 0` | `4000` |
| `LimitsProperties` | `maxJsonBytes` | `> 0` | `65536` |
| `LimitsProperties` | `maxIngestJsonBytes` | `> 0` | `22020096` |
| `LimitsProperties` | `maxDocIds` | `> 0` | `100` |
| `LimitsProperties` | `maxConcurrentIngests` | `> 0` | `1` |
| `LimitsProperties` | `rateLimitQueryPerMinute` | `>= 0`; `0` = unlimited | `60` |
| `LimitsProperties` | `rateLimitIngestPerMinute` | `>= 0`; `0` = unlimited | `10` |
| `LimitsProperties` | `rateLimitAuthFailuresPerMinute` | `>= 1`; unlimited is **not** allowed | `30` |
| `AppProperties` | `chunkSize` | `> 0` | `800` |
| `AppProperties` | `chunkOverlap` | `>= 0` (`0` is valid) | `120` |
| `AppProperties` | `maxFileBytes` | `> 0` | `20971520` |
| `AppProperties` | `maxChunksPerDoc` | `> 0` | `1000` |
| `JobProperties` | workers/queue/retention/cleanup | already strict (`1..8`, `1..1000`, `>=1`, `>=1000`) | existing defaults |
| ai-python `Settings` | `EMBED_BATCH_SIZE` | integer `1..256` | `32` |

- `LimitsProperties()` and other no-arg/default constructors must initialize documented defaults directly (not by delegating zeros through strict validation). `AppProperties` URL fields keep their existing blank-to-default fallback for compatibility; numeric fields are strict.
- Note the fixed Spring multipart caps (`spring.servlet.multipart.max-file-size: 20MB`, `max-request-size: 25MB` in `application.yml`): raising `RAG_MAX_FILE_BYTES` above 20 MiB does not raise the multipart request cap in this phase; document this interaction in limits docs.
- `RateLimitService` must treat `0` as disabled/bypass for query and ingest categories (no bucket creation/consumption) while keeping auth-failure limiting active; auth-failure `0` is rejected at startup.
- Keep safe defaults unchanged. Add a documented backend tuning profile in `.env.example`/`docs/INTEGRATION.md` as a starting point for a single-tenant backend (not defaults), explaining per-key in-memory buckets, reset on restart, and shared quota per key.
- Document the behavior change/upgrade note: previously `0` silently fell back to defaults; now query/ingest `0` means unlimited and auth-failure `0` fails startup.

### 6.6 Readiness endpoint

- Add public `GET /readyz` in the gateway (non-`/v1` path is public under `AuthFilter`; pin this with a test when a key is configured):
  - `200 {"status":"ready"}` when both upstreams are reachable within the probe budget and active provider modes have required configuration;
  - `503 {"status":"not_ready","reasons":[...]}` with sanitized, deduplicated reason codes in deterministic order: `ai_python_unreachable`, `engine_rust_unreachable`, `embedding_provider_config_missing`, `generation_provider_config_missing`, `provider_config_unknown`.
  - Probe both upstreams in parallel with `RAG_HEALTH_PROBE_TIMEOUT_MS` total per upstream; timeout/error => corresponding `*_unreachable` reason. If ai-python is unreachable, do not also emit provider-config reasons.
  - When ai-python is reachable, evaluate its per-capability key booleans (not the combined AND):
    - `embedding_mode`/`generation_mode` = `demo`: ready;
    - `cloud`/`external`: require `embedding_api_key_configured`/`llm_api_key_configured` respectively;
    - `ollama`: configured when ai-python is reachable (model availability is not probed; document this limitation);
    - missing/unknown mode value: `provider_config_unknown`.
  - `/healthz` remains liveness; `/v1/health` keeps its existing response/status contract and semantics.
  - Keep the Compose healthcheck on `/api/health` so `docker compose up --wait` preserves existing startup behavior for intentionally degraded external configurations; document `/readyz` for backend/orchestrator readiness.
- Update docs, OpenAPI, ops guidance, and gateway tests for ready/not-ready/degraded/unreachable/timeout/unknown-mode cases and sanitized payloads.

### 6.7 OpenAI model discovery and streaming label consistency

- Extend ai-python `/health` with sanitized `effective_embedding_model` and `effective_text_model` fields (existing `embedding_model`/`text_model` remain configured-value fields for compatibility):
  - cloud/external: configured model names;
  - ollama embedding: configured `OLLAMA_EMBEDDING_MODEL`; generation demo/cloud as applicable;
  - demo: `demo-embedding-384` / `demo-extractive`.
- `/v1/models` and the streaming/non-streaming model probe consume the raw ai-python health map (the existing `models()` pattern in `OpenAiController`), not the whitelisted `/api/health` map; the `RagOrchestrator.sanitizeAiPythonHealth` whitelist and `/api/health` response contract remain unchanged (no new fields added there).
- `/v1/models` advertisement rules:
  - always include `ragv2`;
  - embedding mode `cloud`/`external`: advertise `effective_embedding_model`; `ollama`: advertise `effective_embedding_model` (Ollama model name); `demo`: advertise no embedding entry beyond `ragv2`;
  - generation mode `cloud`/`external`: advertise `effective_text_model`; `demo`: no text-model entry beyond `ragv2`.
  - Pin all three modes (demo, cloud, ollama) in tests.
- Streaming `/v1/chat/completions` model parity (option a - bounded pre-stream health probe):
  - before writing the first SSE chunk, gateway performs a bounded ai-python health probe (`RAG_HEALTH_PROBE_TIMEOUT_MS`, best-effort; on failure/timeout fall back to requested/`ragv2` as today);
  - if `generation_mode == demo`, all chunks and zero-hit responses use `effective_text_model` (`demo-extractive`); if cloud/external, preserve current requested/`ragv2` streaming behavior (parity claimed for demo mode only);
  - apply the same demo-mode effective-model rule to non-streaming zero-hit responses so streaming and non-streaming zero-hit responses match in both demo and cloud modes: when the generated model is null, the non-streaming zero-hit path performs the same bounded best-effort health probe and falls back to requested/`ragv2` on probe failure/timeout; non-streaming hits continue to prefer the actual generated model;
  - add tests for demo hits/zero-hit streaming and non-streaming, cloud zero-hit, and health-probe timeout fallback.

### 6.8 Credential and endpoint pairing (security fix)

Fix cross-provider credential fallback in `ai-python/app/config.py`; a key must never be sent to an endpoint origin it was not configured for.

- **Generic keys require explicit endpoints:** `LLM_API_KEY` requires an explicit chat endpoint (`LLM_CHAT_URL` or `ENDPOINT_TEXT_OPENCODE`); `EMBEDDING_API_KEY` requires an explicit embedding endpoint (`EMBEDDING_URL` or `ENDPOINT_OPENCODE`). Do not pair a generic key with a default OpenCode endpoint when the corresponding generic URL is absent.
- **Effective key source:** pairing validation applies to the effective key per capability after normal precedence resolution (generic keys override OpenCode keys when both are configured). OpenCode-key rules bind only when `OPENCODE_GO_KEY` is the effective source for that capability; a config with both keys where the generic key/URL pair is effective must load normally.
- **OpenCode key scope:** when `OPENCODE_GO_KEY` is the effective key, it may only be used with OpenCode-designated endpoints (default OpenCode URLs or `ENDPOINT_TEXT_OPENCODE`/`ENDPOINT_OPENCODE`) or a generic override URL whose normalized origin matches the OpenCode default origin (`https://opencode.ai`). It must never be sent to a generic `LLM_CHAT_URL`/`EMBEDDING_URL` on a different origin.
- **Same-origin reuse:** `LLM_API_KEY` may be reused for cloud embeddings only when the embedding URL is explicitly configured (`EMBEDDING_URL` or `ENDPOINT_OPENCODE`) and the effective embedding URL and effective chat URL have the same normalized origin (scheme + lowercase host + effective port); defaults are not reused across capabilities for a generic key. Otherwise `EMBEDDING_API_KEY`/`EMBEDDING_URL` must be configured explicitly. Default endpoints may share `OPENCODE_GO_KEY` only when `OPENCODE_GO_KEY` is the effective source.
- **Malformed URLs:** a URL whose origin cannot be normalized (not `http`/`https`, missing host, or malformed) is an unsafe pairing when its capability is active in cloud mode with a configured key; fail closed with a `ValueError` naming the env var.
- **Fail closed:** when a configured key cannot be safely paired and the affected capability is active in cloud/external mode, fail startup with a `ValueError` naming the relevant env vars (never echo secret values or raw URLs). Missing keys without a conflicting configured key keep the existing runtime `503`/readiness-missing behavior. In demo/Ollama modes, unused cloud keys do not block startup.
- **Setup scripts:** the generic provider help/prompt must not claim blank embedding keys always reuse the LLM key; blank reuse is allowed only when chat and embedding URLs share an origin. When no process/existing embedding key exists and origins match, manage `EMBEDDING_API_KEY` as empty so runtime same-origin reuse applies; keep an existing explicit embedding key when present. If origins differ and no embedding key is provided, setup exits before writing/starting with an actionable message. OpenCode provider setup must not silently pair an OpenCode key with a custom URL on another origin.
- **Docs/tests:** update `.env.example`, `docs/USAGE.md`, and `docs/INTEGRATION.md` with pairing rules/examples; add regression tests for `LLM_API_KEY` + OpenRouter chat + cloud embedding without embedding config, `LLM_API_KEY`-only + demo generation + cloud embedding without URLs, `OPENCODE_GO_KEY` + different-origin `LLM_CHAT_URL`, same-origin explicit reuse success, explicit separate keys success, both-keys generic precedence success, OpenCode key + explicit embedding key/URL with default chat success, generic keys without explicit URLs, malformed URLs, and setup-script validation.

### 6.9 Phase 2 acceptance criteria

- `docs/INTEGRATION.md` examples are executed against a local demo stack during implementation with recorded evidence; they cover auth, sync/async ingest, polling, query/streaming, errors/retries, limits, and deployment boundaries.
- OpenAPI validation passes in CI; all known doc/spec/controller mismatches listed in 6.2 are fixed and covered by contract tests.
- `/v1/ingest` sync and async parse/image errors map to `415`/`422` and matching job codes/messages; other `/v1` paths keep 502 fallback (pinned by test); legacy `/api` behavior unchanged.
- Timeout env variables work in ai-python and gateway, are validated, documented, and present in Compose/.env.example; health-probe timeout bounds `/readyz` and both streaming and non-streaming zero-hit model probes.
- Limit validation table implemented; tests cover query/ingest `0` unlimited, auth-failure `0` startup rejection, invalid numeric limits failing startup, no-arg defaults, and updated existing tests.
- `/readyz` returns correct ready/not-ready results with bounded parallel probes, deterministic sanitized reasons, public access under configured auth, and tests for demo, cloud missing key, ollama, unknown mode, timeout, and unreachable services.
- `/v1/models` filters per mode (demo/cloud/ollama) and streaming/non-streaming demo model labels are consistent, with tests.
- Credential/endpoint pairing rules from §6.8 are implemented in `config.py` and setup scripts, with regression tests proving no cross-origin key reuse and fail-closed behavior; docs/help updated.
- Full affected test suites, Compose config validation, and cross-family reviews pass.

## 7. Deferred Phase 3 (not in this implementation scope)

For a later decision, after Phases 1-2 are validated:

- Retrieval-only/search endpoint or `generate: false`; OpenAI chat filters/params.
- Official SDK or generated client; job list/cancel; signed webhooks.
- Dynamic key/tenant management, per-document ACLs, HA/external state.

## 8. Validation and review process

- Coordinator authors design and implementation plan; one Muse Ember 1.1 max-effort reviewer performs builder-check and cross-family design review.
- User approves the design before implementation planning proceeds.
- Implementation is split into reviewable tasks with tests; each DeepSeek-authored task is reviewed by Ember (scoped re-review after fixes), and final validation covers all changed surfaces.
- Local validation avoids real `.env`, image/model pulls, and release actions; GitHub CI validates Windows/Linux and PowerShell 5.1/pwsh paths as applicable.
- No tag, release, push, merge, or volume deletion without explicit user approval.

## 9. Implementation latitude

- Exact wording of docs and example scripts may be refined during implementation as long as the flows and contracts above are preserved.
- Exact pinned OpenAPI validator package/version, CI step placement, and test file organization are left to the implementation plan.
- Approximate image size/pull-time figures must be measured, not guessed; if measurement is unavailable, document how to inspect pull progress instead of inventing numbers.
