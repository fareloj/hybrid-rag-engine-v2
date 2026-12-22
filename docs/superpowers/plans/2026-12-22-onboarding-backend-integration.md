# Onboarding and Backend Integration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the path from downloading Hybrid RAG Engine v2 to running the demo and integrating it into a single-tenant backend simple, documented, and contract-consistent.

**Architecture:** Phase 1 adds explicit download/prerequisite documentation and a `.env`-isolated demo mode to the PowerShell/Bash setup scripts. Phase 2 adds runnable backend integration examples, strict limit/timeout configuration, bounded readiness and model probes, scoped `/v1/ingest` error mapping, and OpenAPI validation/drift fixes. Existing `/v1`, legacy `/api`, demo mode, and security boundaries are preserved except for the documented contract corrections.

**Tech Stack:** Markdown docs, PowerShell 5.1/7, Bash, Python 3.12 (FastAPI/httpx/pytest/uv), Java 21 (Spring Boot/JUnit/Maven), Docker Compose, YAML/OpenAPI 3.1.1, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-22-onboarding-backend-integration-design.md`

## Global Constraints

- Repository content, docs, UI, comments, and commits are in English.
- Never read, print, or commit the real `C:\RAGv2\.env`; tests use `.env.example` and temporary files under `.superpowers/` or system temp.
- Preserve `/v1` and legacy `/api` contracts and existing tests unless a task explicitly changes them; the intentional `/v1` changes are the ingest error mappings, `/readyz`, OpenAPI/doc corrections, model-discovery/streaming-label corrections, and §6.5 limit validation.
- `RAG_API_KEY` and provider keys never reach `ai-python`/Ollama; no model weights in Git/images.
- No Ollama model/image pulls in local tests; no release/tag/push/merge/volume deletion without explicit user approval.
- Support Windows PowerShell 5.1, PowerShell 7, and Bash (Linux; macOS best effort).
- Follow TDD for behavior changes: write the failing test, verify it fails, implement, verify pass.
- Cross-family review is mandatory: DeepSeek-authored work is reviewed by Muse Ember 1.1 at max effort; fix loops return to the author family and are re-reviewed.
- Version remains `0.2.0`; no tags/releases in this plan.

## Review Focus

- Existing `.env` with cloud keys/port/limits while the user runs demo mode: demo must not load/modify it; Compose receives an empty temp `--env-file`, child-only demo overrides, and summary port from process env/`8080`.
- Docker CLI/Compose installed but daemon down: setup scripts must fail with an actionable daemon message, not a generic compose failure.
- Corrupt/unparseable PDF or demo-mode image upload through `/v1/ingest` (sync and async): returns `415`/`422` or matching job error, never `502`; `/v1/query` upstream `422` remains `502`; legacy `/api` stays raw.
- External mode missing key, Ollama mode, demo mode, unknown mode, and slow/unreachable upstreams on `/readyz`, `/v1/models`, and streaming/non-streaming zero-hit chat: correct readiness reasons, model lists, model labels, and bounded probe fallback.
- Cross-provider credential pairing: generic keys require explicit endpoints, OpenCode keys never follow a different-origin generic URL, and LLM-key reuse for embeddings requires same-origin URLs; unsafe cloud configurations fail closed with clear env-var errors.
- Rate-limit `0` and invalid numeric limits: query/ingest `0` is unlimited, auth-failure `0` fails startup, other invalid values fail startup with clear errors, defaults stay unchanged.

---

### Task 1: Download and onboarding documentation

**Files:**
- Create: `scripts/test_docs.py`
- Modify: `README.md`
- Modify: `docs/USAGE.md`
- Modify: `.github/workflows/ci.yml`

**Interfaces:**
- Produces: `scripts/test_docs.py` (Python `unittest` suite) runnable with `python scripts/test_docs.py`.
- Consumes: existing `scripts/test_monitoring.py` style for text-based doc checks.

- [ ] **Step 1: Write the failing documentation tests**

Create `scripts/test_docs.py` with `unittest.TestCase` tests:
- `test_download_step_before_quick_start`: README and USAGE contain `git clone https://github.com/fareloj/hybrid-rag-engine-v2.git`, `cd hybrid-rag-engine-v2`, a GitHub source ZIP alternative, and the download step appears before `docker compose up -d --wait`.
- `test_prerequisites_and_platform_commands`: both docs contain Docker Desktop/Engine, Docker Compose v2, daemon-running guidance, `linux/amd64`, `linux/arm64`, `curl.exe`, `Invoke-RestMethod`, `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke.ps1`, and a PowerShell key-generation example using `System.Security.Cryptography.RandomNumberGenerator`.
- `test_pull_size_per_architecture`: both docs contain approximate pull-size guidance with `linux/amd64` and `linux/arm64` labels, size units (`MB`/`GB`), and a measurement source/date note; do not assert invented numbers.
- `test_stop_reset_commands_consistent`: docs include release-stack `docker compose down`, dev-overlay down, and a warning that `-v` deletes volumes.

- [ ] **Step 2: Run tests to verify failure**

Run: `python scripts/test_docs.py`
Expected: FAIL because the new download/prerequisite/platform content is missing.

- [ ] **Step 3: Update README.md and docs/USAGE.md**

- Add a **Download** step before Quick start in both docs with `git clone`/`cd` and GitHub source ZIP instructions.
- Expand requirements with Docker Desktop/Engine + Compose v2, daemon running, `--wait` support, supported architectures, and measured approximate pull sizes per architecture. Measure with `docker buildx imagetools inspect` (or the GHCR registry manifest + layer-size metadata using an anonymous token), record the source/date next to the figures, and never guess; if measurement is unavailable, use the design §9 fallback text explaining how to inspect pull progress instead of inventing numbers.
- Add Windows notes: `curl.exe`/`Invoke-RestMethod`, `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke.ps1`, and a PowerShell equivalent for the expose/API-key example using `[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)`.
- Standardize stop/reset commands: `docker compose down`, dev-overlay down, and explicit `-v` destructive warning; preserve existing mode-switch `409`/reset guidance.
- Add a CI step in the `scripts` job (`if: matrix.kind == 'bash'`) running `python3 scripts/test_docs.py`.

- [ ] **Step 4: Run tests to verify pass**

Run: `python scripts/test_docs.py`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add scripts/test_docs.py README.md docs/USAGE.md .github/workflows/ci.yml
git commit -m "docs: add explicit download and onboarding prerequisites"
```

---

### Task 2: Guided setup demo mode and `.env` isolation

**Files:**
- Modify: `scripts/setup.ps1`
- Modify: `scripts/setup.sh`
- Modify: `scripts/test_setup.ps1`
- Modify: `scripts/test_setup.sh`
- Modify: `docs/USAGE.md`
- Modify: `README.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- New accepted mode values: PowerShell `-Mode demo|cloud|local`; Bash `--mode demo|cloud|local`.
- New PowerShell helper `Invoke-DemoSetup`; new Bash helper `run_demo_setup`.
- Existing `Select-InteractiveMode`/`interactive_choose_mode`, `Write-SetupSummary`/`print_summary`, and `Run-Compose`/`run_compose` gain demo behavior.
- Demo child environment overrides: `AI_MODE=demo`, `EMBEDDING_PROVIDER=demo`, `LLM_PROVIDER=demo`.

- [ ] **Step 1: Write failing tests in both setup harnesses**

Extend the stub Docker in `scripts/test_setup.ps1` and `scripts/test_setup.sh` to record Compose arguments, whether the `--env-file` file existed and was zero bytes at call time, and the child env values for `AI_MODE`, `EMBEDDING_PROVIDER`, and `LLM_PROVIDER`. Add tests:
- Demo dry-run with an existing `.env` containing cloud keys and `GATEWAY_PORT=9090`: `-Mode demo -DryRun` exits 0; `.env` unchanged; no backup; output contains `AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo`, `--env-file <temporary-empty-env-file>`, and summary port `8080` (or process-env `GATEWAY_PORT=9191` when set), not `9090`; dry-run message says no `.env` was modified.
- Demo real run with stub Docker: exits 0; `.env` unchanged/no backup; Compose args contain `--env-file <temp-path> -f compose.yaml up -d --wait`; stub saw zero-byte temp env file; temp file is removed after exit; child env has the three demo overrides.
- Demo `-Dev`/`--dev`: Compose args include `-f compose.dev.yaml` while keeping empty temp `--env-file`.
- Demo rejects explicit `-Provider`/`--provider`, `-EmbeddingTier`/`--embedding-tier`, `-Generation`/`--generation`, and `-EnvFile`/`--env-file` with a clear error, no Docker calls, and no `.env` changes.
- Help text and invalid-mode messages accept/list `demo`; update existing expectations that only mention `cloud`/`local`.

- [ ] **Step 2: Run tests to verify failure**

Run: `bash scripts/test_setup.sh` and `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
Expected: FAIL because `demo` mode and isolation do not exist.

- [ ] **Step 3: Implement demo mode in `scripts/setup.ps1`**

- Extend `-Mode` validation/help to `demo|cloud|local`; reject explicit `-EmbeddingTier`, `-Generation`, `-Provider`, and `-EnvFile` in demo mode.
- Change `Select-InteractiveMode` to options `1) Quick start demo (no keys)`, `2) Cloud`, `3) Local embeddings`; default `1`, except default `3` when an existing `.env` selects `EMBEDDING_PROVIDER=ollama` (the only pre-menu `.env` read, skipped for explicit `-Mode`).
- Add `Invoke-DemoSetup`: branch to it immediately after mode+option validation (before `Resolve-Choices` and before all env-file existence/template/directory checks); create a temporary zero-byte env file; for dry-run print `[dry-run] env AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo docker compose --env-file <temporary-empty-env-file> -f compose.yaml ... up -d --wait` without Docker calls or `.env` access; for real runs set the three env vars only around `Run-Compose`, pass `--env-file <temp>`, restore prior env values, and remove the temp file in `finally`. Reuse `Test-Prerequisites` and compose-file checks.
- Update `Write-SetupSummary` demo branch: embedding/generation/modes = demo, port from `$env:GATEWAY_PORT` or `8080` (never `.env`), and demo dry-run message `Dry run: no .env was modified and no Docker commands were executed.` Print a note that existing volumes are reused and mode-change `409` may require documented reset/re-ingest without automatic volume deletion.
- Skip `Resolve-Choices`, env-file existence/template checks, backup/update, and `Update-EnvFile` entirely in demo mode.

- [ ] **Step 4: Implement equivalent demo mode in `scripts/setup.sh`**

- Track explicit option flags (`EMBEDDING_TIER_SET`, `GENERATION_SET`, `PROVIDER_SET`, `ENV_FILE_SET`) during `parse_args`; accept `demo` in mode validation/usage.
- Update `interactive_choose_mode` to the same three options/default rule.
- Add `run_demo_setup` and branch to it immediately after mode+option validation (before `validate_choices` and all env-file existence/template/directory checks); use `mktemp` zero-byte temp env file, `chmod 600`, dry-run placeholder output, child-only env exports around `run_compose`, trap cleanup, summary port from `${GATEWAY_PORT:-8080}`, demo dry-run message, and existing-volume note.
- Skip `validate_choices` cloud resolution, env-file existence/template checks, backup/update, and env_apply entirely in demo mode after validating demo-incompatible options.

- [ ] **Step 5: Update docs and docs tests**

Update `docs/USAGE.md` guided setup menu/options/dry-run wording and `README.md` setup.cmd note; extend `scripts/test_docs.py` to assert `-Mode demo`/`--mode demo`, demo menu wording, and accurate dry-run wording.

- [ ] **Step 6: Run tests to verify pass**

Run: `bash scripts/test_setup.sh`, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`, `pwsh -NoProfile -File scripts/test_setup.ps1` (if available locally), and `python scripts/test_docs.py`.
Expected: PASS on all shells.

- [ ] **Step 7: Commit**

```bash
git add scripts/setup.ps1 scripts/setup.sh scripts/test_setup.ps1 scripts/test_setup.sh docs/USAGE.md README.md scripts/test_docs.py
git commit -m "feat(setup): add isolated no-key demo mode"
```

---

### Task 3: Setup prerequisite daemon check and happy-path examples

**Files:**
- Modify: `scripts/setup.ps1`
- Modify: `scripts/setup.sh`
- Modify: `scripts/test_setup.ps1`
- Modify: `scripts/test_setup.sh`
- Modify: `docs/USAGE.md`
- Modify: `README.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- `Test-Prerequisites` (PowerShell) and `check_prerequisites` (Bash) add a `docker info` daemon check after `docker compose version`.
- Stub Docker env flag: `DOCKER_STUB_FAIL_DAEMON=1` returns exit 1 for `docker info`.

- [ ] **Step 1: Write failing tests**

- Add daemon-failure tests in both setup harnesses: with `DOCKER_STUB_FAIL_DAEMON=1`, non-dry-run setup exits nonzero with message containing `Docker daemon is not reachable`, no `.env` change/backup, and no compose call; dry-run still succeeds without Docker checks.
- Extend `scripts/test_docs.py` to assert the guided-setup noninteractive example block in `docs/USAGE.md` does not use `--dev`/`-Dev` (scope the assertion to that block/section so the separate local-build block may document `--dev`), a separate local-build section documents the overlay cost, `-Mode demo`/`--mode demo` is shown, and dry-run wording distinguishes cloud/local env update from demo no-touch behavior.

- [ ] **Step 2: Run tests to verify failure**

Run: `bash scripts/test_setup.sh`, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`, `python scripts/test_docs.py`
Expected: FAIL because daemon check and doc corrections are missing.

- [ ] **Step 3: Implement prerequisite checks**

Add to `Test-Prerequisites`:
```powershell
& docker info *> $null
if ($LASTEXITCODE -ne 0) {
  Die 'Docker daemon is not reachable. Start Docker Desktop/Engine and try again (Linux: verify your user can access the Docker socket).'
}
```
Add the equivalent `docker info >/dev/null 2>&1 || die "Docker daemon is not reachable. Start Docker Desktop/Engine and try again (Linux: verify your user can access the Docker socket)."` in `check_prerequisites`. Update stub env clean lists for `DOCKER_STUB_FAIL_DAEMON`.

- [ ] **Step 4: Fix docs/examples**

Remove `--dev`/`-Dev` from happy-path noninteractive examples; add a separate optional local-build block; document demo noninteractive commands; update dry-run descriptions and script help text.

- [ ] **Step 5: Run tests to verify pass**

Run: `bash scripts/test_setup.sh`, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`, `python scripts/test_docs.py`.
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add scripts/setup.ps1 scripts/setup.sh scripts/test_setup.ps1 scripts/test_setup.sh docs/USAGE.md README.md scripts/test_docs.py
git commit -m "fix(setup): check Docker daemon and fix happy-path examples"
```

---

### Task 4: Backend integration guide

**Files:**
- Create: `docs/INTEGRATION.md`
- Modify: `README.md`
- Modify: `docs/USAGE.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- Produces: task-oriented integration guide linked from README/USAGE.
- Examples use only curl, Python 3 standard library, and Node 18+ built-in `fetch` (no external packages).

- [ ] **Step 1: Write failing docs tests**

Add `test_integration_guide` to `scripts/test_docs.py`: README/USAGE link to `INTEGRATION.md`; file exists and contains sections/needles: auth (`Authorization: Bearer`, `X-API-Key`), sync ingest, async `/v1/ingest/jobs` with `Idempotency-Key` and polling, `409 idempotency_conflict`, `Retry-After`, query + SSE events (`event: sources`, `event: delta`, `event: done`, `event: error`), OpenAI endpoints/subset caveats, retry/error table (`429`, `503`, `409`, `502`, `X-Request-Id`), deployment checklist (`RAG_API_KEY`, `RAG_API_KEYS_FILE`, `RAG_ALLOWED_HOSTS`, metrics token, single gateway/paired volumes), effective ingest limits (`20 MiB`, `1000`, `RAG_MAX_CHUNKS_PER_DOC`), and code blocks for `curl`, `python3`, and `fetch`; assert absence of external dependency patterns (`import requests`, `from requests`, `npm install`, `require(`) rather than banning ordinary prose containing the word "requests".

- [ ] **Step 2: Run test to verify failure**

Run: `python scripts/test_docs.py`
Expected: FAIL because `docs/INTEGRATION.md` is missing.

- [ ] **Step 3: Write `docs/INTEGRATION.md` and link it**

Include runnable examples for:
1. Auth/start (`RAG_API_KEY`, `RAG_AUTH_MODE=api_key` recommended; loopback default).
2. Sync ingest with deterministic `doc_id` and metadata.
3. Async ingest with `Idempotency-Key`, `202`/`Location`, polling to terminal state, queue-full/retry and retention notes.
4. Query with filters/weights/MMR, zero-hit behavior, and SSE event parsing.
5. OpenAI subset endpoints with ignored-parameter/unsupported-feature caveats.
6. Retry/error table and request-id logging.
7. Security/deployment checklist, static key/tenant boundary, effective ingest limits and chunk-cap guidance, and pointer to the backend tuning profile in `.env.example`.
Link from README and USAGE.

- [ ] **Step 4: Run test to verify pass**

Run: `python scripts/test_docs.py`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add docs/INTEGRATION.md README.md docs/USAGE.md scripts/test_docs.py
git commit -m "docs: add runnable backend integration guide"
```

---

### Task 5: Scoped `/v1/ingest` error mapping

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/ApiExceptionHandler.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/IngestJobService.java`
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/ProblemDetailsHandlingTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/IngestJobServiceTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1IngestJobsTest.java`
- Modify: `docs/USAGE.md`
- Modify: `README.md`

**Interfaces:**
- `ApiExceptionHandler.handleUpstream` maps upstream `415`/`422`/`501` only when `RequestPaths.path(request)` equals `/v1/ingest`; all other `/v1` paths keep existing fallback; legacy `/api` unchanged.
- `IngestJobService.mapError` maps `415`, `422`, `501` for async ingest jobs.
- Exact sync details/messages and job error codes:
  - 415 → `unsupported_media_type` / `Unsupported file type.`
  - 422 → `unprocessable_entity` / `The document could not be parsed.`
  - 501 → `unprocessable_entity` / `Image ingestion is not supported in demo mode; configure a vision-capable provider.`
- Other upstream 4xx/transport/5xx/timeouts remain `502 upstream_unavailable` / `upstream_unavailable`; existing 409/429/503 mappings unchanged.

- [ ] **Step 1: Write failing Java tests**

Add tests asserting:
- Sync `/v1/ingest` with mocked upstream 415/422/501 returns the exact status/code/detail above.
- Sync `/v1/ingest` with upstream 400/404 still returns `502 upstream_unavailable`.
- `/v1/query` with upstream 422 still returns `502 upstream_unavailable`.
- Legacy `/api/documents` with upstream 422 preserves raw legacy behavior.
- `IngestJobService.mapError` returns exact new codes/messages for 415/422/501 and `upstream_unavailable` for 400/404; existing 409/429/503 tests unchanged.

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=ProblemDetailsHandlingTest,IngestJobServiceTest,V1IngestJobsTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=ProblemDetailsHandlingTest,IngestJobServiceTest,V1IngestJobsTest test`

Expected: FAIL on new error mappings.

- [ ] **Step 3: Implement scoped mapping**

- Add `private static boolean isV1IngestPath(HttpServletRequest request)` using `RequestPaths.path(request)` equals `"/v1/ingest"`.
- In `handleUpstream`, after the legacy branch and before the existing 409/429/503 branches, add the ingest-only 415/422/501 branches with exact fixed messages; do not alter other paths or legacy branch.
- Add the three branches in `IngestJobService.mapError` with exact messages.
- Update `openapi.yaml` `IngestJobError.code` enum to include `unsupported_media_type` and `unprocessable_entity` and update ingest error descriptions.
- Update `docs/USAGE.md` and `README.md` image/parse mapping text (`501`/`422` no longer `502`).

- [ ] **Step 4: Run tests to verify pass**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=ProblemDetailsHandlingTest,IngestJobServiceTest,V1IngestJobsTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=ProblemDetailsHandlingTest,IngestJobServiceTest,V1IngestJobsTest test`

Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway-java/src/main/java/com/ragv2/gateway/controller/ApiExceptionHandler.java gateway-java/src/main/java/com/ragv2/gateway/service/IngestJobService.java gateway-java/src/main/resources/static/v1/openapi.yaml gateway-java/src/test/java/com/ragv2/gateway/ProblemDetailsHandlingTest.java gateway-java/src/test/java/com/ragv2/gateway/IngestJobServiceTest.java gateway-java/src/test/java/com/ragv2/gateway/V1IngestJobsTest.java docs/USAGE.md README.md
git commit -m "fix(api): map ingest parse failures to client errors"
```

---

### Task 6: Configurable timeout settings

**Files:**
- Modify: `ai-python/app/config.py`
- Modify: `ai-python/app/llm_client.py`
- Modify: `ai-python/tests/test_config.py`
- Modify: `ai-python/tests/test_llm_client.py`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/TimeoutProperties.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/AiPythonClient.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/EngineRustClient.java`
- Modify: `gateway-java/src/main/resources/application.yml`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/TimeoutPropertiesTest.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/TimeoutWarningTest.java`
- Modify: `compose.yaml`
- Modify: `.env.example`
- Modify: `docs/USAGE.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- ai-python `Settings` keeps `timeout_seconds: float = 60.0` for compatibility and adds `llm_timeout_seconds: float = 60.0` and `embedding_timeout_seconds: float = 60.0`; all validated positive finite in `__post_init__`.
- Env vars: `LLM_TIMEOUT_SECONDS`, `EMBEDDING_TIMEOUT_SECONDS` (ai-python); `AI_PYTHON_TIMEOUT_MS`, `ENGINE_RUST_TIMEOUT_MS`, `RAG_HEALTH_PROBE_TIMEOUT_MS`, `RAG_STREAM_TIMEOUT_MS` (gateway).
- New gateway record `TimeoutProperties(int aiPythonMs, int engineRustMs, int healthProbeMs, int streamTimeoutMs)` with defaults `(120000, 60000, 2000, 180000)`, a no-arg constructor using those defaults, compact constructor validating all `> 0`, and a SLF4J warning when `streamTimeoutMs < aiPythonMs`. Register it in `GatewayApplication`'s `@EnableConfigurationProperties({...})` list. `application.yml` keys under `rag.timeouts`: `ai-python-ms: ${AI_PYTHON_TIMEOUT_MS:120000}`, `engine-rust-ms: ${ENGINE_RUST_TIMEOUT_MS:60000}`, `health-probe-ms: ${RAG_HEALTH_PROBE_TIMEOUT_MS:2000}`, `stream-timeout-ms: ${RAG_STREAM_TIMEOUT_MS:180000}`. The existing `spring.mvc.async.request-timeout: ${RAG_STREAM_TIMEOUT_MS:180000}` remains the runtime async timeout; `rag.timeouts.stream-timeout-ms` is validation/warning-only.

- [ ] **Step 1: Write failing tests**

- Python `test_config.py`: env overrides load values; defaults are 60; invalid (`0`, `-1`, `nan`, `inf`, `abc`) raise `ValueError`.
- Python `test_llm_client.py`: create test `Settings` with distinct sentinels (`llm_timeout_seconds=11`, `embedding_timeout_seconds=22`, `timeout_seconds=60`) and assert the httpx request timeout extension/read timeout for cloud embed and Ollama embed equals 22, while generate, describe_image, and stream equal 11; pooled client behavior remains unchanged.
- Java `TimeoutPropertiesTest`: defaults/no-arg constructor, valid constructor, zero/negative rejection for each field, and Spring-context registration assertion (include `V1ApiTest` in the pass run to prove the `@SpringBootTest` context resolves the bean). `TimeoutWarningTest` uses a Logback `ListAppender` (pattern from `RagOrchestratorTest`) to assert the `streamTimeoutMs < aiPythonMs` warning is emitted.
- Add `scripts/test_docs.py` assertions that `.env.example` and `docs/USAGE.md` include all new env names and the timeout semantics table/defaults.

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_config.py tests/test_llm_client.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_config.py tests/test_llm_client.py -v`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=TimeoutPropertiesTest,TimeoutWarningTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=TimeoutPropertiesTest,TimeoutWarningTest test`

Expected: FAIL because fields/class do not exist.

- [ ] **Step 3: Implement ai-python timeouts**

- Add the two Settings fields, parse env with positive-finite validation, and raise clear `ValueError` on invalid values.
- Pass per-request `timeout=` on the shared `httpx.AsyncClient` for embed/Ollama (`embedding_timeout_seconds`) and generate/describe_image/stream (`llm_timeout_seconds`); keep one pooled client.
- Update compose `ai-python` environment and `.env.example` defaults/comments.

- [ ] **Step 4: Implement gateway timeouts**

- Add `TimeoutProperties` and register it in `GatewayApplication`'s `@EnableConfigurationProperties` allow-list with validation and the stream-vs-ai-python warning.
- Add `rag.timeouts` entries in `application.yml` using the exact env names/defaults above; keep `spring.mvc.async.request-timeout` reading `RAG_STREAM_TIMEOUT_MS` directly.
- Update `AiPythonClient`/`EngineRustClient` autowired constructors to use `TimeoutProperties` for read timeouts; preserve existing test constructors with defaults.
- Add gateway env vars to `compose.yaml`/`.env.example`; document per-endpoint semantics/sizing guidance in `docs/USAGE.md` (including embed batch total and Ollama/describe-image assignment).

- [ ] **Step 5: Run tests to verify pass**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_config.py tests/test_llm_client.py tests/test_llm_client_pooling.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_config.py tests/test_llm_client.py tests/test_llm_client_pooling.py -v`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=TimeoutPropertiesTest,TimeoutWarningTest,AiPythonClientStreamTest,V1ApiTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=TimeoutPropertiesTest,TimeoutWarningTest,AiPythonClientStreamTest,V1ApiTest test`
- `python scripts/test_docs.py`

Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add ai-python/app/config.py ai-python/app/llm_client.py ai-python/tests/test_config.py ai-python/tests/test_llm_client.py gateway-java/src/main/java/com/ragv2/gateway/config/TimeoutProperties.java gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java gateway-java/src/main/java/com/ragv2/gateway/client/AiPythonClient.java gateway-java/src/main/java/com/ragv2/gateway/client/EngineRustClient.java gateway-java/src/main/resources/application.yml gateway-java/src/test/java/com/ragv2/gateway/TimeoutPropertiesTest.java gateway-java/src/test/java/com/ragv2/gateway/TimeoutWarningTest.java compose.yaml .env.example docs/USAGE.md scripts/test_docs.py
git commit -m "feat(config): make upstream and stream timeouts configurable"
```

---

### Task 7: Strict limit validation and backend tuning profile

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/config/LimitsProperties.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/config/AppProperties.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/RateLimitService.java`
- Modify: `ai-python/app/config.py`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/RateLimitServiceTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/IngestJobServiceTest.java` (regression only)
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/SecurityFiltersTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/SecurityPropertiesTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/IngestOutcomeCountingTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/MetricsWiringTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/UpsertIngestTest.java` (constructor values if needed)
- Create: `gateway-java/src/test/java/com/ragv2/gateway/config/LimitsPropertiesTest.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/config/AppPropertiesTest.java`
- Modify: `ai-python/tests/test_config.py`
- Modify: `.env.example`
- Modify: `docs/USAGE.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- `LimitsProperties`: `maxQueryChars/maxJsonBytes/maxIngestJsonBytes/maxDocIds/maxConcurrentIngests > 0`; query/ingest rate limits `>= 0` (`0` unlimited); auth-failure rate limit `>= 1`; no-arg constructor directly sets documented defaults.
- `AppProperties`: `chunkSize/maxFileBytes/maxChunksPerDoc > 0`; `chunkOverlap >= 0` (0 valid); URL blank fallback unchanged; numeric violations throw `IllegalArgumentException`.
- `RateLimitService.tryConsume` returns allowed immediately without bucket creation for query/ingest when configured rate is `0`; auth-failure limiting remains active.
- ai-python `EMBED_BATCH_SIZE` must be integer `1..256` (default `32`), else startup `ValueError`.
- `JobProperties` remains already strict; add regression assertions only.

- [ ] **Step 1: Write failing tests**

- `LimitsPropertiesTest`: no-arg defaults; valid values; query/ingest `0` accepted; auth-failure `0` and negative values throw; all other non-positive fields throw.
- `RateLimitServiceTest`: query/ingest `0` allows repeated calls and creates no bucket/rejection metrics; positive limits still throttle.
- `AppPropertiesTest`: defaults/valid values; `chunkOverlap=0` accepted; invalid numeric fields throw.
- `IngestJobServiceTest`: assert existing `JobProperties` validation tests remain (no behavior change).
- Python `test_config.py`: `EMBED_BATCH_SIZE` `1`/`256` accepted; `0`/`-1`/`257`/`abc` raise `ValueError`.
- `SecurityPropertiesTest`: replace the `new LimitsProperties(0, -1, 0, 0, 0, 0, 0, 0).maxJsonBytes() == 65536` fallback assertion with a validation-throws assertion for the new strict constructor.
- Update existing tests passing `0`/`-1` to obtain defaults to pass valid values or assert validation.
- `scripts/test_docs.py`: assert USAGE limits table and `.env.example` document `0 = unlimited` for query/ingest, auth-failure must be positive, upgrade note, and backend tuning profile example.

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=LimitsPropertiesTest,AppPropertiesTest,RateLimitServiceTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=LimitsPropertiesTest,AppPropertiesTest,RateLimitServiceTest test`
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_config.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_config.py -v`

Expected: FAIL.

- [ ] **Step 3: Implement validation and unlimited behavior**

- Implement strict compact constructors with property-specific error messages; make no-arg `LimitsProperties()` directly set `(4000, 65536, 22020096, 100, 1, 60, 10, 30)`.
- Update `RateLimitService.tryConsume`/`capacityFor` for query/ingest zero bypass; keep auth-failure positive.
- Make `AppProperties` numeric fields strict; update all tests constructing invalid placeholders to valid defaults.
- Validate `EMBED_BATCH_SIZE` in `ai-python/app/config.py` (`1..256`).
- Add backend tuning profile comments in `.env.example` and document semantics/upgrade note in `docs/USAGE.md`.

- [ ] **Step 4: Run tests to verify pass**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=LimitsPropertiesTest,AppPropertiesTest,RateLimitServiceTest,IngestJobServiceTest,SecurityFiltersTest,SecurityPropertiesTest,IngestOutcomeCountingTest,MetricsWiringTest,UpsertIngestTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=LimitsPropertiesTest,AppPropertiesTest,RateLimitServiceTest,IngestJobServiceTest,SecurityFiltersTest,SecurityPropertiesTest,IngestOutcomeCountingTest,MetricsWiringTest,UpsertIngestTest test`
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_config.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_config.py -v`
- `python scripts/test_docs.py`

Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway-java/src/main/java/com/ragv2/gateway/config/LimitsProperties.java gateway-java/src/main/java/com/ragv2/gateway/config/AppProperties.java gateway-java/src/main/java/com/ragv2/gateway/controller/RateLimitService.java ai-python/app/config.py gateway-java/src/test/java/com/ragv2/gateway/RateLimitServiceTest.java gateway-java/src/test/java/com/ragv2/gateway/IngestJobServiceTest.java gateway-java/src/test/java/com/ragv2/gateway/SecurityFiltersTest.java gateway-java/src/test/java/com/ragv2/gateway/SecurityPropertiesTest.java gateway-java/src/test/java/com/ragv2/gateway/IngestOutcomeCountingTest.java gateway-java/src/test/java/com/ragv2/gateway/MetricsWiringTest.java gateway-java/src/test/java/com/ragv2/gateway/UpsertIngestTest.java gateway-java/src/test/java/com/ragv2/gateway/config/LimitsPropertiesTest.java gateway-java/src/test/java/com/ragv2/gateway/config/AppPropertiesTest.java ai-python/tests/test_config.py .env.example docs/USAGE.md scripts/test_docs.py
git commit -m "fix(config): validate limits and allow unlimited query/ingest rate limits"
```

---

### Task 8: Bounded readiness endpoint

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/service/HealthProbeService.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/service/ReadinessService.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/HealthController.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/HealthProbeServiceTest.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/ReadinessServiceTest.java`
- Create: `gateway-java/src/test/java/com/ragv2/gateway/ReadinessEndpointTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/ApiKeyAuthIntegrationTest.java`
- Modify: `docs/USAGE.md`
- Modify: `docs/INTEGRATION.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- `HealthProbeService`: constructor `(AiPythonClient, EngineRustClient, TimeoutProperties)`; methods `Map<String,Object> aiPythonHealth()` and `Map<String,Object> engineRustHealth()` returning raw health maps, bounded by `TimeoutProperties.healthProbeMs()`; timeout/error returns `Map.of("status", "unreachable")`.
- `ReadinessService`: constructor `(HealthProbeService)`; method `ReadinessResult readiness()` with record `ReadinessResult(String status, List<String> reasons)`.
- Reason order: `ai_python_unreachable`, `engine_rust_unreachable`, `embedding_provider_config_missing`, `generation_provider_config_missing`, `provider_config_unknown`; unreachable ai-python suppresses provider-config reasons.
- `GET /readyz` public: `200 {"status":"ready"}` or `503 {"status":"not_ready","reasons":[...]}`.

- [ ] **Step 1: Write failing tests**

- `HealthProbeServiceTest`: individual probes return raw health maps; slow client times out within `healthProbeMs` and returns unreachable map; exceptions return unreachable.
- `ReadinessServiceTest`: reason evaluation cases plus a parallel-probe timing assertion (two probes each taking near the probe budget complete in roughly one budget, not two, via `CompletableFuture` on a virtual-thread executor; joins with per-upstream budget).
- `ReadinessEndpointTest` (MockMvc): demo healthy → 200 ready; cloud missing embedding key → 503 `embedding_provider_config_missing`; missing generation key → `generation_provider_config_missing`; both missing → deterministic both reasons; ollama embedding + demo generation → 200; missing/unknown mode → `provider_config_unknown`; ai-python unreachable → only `ai_python_unreachable`; engine-rust unreachable → `engine_rust_unreachable`; both unreachable → both in order; sanitized body (no URLs/secrets).
- Auth test: with a configured API key, `GET /readyz` without auth returns readiness status (not 401).

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=HealthProbeServiceTest,ReadinessServiceTest,ReadinessEndpointTest,ApiKeyAuthIntegrationTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=HealthProbeServiceTest,ReadinessServiceTest,ReadinessEndpointTest,ApiKeyAuthIntegrationTest test`

Expected: FAIL because classes/endpoint do not exist.

- [ ] **Step 3: Implement services and endpoint**

- Implement `HealthProbeService` using a shared virtual-thread executor and `CompletableFuture.orTimeout(timeoutProperties.healthProbeMs(), MILLISECONDS)`; normalize non-map/exception/timeouts to unreachable.
- Implement `ReadinessService` running both `HealthProbeService` probes in parallel via `CompletableFuture` on a virtual-thread executor and joining with the per-upstream budget, with deterministic reason evaluation using per-capability booleans from raw ai-python health (`embedding_api_key_configured`, `llm_api_key_configured`) and modes (`demo`/`cloud`/`external`/`ollama` rules from the spec).
- Add `/readyz` mapping in `HealthController` returning 200/503; keep `/healthz` unchanged and keep `/v1/health` contract unchanged; Compose healthcheck remains `/api/health`.
- Update docs (`USAGE.md`, `INTEGRATION.md`) and docs tests.

- [ ] **Step 4: Run tests to verify pass**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=HealthProbeServiceTest,ReadinessServiceTest,ReadinessEndpointTest,ApiKeyAuthIntegrationTest,HealthContractTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=HealthProbeServiceTest,ReadinessServiceTest,ReadinessEndpointTest,ApiKeyAuthIntegrationTest,HealthContractTest test`
- `python scripts/test_docs.py`

Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add gateway-java/src/main/java/com/ragv2/gateway/service/HealthProbeService.java gateway-java/src/main/java/com/ragv2/gateway/service/ReadinessService.java gateway-java/src/main/java/com/ragv2/gateway/controller/HealthController.java gateway-java/src/test/java/com/ragv2/gateway/HealthProbeServiceTest.java gateway-java/src/test/java/com/ragv2/gateway/ReadinessServiceTest.java gateway-java/src/test/java/com/ragv2/gateway/ReadinessEndpointTest.java gateway-java/src/test/java/com/ragv2/gateway/ApiKeyAuthIntegrationTest.java docs/USAGE.md docs/INTEGRATION.md scripts/test_docs.py
git commit -m "feat(ops): add bounded readiness endpoint"
```

---

### Task 9: OpenAI model discovery and streaming label consistency

**Files:**
- Modify: `ai-python/app/main.py`
- Modify: `ai-python/tests/test_demo_mode.py`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiController.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/OpenAiEmbeddingsModelsTest.java`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1ChatCompletionsTest.java`
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml`
- Modify: `docs/USAGE.md`

**Interfaces:**
- ai-python `/health` adds `effective_embedding_model` and `effective_text_model`; existing `embedding_model`/`text_model` remain configured values.
- `OpenAiController` uses `HealthProbeService.aiPythonHealth()` raw map for `/v1/models` and streaming/zero-hit model probe; `RagOrchestrator.sanitizeAiPythonHealth` and `/api/health` remain unchanged.
- Model rules: demo → only `ragv2`; cloud/external → `effective_embedding_model` and `effective_text_model`; ollama embedding → `effective_embedding_model` (Ollama model), generation demo → no text model; cloud generation → `effective_text_model`; missing/unknown mode or blank/non-string effective model → no advertisement for that capability beyond `ragv2`. Migrate existing `OpenAiEmbeddingsModelsTest` stub health maps to include `embedding_mode`/`generation_mode` and `effective_embedding_model`/`effective_text_model`.
- Streaming demo hits/zero-hit and non-stream demo zero-hit use `effective_text_model` (`demo-extractive`); cloud preserves requested/`ragv2` streaming and zero-hit behavior; probe timeout falls back to requested/`ragv2`.

- [ ] **Step 1: Write failing tests**

- Python `test_demo_mode.py`: `/health` effective fields for demo (`demo-embedding-384`, `demo-extractive`), cloud (configured names), and ollama embedding + demo generation.
- Gateway `OpenAiEmbeddingsModelsTest`: update existing stubs with mode/effective fields and add model-list tests for demo/cloud/ollama health maps; assert demo has only `ragv2`, cloud has both configured models, ollama has Ollama embedding model, and missing/unknown mode or blank/non-string effective model adds nothing beyond `ragv2`.
- Gateway `V1ChatCompletionsTest`: streaming demo hit chunks all use `demo-extractive`; streaming demo zero-hit uses `demo-extractive`; non-stream demo zero-hit uses `demo-extractive`; cloud zero-hit uses requested/`ragv2`; slow/failed health probe falls back to requested/`ragv2`.

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_demo_mode.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_demo_mode.py -v`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=OpenAiEmbeddingsModelsTest,V1ChatCompletionsTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=OpenAiEmbeddingsModelsTest,V1ChatCompletionsTest test`

Expected: FAIL.

- [ ] **Step 3: Implement effective health fields and gateway behavior**

- Add effective model fields to ai-python health using configured values and mode-specific demo/Ollama names; keep existing health fields unchanged.
- Inject `HealthProbeService` into `OpenAiController` (update constructor wiring/tests) and use bounded probe for `/v1/models`, streaming before first chunk, and non-stream zero-hit only when generated model is null.
- Apply per-mode model list filtering and demo streaming/zero-hit model selection; preserve non-stream hits using actual model.
- Update OpenAPI/USAGE descriptions for model discovery and streaming labels.

- [ ] **Step 4: Run tests to verify pass**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_demo_mode.py tests/test_generate_stream.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_demo_mode.py tests/test_generate_stream.py -v`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=OpenAiEmbeddingsModelsTest,V1ChatCompletionsTest,OpenAiValidationTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=OpenAiEmbeddingsModelsTest,V1ChatCompletionsTest,OpenAiValidationTest test`

Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add ai-python/app/main.py ai-python/tests/test_demo_mode.py gateway-java/src/main/java/com/ragv2/gateway/controller/OpenAiController.java gateway-java/src/test/java/com/ragv2/gateway/OpenAiEmbeddingsModelsTest.java gateway-java/src/test/java/com/ragv2/gateway/V1ChatCompletionsTest.java gateway-java/src/main/resources/static/v1/openapi.yaml docs/USAGE.md
git commit -m "fix(api): align model discovery and streaming labels with effective mode"
```

---

### Task 10: OpenAPI validation and contract reconciliation

**Files:**
- Create: `scripts/validate_openapi.py`
- Create: `scripts/requirements-openapi.txt`
- Modify: `.github/workflows/ci.yml`
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml`
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1OpenApiTest.java`
- Modify: `docs/USAGE.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- `scripts/requirements-openapi.txt` pins `openapi-spec-validator==0.9.0` and `PyYAML==6.0.4`.
- `scripts/validate_openapi.py` loads `gateway-java/src/main/resources/static/v1/openapi.yaml` with `yaml.safe_load`, calls `openapi_spec_validator.validate(spec)`, prints a success line, exits non-zero on invalid spec.
- CI adds a python-job step: `uv run --no-project --with openapi-spec-validator==0.9.0 --with PyYAML==6.0.4 python scripts/validate_openapi.py`.

- [ ] **Step 1: Write failing contract tests**

Add `V1OpenApiTest` assertions:
- `/v1/models` has no `429` or `503` responses.
- `NotAcceptable` (Problem Details 406) and `OpenAiNotAcceptable` components exist and are referenced on the appropriate operations (`NotAcceptable` on `/v1/ingest`, `/v1/ingest/jobs`, `/v1/query`, `/v1/documents`; `OpenAiNotAcceptable` on `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`).
- `/readyz` exists with `200`/`503` and empty security; `ReadinessResponse` schema exists.
- `IngestJobError` enum includes `unsupported_media_type` and `unprocessable_entity`.
- `DELETE /v1/documents/{doc_id}` includes `500`; no invented `409`.
- SSE descriptions/examples mention `sources`, `delta`, `done`, `error` for query/chat streams.
Add `scripts/test_docs.py` assertions for USAGE multipart filename (`/v1` rejects path separators, legacy sanitizes), error table includes RBAC `forbidden` and `406 not_acceptable`, and `/v1/query` source fields note score-only vs legacy extra fields.

- [ ] **Step 2: Run tests to verify failure**

Run:
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=V1OpenApiTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=V1OpenApiTest test`
- `python scripts/test_docs.py`

Expected: FAIL on missing components/responses/docs.

- [ ] **Step 3: Implement validator and contract fixes**

- Add `scripts/requirements-openapi.txt` (`openapi-spec-validator==0.9.0`, `PyYAML==6.0.4`) and `scripts/validate_openapi.py`; add CI step in `.github/workflows/ci.yml` python job using the same pinned `uv run --no-project --with ...` command.
- Update `openapi.yaml`: add `NotAcceptable`/`OpenAiNotAcceptable` components and refs; remove `/v1/models` 429/503; add `/readyz` and `ReadinessResponse`; add DELETE `500`; add SSE examples/descriptions; ensure ingest/job error enums/descriptions match Task 5.
- Update `docs/USAGE.md` for multipart filename, error table 403/406, query source fields, and health/readiness/model docs; update `scripts/test_docs.py`.

- [ ] **Step 4: Run tests to verify pass**

Run:
- `uv run --no-project --with openapi-spec-validator==0.9.0 --with PyYAML==6.0.4 python scripts/validate_openapi.py`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B -Dtest=V1OpenApiTest test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B -Dtest=V1OpenApiTest test`
- `python scripts/test_docs.py`

Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add scripts/validate_openapi.py scripts/requirements-openapi.txt .github/workflows/ci.yml gateway-java/src/main/resources/static/v1/openapi.yaml gateway-java/src/test/java/com/ragv2/gateway/V1OpenApiTest.java docs/USAGE.md scripts/test_docs.py
git commit -m "ci(api): validate OpenAPI and reconcile contract docs"
```

---

### Task 11: Credential and endpoint pairing security fix

**Files:**
- Modify: `ai-python/app/config.py`
- Modify: `ai-python/app/llm_client.py`
- Create: `ai-python/tests/test_credential_pairing.py`
- Modify: `ai-python/tests/test_config.py`
- Modify: `ai-python/tests/test_provider_config.py`
- Modify: `scripts/setup.ps1`
- Modify: `scripts/setup.sh`
- Modify: `scripts/test_setup.ps1`
- Modify: `scripts/test_setup.sh`
- Modify: `.env.example`
- Modify: `docs/USAGE.md`
- Modify: `docs/INTEGRATION.md`
- Modify: `scripts/test_docs.py`

**Interfaces:**
- `config.py` helpers: `_origin(url: str) -> tuple[str, str, int] | None` using `urllib.parse.urlsplit` (http/https only, lowercase host, default port normalized); constants for default OpenCode chat/embedding URLs.
- Pairing rules implemented in `load_settings` and applied to the **effective key source per capability after normal precedence resolution** (generic keys override OpenCode keys when both are configured; OpenCode rules bind only when `OPENCODE_GO_KEY` is the effective source):
  - `LLM_API_KEY` requires explicit chat URL (`LLM_CHAT_URL` or `ENDPOINT_TEXT_OPENCODE`); `EMBEDDING_API_KEY` requires explicit embedding URL (`EMBEDDING_URL` or `ENDPOINT_OPENCODE`).
  - `OPENCODE_GO_KEY` allowed only for OpenCode-designated endpoints (default or `ENDPOINT_*`) or generic URLs with origin equal to `https://opencode.ai`; a both-keys config with explicit generic URLs uses the generic key and loads normally.
  - `LLM_API_KEY` reused for cloud embeddings only when embedding URL is explicitly configured (`EMBEDDING_URL` or `ENDPOINT_OPENCODE`) and effective embedding/chat origins match; default OpenCode URLs are never reused for a generic key (including LLM_API_KEY-only + demo generation + cloud embedding with no URLs → `ValueError` naming `EMBEDDING_URL`/`ENDPOINT_OPENCODE`). Default endpoints may share `OPENCODE_GO_KEY` only when it is the effective source.
  - Unsafe pairing for an active cloud/external capability raises `ValueError` naming env vars (no secrets/raw URLs); missing keys without conflicting configured keys retain 503/readiness behavior; demo/Ollama modes ignore unused cloud keys. A `None` origin (malformed/non-http URL) for an active cloud capability with a configured key is an unsafe pairing (`ValueError` naming the env var).
- Setup helpers: `Get-NormalizedOrigin`/`Test-SameOriginUrl` in `setup.ps1` and `url_origin` in `setup.sh`; generic provider blank embedding key allowed only when chat/embedding origins match; when no process/existing embedding key exists and origins match, manage `EMBEDDING_API_KEY` as empty (runtime same-origin reuse) instead of copying the LLM key, while keeping an existing explicit embedding key; OpenCode provider rejects `OPENCODE_GO_KEY` paired with a custom URL on another origin unless key came from explicit `LLM_API_KEY`.

- [ ] **Step 1: Write failing Python security tests**

Create `test_credential_pairing.py` with tests:
- `test_llm_key_with_openrouter_chat_rejects_default_opencode_embedding`: `LLM_API_KEY=sk-openrouter`, `LLM_CHAT_URL=https://openrouter.ai/api/v1/chat/completions`, cloud embedding active, no embedding key/URL → `ValueError` naming `EMBEDDING`.
- `test_llm_key_reused_for_same_origin_embedding`: same chat URL + `EMBEDDING_URL=https://openrouter.ai/api/v1/embeddings` → `settings.embedding_api_key == "sk-openrouter"`.
- `test_llm_key_rejected_for_different_origin_embedding_url`: chat OpenRouter + `EMBEDDING_URL=https://generativelanguage.googleapis.com/v1beta/openai/embeddings` without embedding key → `ValueError`.
- `test_explicit_embedding_key_allows_different_origin`: explicit `EMBEDDING_API_KEY` + Gemini URL with OpenRouter chat → loads with separate keys.
- `test_opencode_key_rejected_with_other_origin_chat_url`: `OPENCODE_GO_KEY` + `LLM_CHAT_URL=https://openrouter.ai/api/v1/chat/completions` with cloud generation → `ValueError` naming `OPENCODE_GO_KEY`/`LLM_CHAT_URL`.
- `test_opencode_key_allowed_with_default_and_same_origin_urls`: `OPENCODE_GO_KEY` only → both keys equal; same-origin `https://OPENCODE.AI:443/...` override allowed; `ENDPOINT_*` overrides allowed.
- `test_opencode_key_rejected_with_other_origin_embedding_url`: `OPENCODE_GO_KEY` + different-origin `EMBEDDING_URL` with cloud embeddings → `ValueError`.
- `test_generic_keys_require_explicit_urls_when_cloud_active`: `LLM_API_KEY` without chat URL and `EMBEDDING_API_KEY` without embedding URL each raise `ValueError` when their capability is cloud; `LLM_API_KEY`-only + demo generation + cloud embedding + no URLs raises `ValueError` naming `EMBEDDING_URL`/`ENDPOINT_OPENCODE`; `LLM_CHAT_URL=not-a-url` + `LLM_API_KEY` + cloud generation raises `ValueError`.
- `test_both_keys_generic_precedence_loads`: `OPENCODE_GO_KEY` + `LLM_API_KEY` + explicit same-origin OpenRouter chat/embedding URLs loads with generic keys (preserving existing `test_config.py` semantics); `OPENCODE_GO_KEY` + explicit `EMBEDDING_API_KEY`/URL + default chat loads with OpenCode key for chat and explicit embedding key for embeddings.
- `test_demo_mode_ignores_unpaired_cloud_keys`: `AI_MODE=demo` with stray `LLM_API_KEY`/no URL still loads in demo mode.

Update existing tests that relied on old fallback (`test_config.py`, `test_provider_config.py`) to configure explicit safe URLs/keys or assert the new validation.

- [ ] **Step 2: Write failing setup-script tests**

In both `test_setup.ps1` and `test_setup.sh` add cases:
- Generic provider with chat URL `https://openrouter.ai/...`, embedding URL `https://generativelanguage.googleapis.com/...`, blank embedding key → nonzero exit, actionable message mentioning same origin/`EMBEDDING_API_KEY`, no `.env` write/backup, no Docker call.
- Generic provider with same-origin chat/embedding URLs and blank embedding key → succeeds and writes blank `EMBEDDING_API_KEY` (runtime same-origin reuse).
- OpenCode provider with `OPENCODE_GO_KEY` and custom URL on another origin → nonzero exit with actionable message; with explicit `LLM_API_KEY` + explicit URLs → allowed; default OpenCode URLs → succeeds.

Update `scripts/test_docs.py` to assert pairing rules/examples in `.env.example`, `docs/USAGE.md`, and `docs/INTEGRATION.md`.

- [ ] **Step 3: Run tests to verify failure**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_credential_pairing.py tests/test_config.py tests/test_provider_config.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_credential_pairing.py tests/test_config.py tests/test_provider_config.py -v`
- Bash: `bash scripts/test_setup.sh`
- PowerShell: `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
- `python scripts/test_docs.py`

Expected: FAIL because pairing validation and setup checks do not exist.

- [ ] **Step 4: Implement credential/endpoint pairing**

- Add `_origin` and resolution logic in `ai-python/app/config.py` per the Interfaces rules; raise clear `ValueError` messages with env var names only; keep `Settings` field names unchanged.
- Update `MissingApiKeyError` messages in `ai-python/app/llm_client.py` to describe explicit key/URL pairing while preserving existing error prefixes.
- Add origin helpers and validation to `scripts/setup.ps1`/`scripts/setup.sh`; update generic provider prompt/help and OpenCode custom-URL handling; when no process/existing embedding key exists and origins match, set managed `EMBEDDING_API_KEY` to empty instead of copying the LLM key (keep existing explicit embedding keys); ensure validation happens before `.env` backup/write or Docker calls.
- Update `.env.example`, `docs/USAGE.md`, and `docs/INTEGRATION.md` with pairing rules, safe examples, and migration notes (separate embedding key/URL for different providers; OpenCode key only with OpenCode endpoints).

- [ ] **Step 5: Run tests to verify pass**

Run:
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest tests/test_credential_pairing.py tests/test_config.py tests/test_provider_config.py tests/test_demo_mode.py -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest tests/test_credential_pairing.py tests/test_config.py tests/test_provider_config.py tests/test_demo_mode.py -v`
- Bash: `bash scripts/test_setup.sh`
- PowerShell: `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
- `python scripts/test_docs.py`

Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add ai-python/app/config.py ai-python/app/llm_client.py ai-python/tests/test_credential_pairing.py ai-python/tests/test_config.py ai-python/tests/test_provider_config.py scripts/setup.ps1 scripts/setup.sh scripts/test_setup.ps1 scripts/test_setup.sh .env.example docs/USAGE.md docs/INTEGRATION.md scripts/test_docs.py
git commit -m "fix(security): prevent cross-provider credential fallback"
```

---

### Task 12: Execute integration examples and final local validation

**Files:**
- Modify: `docs/INTEGRATION.md` (only if example execution reveals corrections)
- Modify: `scripts/test_docs.py` (only if docs assertions need alignment)
- Create (scratch, git-ignored): `.superpowers/sdd/onboarding-backend-integration/final-validation.md`

**Interfaces:**
- Consumes all prior tasks and the design acceptance criteria.

- [ ] **Step 1: Run full affected local suites**

Run:
- `python scripts/test_docs.py`
- `uv run --no-project --with openapi-spec-validator==0.9.0 --with PyYAML==6.0.4 python scripts/validate_openapi.py`
- `bash scripts/test_setup.sh`
- `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
- `pwsh -NoProfile -File scripts/test_setup.ps1` (if available)
- Bash: `cd ai-python && OPENCODE_SESSION_ID= uv run --frozen pytest -v`
- PowerShell: `Set-Location ai-python; $env:OPENCODE_SESSION_ID=""; uv run --frozen pytest -v`
- Bash: `cd gateway-java && sh ./mvn-retry.sh -B test`
- PowerShell: `Set-Location gateway-java; .\mvnw.cmd -B test`
- `docker compose --env-file .superpowers/empty.env config -q` (create the empty file under `.superpowers/` if needed; never use the real `.env`)

Expected: all pass; record exact results in `.superpowers/sdd/onboarding-backend-integration/final-validation.md`.

- [ ] **Step 2: Execute `docs/INTEGRATION.md` examples against a local demo stack**

Check that the chosen gateway port (default `8080`) is free; if occupied, choose a free port and set `GATEWAY_PORT` plus the examples' base URL consistently. Start a temporary demo project with an empty temp env file and auth enabled for the auth examples, for example `RAG_API_KEY=<dummy-32+-char-key> RAG_AUTH_MODE=api_key docker compose --env-file .superpowers/empty.env -p ragv2-int-verify -f compose.yaml -f compose.dev.yaml up -d --build --wait` (or PowerShell equivalents setting `$env:RAG_API_KEY`/`$env:RAG_AUTH_MODE` first); never use the real `.env` and do not pull Ollama models. Run the curl, Python, and Node examples from `INTEGRATION.md` against that base URL (auth, sync ingest, async ingest/polling, query/SSE, OpenAI subset) and record pass/evidence. Stop containers with `docker compose --env-file .superpowers/empty.env -p ragv2-int-verify -f compose.yaml -f compose.dev.yaml down` without `-v` (do not delete volumes without approval).

- [ ] **Step 3: Fix any example/doc discrepancies and re-run affected checks**

If examples require corrections, update `docs/INTEGRATION.md`/`scripts/test_docs.py` and re-run `python scripts/test_docs.py`. Record final evidence.

- [ ] **Step 4: Commit only if files changed**

```bash
git add docs/INTEGRATION.md scripts/test_docs.py
git commit -m "docs: align integration examples with verified behavior"
```

If no files changed, record that no commit was needed in the final validation report.

---

## Self-Review Notes

- Spec coverage: Phase 1 §§5.1-5.3 → Tasks 1-3; Phase 2 §§6.1 → Task 4; §6.2 → Task 10; §6.3 → Task 5; §6.4 → Task 6; §6.5 → Task 7; §6.6 → Task 8; §6.7 → Task 9; §6.8 → Task 11; §6.9 acceptance → Tasks 5-12; example execution/verification → Tasks 4 and 12; non-goals → global constraints and review focus.
- Type/interface consistency: `TimeoutProperties`, `HealthProbeService`, `ReadinessService`, and `OpenAiController` wiring are defined in Tasks 6, 8, and 9; later tasks reference those exact names and signatures. `TimeoutProperties` is registered in `GatewayApplication` and bound through `rag.timeouts.*`; Python/Java verification commands provide Bash and PowerShell forms and clear `OPENCODE_SESSION_ID`.
- Review Focus coverage: existing `.env` demo isolation (Task 2), daemon failure (Task 3), ingest error mapping vs other paths (Task 5), readiness/model/streaming probes (Tasks 8-9), rate-limit zero/invalid limits (Task 7), credential/endpoint pairing (Task 11).
