# Local Embeddings via Ollama (Embedding-Only MVP) — Design

**Date:** 2026-12-19
**Status:** Draft (builder check pending, then user approval)
**Repository:** `C:\RAGv2` (Hybrid RAG Engine v2, `main`)

## 1. Intent and Why

Make local AI practical for self-hosters without abandoning the zero-friction path:

- Keep the published Docker images generic; no model weights baked into images.
- Let a user choose between a **cloud** setup and a **local-embedding** setup from a guided `setup` script (with a double-click wrapper on Windows), instead of hand-editing `.env` and running Ollama out-of-band.
- First increment is **embedding only**: Qwen3-Embedding via Ollama (`0.6b` default, `4b`/`8b` optional). Answer generation stays cloud-based (OpenCode Go/generic OpenAI-compatible) or falls back to the existing demo extractive mode. Local chat generation is a later increment.
- Preserve all existing `/v1`, legacy `/api`, demo mode, cloud provider, auth, limits, and test contracts.

Why now: the benchmark/scaling work showed the stack is ready for a clean deployment story; local embeddings remove the external embedding-key requirement and unlock fully self-hosted retrieval while keeping the gateway and API unchanged.

## 2. Goals, Non-Goals, Anti-Goals

### Goals

1. `ai-python` supports per-capability providers:
   - Embeddings: `demo`, `cloud` (existing OpenAI-compatible path), `ollama`.
   - Generation/vision: `demo` (extractive; images 501), `cloud` (existing path).
2. Compose-managed optional Ollama services behind a separate overlay (`compose.ollama.yaml`), internal-only, persistent model volume, healthcheck, and an idempotent model-pull service.
3. Qwen3-Embedding model tiers offered by setup: `qwen3-embedding:0.6b` (default, ~639 MB), `qwen3-embedding:4b` (~2.5 GB), `qwen3-embedding:8b` (~4.7 GB), matching Ollama library tags.
4. Guided setup scripts (`scripts/setup.ps1` and `scripts/setup.sh`, plus a Windows double-click `setup.cmd` wrapper) that configure cloud or local-embedding mode, choose a tier, optionally configure cloud generation, preserve `.env` with a backup, pull the model, start the stack, and verify health.
5. Clear docs and env template, CI coverage for config and at least one Ollama end-to-end smoke path.

### Non-Goals (this increment)

- Local chat/LLM generation (e.g., Qwen3 4B/8B chat), local reranker, local OCR/vision.
- Automatic re-embedding/reindex endpoint or zero-downtime model migration.
- Desktop GUI installer, web-based gateway setup wizard, or Docker-socket orchestration.
- GPU auto-configuration; CPU is the default and GPU setup is documented as an optional manual configuration.
- Exposing Ollama outside the Compose network.

### Anti-Goals

- No model weights in Git, images, or release assets.
- No mounting the Docker socket into application containers.
- No silent fallback from an explicitly selected local embedding provider to demo/cloud.
- No automatic deletion of data volumes when switching providers/models.

## 3. Constraints

- Keep the existing Python tests (`57`) and Java tests (`120`) green; add tests for new behavior.
- No new Python runtime dependencies (reuse existing `httpx`, stdlib, FastAPI); no new Java dependencies.
- Images remain generic GHCR artifacts; cloud/local selection is runtime configuration.
- Preserve backwards compatibility for existing `.env` files and programmatic `Settings(...)` defaults (existing tests rely on `Settings()` defaulting to external semantics and `AI_MODE=auto` resolving to demo without keys).
- Ollama native API (`POST /api/embed`) accepts `{model, input: string|string[]}` and optional `truncate`; returns L2-normalized `embeddings` and `model`. No auth header is needed on the internal network.
- Model switching risk: Rust persists only `embedding_dim`; different Qwen3-Embedding tiers may have different dimensions (409 mismatch is caught), but two different models with equal dimension would share incompatible vector spaces. The first increment warns and requires reset/re-ingest rather than silently mixing.
- Windows PowerShell/Bash must both be available for setup; Python is not assumed on the host.

## 4. Approaches Considered

### Installation/run architecture

1. **Bake the model into Docker images or build per-user images** — rejected. Multi-GB per tier, hardware/GPU-specific, update churn, per-user builds, violates generic GHCR images.
2. **Host Ollama Desktop (`host.docker.internal:11434`) + script** — viable alternative with better desktop GPU access, but requires installing Ollama outside the repo and network-specific config (Windows/macOS vs Linux host-gateway). Retained as a documented manual fallback for GPU users, not the default.
3. **Compose-managed Ollama overlay + pull service + guided setup scripts (chosen)** — self-contained, images stay generic, model persists in a named volume, setup hides the commands behind a chosen preset and optional double-click wrapper. CPU default; GPU can be added later via Compose device reservations.

### Provider configuration

1. **Keep only global `AI_MODE`** — rejected. Cannot express "local embeddings + cloud generation" or "local embeddings + demo extractive" cleanly.
2. **Add explicit per-capability providers with legacy `AI_MODE` fallback (chosen)** — allows decoupling without breaking existing env/tests.
3. **Replace `AI_MODE` entirely** — rejected; breaks compatibility, docs, tests, and existing deployments.

### Setup UX

1. **Web setup wizard inside gateway** — deferred/rejected for this increment: would need Docker socket/control-plane side effects or manual host actions; security and exposure concerns.
2. **Manual docs only** — rejected; asks the user for the exact friction we are removing.
3. **PowerShell/Bash setup scripts + double-click `.cmd` wrapper (chosen)** — no new host runtime required, scriptable/testable, works with existing Compose; "one click" on Windows via wrapper and one command on Unix.

## 5. Design

### 5.1 Provider configuration and resolution (`ai-python`)

Add to `Settings` with backwards-compatible defaults:

- `embedding_provider: str = "auto"` — allowed override values: `auto`, `demo`, `cloud`, `ollama`.
- `llm_provider: str = "auto"` — allowed override values: `auto`, `demo`, `cloud`.
- `ollama_base_url: str = "http://localhost:11434"` (Compose sets `http://ollama:11434`).
- `ollama_embedding_model: str = "qwen3-embedding:0.6b"`.

Resolution rules (computed properties, deterministic and unit-tested):

- **Explicit override wins:** if `embedding_provider != "auto"`, embedding mode is that value; if `llm_provider != "auto"`, generation mode is that value.
- **Legacy fallback (when `auto`):**
  - `AI_MODE=demo`: embedding `demo`, generation `demo`.
  - `AI_MODE=external`: embedding `cloud`, generation `cloud` (missing keys still produce 503, no silent fallback).
  - `AI_MODE=auto` (load default): preserve existing behavior — if any cloud key is present (`llm_api_key` or `embedding_api_key` non-empty; `load_settings` already falls back `embedding_api_key = EMBEDDING_API_KEY or LLM_API_KEY`), resolve **both** embedding and generation to `cloud` (preserving the legacy "any key => external" matrix; a cloud key without the corresponding required key still fails with 503/`MissingApiKeyError` rather than silently using demo); otherwise both resolve to `demo`.
- Invalid provider values raise `ValueError` at startup (`Settings.__post_init__`), consistent with invalid `AI_MODE`.
- Keep `ai_mode` and `effective_mode` property/matrix behavior for legacy compatibility; add `embedding_mode` (`demo|cloud|ollama`) and `generation_mode` (`demo|cloud`) properties used by the client and health.
- `.env` / `load_settings()` reads: `EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`; `load_settings` does not require keys when embedding is `ollama` and generation is `demo`.

Typical presets:

- **Demo (zero config):** `AI_MODE=auto`, no keys (unchanged).
- **100% cloud:** `EMBEDDING_PROVIDER=cloud`, `LLM_PROVIDER=cloud` + cloud keys/URLs/models (or legacy provider vars; `auto` resolves similarly when keys exist).
- **Local embedding + demo answers:** `EMBEDDING_PROVIDER=ollama`, `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:<tier>`, `LLM_PROVIDER=demo` (no cloud keys needed).
- **Local embedding + cloud answers:** `EMBEDDING_PROVIDER=ollama`, `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:<tier>`, `LLM_PROVIDER=cloud` + LLM key/URL/model; no embedding key is needed.

### 5.2 `LlmClient` embedding/generation paths

- `embed(texts)`:
  - `embedding_mode == "demo"`: existing deterministic 384-d path (unchanged).
  - `embedding_mode == "cloud"`: existing OpenAI-compatible path (requires `embedding_api_key`, unchanged).
  - `embedding_mode == "ollama"`: new adapter using native Ollama API:
    - `POST {ollama_base_url}/api/embed` with JSON `{"model": ollama_embedding_model, "input": batch}`; no `Authorization` header; reuse the existing pooled `httpx.AsyncClient` scope and timeout.
    - Batch according to existing `embed_batch_size`, preserving input order.
    - Validate HTTP status, JSON object, `embeddings` non-empty list matching batch length, each vector non-empty, numeric (`int|float`, not `bool`), finite, consistent dimension; reject malformed responses with sanitized `UpstreamApiError`.
    - Transport/timeout errors and HTTP errors are mapped to sanitized errors (no internal URL, no stack/body leakage); model discovery/health errors stay sanitized through gateway. No silent fallback to demo/cloud.
    - Return `EmbedResult(vectors=..., model=response model or configured model, dim=detected dimension)`.
    - Model availability (404 model not found) should produce a clear safe error mentioning that the Ollama embedding model is not available/pulled (without exposing URLs/secrets).
- `generate(question, chunks)`:
  - `generation_mode == "demo"`: existing extractive answer with `[DEMO extractive, no LLM]` prefix and citations.
  - `generation_mode == "cloud"`: existing path requiring `llm_api_key`; no key => 503.
- `describe_image(...)`:
  - `demo`: existing `DemoModeUnsupportedError` -> 501.
  - `cloud`: existing vision path requiring `llm_api_key`.
- Demo mode continues to make zero HTTP calls/no client creation; Ollama mode only calls Ollama when embed is invoked.

### 5.3 Health and UI metadata

- `ai-python GET /health`: keep all existing fields and existing `mode` behavior for legacy tests; add:
  - `embedding_mode`: `demo|cloud|ollama`
  - `generation_mode`: `demo|cloud`
  - Keep `embedding_model`, `text_model`, URLs as today (internal endpoint only; gateway sanitizes).
- Gateway `sanitizeAiPythonHealth` whitelist adds `embedding_mode` and `generation_mode`; `/api/health` exposes them under `ai_python` (additive; no URLs/models/keys). `/v1/health` stays minimal `{status, documents, chunks}`.
- UI `app.js` labels:
  - both demo -> `DEMO (extractive)`;
  - embedding `ollama` + generation `demo` -> local-embedding/demo label;
  - embedding `ollama` + generation `cloud` -> local-embedding/external-AI label;
  - both cloud -> `External AI` / `External AI (no API key)`;
  - fall back to legacy `mode` logic when new fields are missing.
- Java health sanitization tests updated for the additive fields while keeping legacy assertions.

### 5.4 Compose and Ollama services

Add optional overlay **`compose.ollama.yaml`** (not included by default quickstart), plus env interpolation in base `compose.yaml`:

- Base `compose.yaml` `ai-python.environment` additions:
  - `EMBEDDING_PROVIDER: "${EMBEDDING_PROVIDER:-auto}"`
  - `LLM_PROVIDER: "${LLM_PROVIDER:-auto}"`
  - `OLLAMA_BASE_URL: "${OLLAMA_BASE_URL:-http://ollama:11434}"`
  - `OLLAMA_EMBEDDING_MODEL: "${OLLAMA_EMBEDDING_MODEL:-qwen3-embedding:0.6b}"`
- `compose.ollama.yaml`:
  - `ollama` service:
    - pinned `ollama/ollama:<tested-version>` image (implementation chooses and verifies exact version; no `:latest` drift);
    - internal only: `expose: ["11434"]`, no `ports`;
    - `environment: OLLAMA_HOST: "0.0.0.0:11434"` (or verified equivalent);
    - named volume `ollama_data:/root/.ollama`;
    - healthcheck using a tool present in the Ollama image (verify `ollama list` or curl endpoint during implementation), with `start_period`;
    - `restart: unless-stopped`, `security_opt: [no-new-privileges:true]`, logging rotation, optional CPU/memory limits configurable via `OLLAMA_CPUS` / `OLLAMA_MEMORY_LIMIT` (default values chosen conservatively for 0.6B CPU; docs explain raising for 4B/8B and host memory requirements).
  - `ollama-pull` one-shot service using the same pinned Ollama image as a client:
    - `profiles: ["pull"]` so ordinary `docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait` does **not** start it (and `--wait` is not confused by a one-shot container);
    - depends on `ollama` healthy;
    - `OLLAMA_HOST=http://ollama:11434`;
    - command `ollama pull "$OLLAMA_EMBEDDING_MODEL"` (env default `qwen3-embedding:0.6b`);
    - `restart: "no"`; no volume needed.
  - `volumes: ollama_data:`.
  - No changes to gateway/engine/env exposure; `RAG_API_KEY` never reaches Ollama or ai-python.
- Usage: model pull is **explicit**, never automatic on plain `up`: setup/manual workflow runs `docker compose ... --profile pull run --rm ollama-pull` in the foreground (the `run` starts dependency `ollama` and waits for healthy), then `docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait`; re-running pull is idempotent when the model is cached. If a manual user runs plain `up` before pulling, local embedding requests fail cleanly until the pull command is run (documented). `compose.dev.yaml` and `compose.benchmark.yaml` remain compatible overlays.

### 5.5 Guided setup scripts and one-click wrapper

Deliver:

- `scripts/setup.ps1` (Windows PowerShell 5.1+)
- `scripts/setup.sh` (bash on Linux/macOS/Git Bash)
- `setup.cmd` at repo root as a Windows double-click wrapper invoking `scripts/setup.ps1` with execution-policy bypass and keeping the window open on exit.

Behavior (shared):

1. Detect repository root; read existing `.env` only if present (never print secret values).
2. Interactive menu:
   - **Cloud:** configure cloud embeddings + cloud generation. Prompt provider (`OpenCode Go` or `Generic OpenAI-compatible`), hidden API key(s), offer defaults for URLs/models matching `.env.example`; write `.env`; run release Compose up.
   - **Local embeddings:** choose `qwen3-embedding:0.6b` (default; ~639 MB), `4b` (~2.5 GB), or `8b` (~4.7 GB); choose generation: `demo extractive (no key)` (default) or `cloud` (run cloud prompt). Write `.env` with `EMBEDDING_PROVIDER=ollama`, `OLLAMA_EMBEDDING_MODEL=...`, `LLM_PROVIDER=demo|cloud`; run Compose with `-f compose.yaml -f compose.ollama.yaml`.
3. Non-interactive flags for automation/tests: `--mode cloud|local`, `--embedding-tier 0.6b|4b|8b`, `--generation demo|cloud`, `--provider opencode|generic`, `--dev` (include local-build overlay), `--dry-run`/`--yes`/`--env-file PATH` as needed. Cloud secrets should be accepted via interactive prompt or existing env/`.env` (not required as CLI args in docs, to avoid shell history).
4. Safety:
   - **Preserve existing `.env`:** if `.env` exists, perform a line-based in-place update that changes/inserts only the managed keys this setup owns (`AI_MODE` = `external` for cloud or `auto` for local modes; `EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`, and cloud provider keys/URLs/models when selected). Preserve unrelated keys (`RAG_API_KEY`, `GATEWAY_BIND`, `GATEWAY_PORT`, auth/limits/tuning, cloud keys not being replaced), comments, ordering, and formatting. If `.env` does not exist, start from a copy of `.env.example` (which stays demo-ready) and apply the same managed-key updates.
   - Before any `.env` modification, write a timestamped backup (`.env.bak.<timestamp>`, already ignored by `.env.*`); do not log keys.
   - Never auto-delete Docker volumes. If previous `.env` had a different embedding provider/model, print a prominent warning that existing indexed vectors are incompatible and require `docker compose down -v` (data loss) or re-ingest; proceed without deleting unless user explicitly does it after.
   - `--dev` selects `compose.dev.yaml`; default uses release `compose.yaml` (GHCR images) consistent with quickstart. Setup checks Docker/Compose availability and exits with clear errors.
5. Model pull + start:
   - For local mode: run the explicit foreground pull first (`docker compose ... --profile pull run --rm ollama-pull`, which starts/waits for the `ollama` dependency) to show download progress, then start the full stack with `-f compose.yaml -f compose.ollama.yaml` (plus `compose.dev.yaml` if `--dev`) and `up -d --wait`. Plain `up` does not auto-pull.
   - For cloud mode: start `-f compose.yaml` (plus dev overlay if `--dev`) and `--wait`.
6. Verification/output: confirm `/healthz` and `/api/health` respond and print UI/OpenAPI URLs and the active embedding/generation modes (never secrets). Pull is idempotent (`ollama pull` skips when already cached); first pull requires network and disk space listed above.

Implementation note: keep scripts thin over Compose and testable; avoid duplicating complex parsing logic beyond what is needed for env writing/prompting. Template content must keep copying `.env.example` as-is demo-ready.

### 5.6 `.env.example` and docs

- `.env.example`: add commented provider-selection section (`EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`) and update Ollama block to show:
  - `EMBEDDING_PROVIDER=ollama`, `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b`, `LLM_PROVIDER=demo` (local embeddings + extractive demo, no cloud key);
  - or `LLM_PROVIDER=cloud`/cloud vars for local embeddings + cloud answers;
  - note model sizes and that switching embedding provider/model requires volume reset/re-ingest.
- `docs/USAGE.md`: new section "Local embeddings with Ollama" covering tiers/sizes/hardware, setup scripts (interactive and non-interactive), manual Compose commands, switching modes/reset, GPU note (CPU default; NVIDIA toolkit/manual reservation; macOS/Windows Docker GPU limitations), troubleshooting (`ollama pull` failures, disk space, 409 dimension mismatch, Ollama/ai-python logs, internal-only service).
- `README.md`: concise mention of local embeddings/setup one-liner and link to usage guide; keep README short.
- No changes to `/v1/openapi.yaml` unless health/DTOs change (they do not).

### 5.7 Model switching and index compatibility

- Existing Rust/gateway 409 dimension mismatch behavior remains.
- The new setup warns if embedding provider/model changed from prior `.env`; docs explain `docker compose down -v` deletes metadata/index and requires re-ingest.
- Different embedding models with the same dimension are not detected by the existing schema; documented as a known limitation for this increment. A future increment can persist embedding model/provider metadata in the index and/or expose a reindex workflow.
- Ollama default dimensions per tier are whatever Ollama returns; the harness/health/tests must not hardcode 384 or a single dimension for Ollama.

### 5.8 Security

- Ollama and `ollama-pull` are internal-only (no `ports`), same network as ai-python; no auth needed internally, no routes added to gateway to proxy Ollama.
- No Docker socket mounts anywhere; setup scripts run on the host with the user's normal Docker permissions.
- Gateway error sanitization continues to hide internal URLs, provider bodies, and keys on `/v1`; Ollama error messages are sanitized before returning.
- `.env` backups remain ignored; scripts never echo keys or commit files.

## 6. Testing and Verification

### `ai-python` tests

- Config resolution matrix: legacy `AI_MODE=auto|demo|external` unchanged; explicit `EMBEDDING_PROVIDER`/`LLM_PROVIDER` overrides; local embedding + demo/cloud generation; invalid provider values raise; programmatic `Settings` defaults preserve existing tests.
- Ollama adapter using `respx`/fake HTTP:
  - request URL `/api/embed`, payload `model` + batched `input`, no `Authorization` header, batch ordering respected by `embed_batch_size`;
  - response parsing with `embeddings` and `model`;
  - validation failures: malformed JSON, missing/mismatched count, empty/ragged/non-finite/non-numeric vectors, HTTP errors, transport error -> sanitized errors;
  - demo/cloud paths unchanged and make no unexpected HTTP calls.
- Health fields (`embedding_mode`, `generation_mode`) and image-description behavior under local-embedding/demo generation.
- Existing Python suite (57) remains green; new tests added.

### Java tests

- Additive sanitized `embedding_mode`/`generation_mode` in `/api/health`; no URLs/models/keys leaked; existing health/auth/API tests green (120+ tests).
- UI label logic (if JS is covered by manual smoke; at minimum `node --check` and health contract tests).

### Compose/scripts/CI

- Validate `compose.yaml`, `compose.dev.yaml`, `compose.benchmark.yaml`, `compose.ollama.yaml`, and Ollama + dev/benchmark combinations via `docker compose config -q`.
- Setup script validation: shell syntax (`bash -n`, PowerShell parse), non-interactive env generation against a temporary env file, backup behavior, no secrets in output, warning on provider/model switch (with a fake/stub `docker` for dry-run where practical).
- Add CI job/step for an Ollama end-to-end smoke on Linux CPU: start demo/local stack with `EMBEDDING_PROVIDER=ollama`, `LLM_PROVIDER=demo`, model `qwen3-embedding:0.6b`, run `ollama-pull`, then smoke ingest/query/delete to prove the local embedding path works; if runtime is prohibitive, document and keep compose-config + mocked/Ollama adapter tests mandatory (decision recorded in plan).
- `git diff --check`, YAML validity, secret scan; release images unchanged.

### Manual verification (coordinator)

- Fresh setup runs on Windows (PowerShell) for `local + demo` and `local + cloud` configuration generation; `cloud` generated config validated with `compose config`; run `0.6b` local embedding end-to-end if Docker/network available; verify Ollama is not published on host; verify `docker compose down -v` warning behavior.

## 7. Calls Made (reviewable)

1. **One-click scope:** guided interactive PowerShell/Bash scripts + Windows `.cmd` double-click wrapper; no desktop GUI or web wizard in this increment.
2. **Local mode default:** `qwen3-embedding:0.6b` embedding + **demo extractive generation** by default (no cloud key); optional cloud generation prompt. Full cloud mode configures cloud embeddings + LLM.
3. **Ollama overlay:** separate `compose.ollama.yaml` rather than profiles in `compose.yaml`, so default quickstart/`compose config`/benchmark remain untouched and setup chooses overlays explicitly.
4. **Ollama API:** native `/api/embed` (no dummy API key), not OpenAI-compatible endpoint; reuse existing httpx pooling.
5. **GPU:** CPU default; GPU manual docs only; no GPU auto-detection or GPU-specific image tags now.
6. **Model switching:** warn + require explicit `down -v`/re-ingest; no automatic reindex in this increment.
7. **Health/UI:** additive `embedding_mode`/`generation_mode`; keep legacy `mode` semantics and `/v1` contract unchanged.
8. **Setup language:** PowerShell + Bash (no host Python assumption); optional `--dry-run`/non-interactive flags for tests.
9. **`.env` updates preserve unrelated settings (builder-check resolution):** setup edits only its managed keys in place, keeps existing auth/exposure/limits/comments and unrelated cloud settings, backs up the file first, and starts from `.env.example` only when no `.env` exists.
10. **Explicit model pull (builder-check resolution):** `ollama-pull` is gated behind the `pull` Compose profile; plain `up -d --wait` never runs it. Setup and docs run the foreground pull explicitly before starting the full stack; pull is idempotent when cached.

## 8. Remaining Builder Details

- Exact tested `ollama/ollama` image tag/version and healthcheck command inside that image.
- Exact UI label wording for local-embedding combinations and whether JS/UI tests are practical in existing suite.
- Whether the CI Ollama smoke job fits budget or should be an opt-in workflow/manual smoke.
- Exact PowerShell non-interactive parameter names and whether `.cmd` wrapper should live at repo root or under `scripts/`.
- Setting/config naming details in `.env.example` (preserve copying as-is demo-ready).
