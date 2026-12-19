# Local Embeddings via Ollama Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add optional local embedding support via Ollama (`qwen3-embedding:0.6b|4b|8b`) with decoupled cloud/demo generation, Compose-managed internal Ollama, and guided PowerShell/Bash setup scripts while keeping images generic and all existing contracts/tests intact.

**Architecture:** `ai-python` resolves embedding (`demo|cloud|ollama`) and generation (`demo|cloud`) modes separately and calls Ollama's native `/api/embed` when local embeddings are selected. An optional `compose.ollama.yaml` overlay runs Ollama internally with a persistent volume and an explicit `pull`-profile helper. Guided setup scripts preserve unrelated `.env` settings, pull the chosen model explicitly, and start the appropriate Compose overlays. Gateway health exposes additive provider-mode fields and the UI labels them.

**Tech Stack:** Python 3.12 / FastAPI / httpx / pytest+respx, Java 21 / Spring Boot tests, Docker Compose v2, PowerShell + Bash, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-19-local-embeddings-ollama-design.md`

## Global Constraints

- Scope is **embedding only** via Ollama; generation remains cloud (OpenCode Go/generic OpenAI-compatible) or demo extractive. No local chat generation, reranker, OCR/vision, reindex API, web setup wizard, desktop GUI, or automatic volume deletion.
- Model tags: `qwen3-embedding:0.6b` (~639 MB, default), `qwen3-embedding:4b` (~2.5 GB), `qwen3-embedding:8b` (~4.7 GB). Pin `ollama/ollama:0.40.24`; verify the image's healthcheck command during implementation.
- Env names: `EMBEDDING_PROVIDER=auto|demo|cloud|ollama`, `LLM_PROVIDER=auto|demo|cloud`, `OLLAMA_BASE_URL` (Compose default `http://ollama:11434`, `Settings` default `http://localhost:11434`), `OLLAMA_EMBEDDING_MODEL` default `qwen3-embedding:0.6b`; `AI_MODE` legacy behavior preserved.
- Ollama uses native `POST /api/embed` with `{model, input: string|string[]}`; no auth header on the internal network; response `embeddings` validated for count, numeric/finite values, and consistent dimensions. Sanitized errors must never expose internal URLs, keys, or raw stack/provider bodies.
- Images remain generic GHCR artifacts; no weights in Git/images; no Docker socket mounts; `RAG_API_KEY` never passed to `ai-python`/Ollama.
- Preserve existing `/api/*` and `/v1` contracts; `/v1` unchanged; `/api/health` additive fields only. Preserve existing Python 57 tests and Java 120 tests; no new runtime dependencies.
- **`.env` update behavior:** if `.env` exists, back it up (`.env.bak.<timestamp>`, ignored) and update only managed keys in place, preserving unrelated keys (`RAG_API_KEY`, bind/port, auth/limits/tuning, comments/order) and existing cloud settings not being replaced; if absent, start from `.env.example`. Never print secrets. Never auto-delete volumes; warn when embedding provider/model changes and mention `down -v`/re-ingest.
- **Model pull is explicit:** `ollama-pull` is behind Compose profile `pull`; plain `up -d --wait` never starts it. Setup/manual flow runs `--profile pull run --rm ollama-pull` in foreground before full `up -d --wait`; re-running pull is idempotent.
- Setup entrypoints: `scripts/setup.sh`, `scripts/setup.ps1`, `setup.cmd` (Windows double-click wrapper). Flags: bash `--mode cloud|local`, `--embedding-tier 0.6b|4b|8b`, `--generation demo|cloud`, `--provider opencode|generic`, `--dev`, `--dry-run`, `--env-file PATH`, `--yes`; PowerShell equivalent `-Mode`, `-EmbeddingTier`, `-Generation`, `-Provider`, `-Dev`, `-DryRun`, `-EnvFile`, `-Yes`. Cloud secrets come from hidden prompts, existing `.env`, or environment variables (never positional CLI args or Echo). Local+cloud uses cloud LLM variables only; cloud mode configures both LLM and embedding variables using generic OpenAI-compatible env vars (OpenCode preset uses OpenCode Go endpoints/models via generic vars to avoid `OPENCODE_*` precedence conflicts).
- Setup defaults: local mode uses `qwen3-embedding:0.6b` + demo generation (no cloud keys); cloud mode uses provider defaults from `.env.example` (`opencode`: OpenCode Go embedding/chat URLs + `gemini-embedding-2` / `deepseek-v4.1-flash`; `generic`: Gemini defaults). Default Compose overlay selection: release `compose.yaml`; add `-f compose.dev.yaml` when `--dev`/`-Dev`; local mode adds `-f compose.ollama.yaml` and `--profile pull` for pull.
- GPU is manual/documentation only; CPU default. Ollama service is internal-only (`expose` 11434, no `ports`), volume `ollama_data`.
- CI keeps existing jobs green; add compose-config checks for the Ollama overlay and an Ollama 0.6b demo-mode smoke job (dev build) if runtime fits, plus setup-script tests.
- TDD required: failing test first for code/script behavior, minimal implementation, full component suite. Commands: Python `cd ai-python; $env:OPENCODE_SESSION_ID=$null; $env:UV_OFFLINE=1; uv run --frozen pytest -q`; Java `cd gateway-java; .\mvnw.cmd -q clean test`; harness `python -m unittest discover -s scripts -p "test_benchmark.py" -v`; shell tests `bash scripts/test_setup.sh`; PowerShell tests `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`.

## Review Focus

1. **Local embedding cannot silently fall back:** when `EMBEDDING_PROVIDER=ollama` is selected, missing/failed Ollama (not pulled, connection refused, HTTP error, malformed response) must raise a sanitized upstream error and never call demo/cloud embedding; local+demo must not require or call cloud APIs; local+cloud must not require an embedding API key.
2. **Switching embedding provider/model on existing volumes:** existing demo/cloud index + new Ollama provider (or different model dimensions) must still fail closed with existing 409 dimension mismatch rather than mixing vectors; same-dimension different model is documented as needing reset/re-ingest; setup must warn without deleting volumes.
3. **`.env` safety during setup:** existing `RAG_API_KEY`, `GATEWAY_BIND`, `RAG_AUTH_MODE`, limits, comments, and unrelated cloud/OpenCode variables must survive setup; a backup is created; secrets never appear in stdout/stderr; local+demo overrides inherited cloud keys so no external calls happen.
4. **Ollama API/network edge cases:** empty input list returns empty result without HTTP; batching preserves order and rejects ragged/empty/non-numeric/bool/NaN/Infinity vectors; no `Authorization` header is sent; errors never leak the Ollama URL/model body/keys.
5. **Lifecycle/topology:** plain `docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait` does not trigger `ollama-pull`; pull service is profile-gated and explicit; Ollama has no published host port; invalid setup flags/modes fail cleanly without modifying `.env`; missing required cloud keys fail before modifying `.env`.

---

### Task 1: `ai-python` provider configuration and health metadata

**Files:**
- Modify: `ai-python/app/config.py`
- Modify: `ai-python/app/main.py` (`GET /health` response)
- Create: `ai-python/tests/test_provider_config.py`
- Test: `ai-python/tests/test_config.py`, `ai-python/tests/test_demo_mode.py` (keep existing green)

**Interfaces:**
- Consumes: existing `Settings`, `load_settings`, `create_app`, `/health` contract.
- Produces:
  - constants `VALID_EMBEDDING_PROVIDERS = ("auto", "demo", "cloud", "ollama")`, `VALID_LLM_PROVIDERS = ("auto", "demo", "cloud")`.
  - `Settings` additional fields (after `ai_mode`, defaults preserve positional compatibility): `embedding_provider: str = "auto"`, `llm_provider: str = "auto"`, `ollama_base_url: str = "http://localhost:11434"`, `ollama_embedding_model: str = "qwen3-embedding:0.6b"`.
  - properties `Settings.embedding_mode -> "demo"|"cloud"|"ollama"` and `Settings.generation_mode -> "demo"|"cloud"`.
  - `load_settings()` reads `EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`.
  - `/health` adds `"embedding_mode": cfg.embedding_mode`, `"generation_mode": cfg.generation_mode`; existing keys/values kept.
- Resolution contract: explicit provider values win; when `auto`, preserve legacy `AI_MODE`/key matrix — `demo` -> demo/demo; `external` -> cloud/cloud; `auto` -> cloud/cloud if any cloud key (`llm_api_key` or `embedding_api_key`) is non-empty else demo/demo (for both embedding and generation to preserve existing any-key=>external behavior). Invalid provider/model values raise `ValueError` at `Settings` construction/startup. `api_key_configured`, `effective_mode`, `ai_mode` semantics unchanged.

- [ ] **Step 1: Write failing tests in `ai-python/tests/test_provider_config.py`**

Cover:
- `test_load_settings_defaults_to_demo_and_ollama_defaults` — no keys/providers -> `embedding_mode == "demo"`, `generation_mode == "demo"`, `effective_mode == "demo"`, `ollama_base_url == "http://localhost:11434"`, `ollama_embedding_model == "qwen3-embedding:0.6b"`.
- `test_load_settings_local_embedding_demo_generation_without_keys` — env `EMBEDDING_PROVIDER=ollama`, `LLM_PROVIDER=demo`, `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:4b`, `OLLAMA_BASE_URL=http://ollama:11434`, no cloud/OpenCode keys, `AI_MODE=auto` -> loads without error; modes ollama/demo; `api_key_configured is False`.
- `test_load_settings_local_embedding_cloud_generation` — providers ollama/cloud, `LLM_API_KEY=sk-test`, `LLM_CHAT_URL`, `LLM_MODEL`; no embedding key needed (`EMBEDDING_API_KEY` unset and verify explicit programmatic `Settings(embedding_api_key="", llm_api_key="sk-test", embedding_provider="ollama", llm_provider="cloud", ...)` resolves ollama/cloud).
- `test_explicit_providers_override_legacy_ai_mode` — `AI_MODE=demo` + `EMBEDDING_PROVIDER=ollama` -> embedding ollama; `AI_MODE=external` no keys -> cloud/cloud; legacy `AI_MODE=auto` with embedding key only still yields cloud/cloud (compat).
- `test_invalid_provider_values_raise` — invalid `EMBEDDING_PROVIDER`, invalid `LLM_PROVIDER` via `load_settings`/`Settings` raise `ValueError`.
- `test_health_endpoint_exposes_embedding_and_generation_modes` — `TestClient(create_app(_settings(ai_mode="auto", embedding_provider="ollama", llm_provider="demo", ...)))` `GET /health` 200 contains `embedding_mode=="ollama"`, `generation_mode=="demo"`, and existing fields (`status`, `api_key_configured`, `mode`, `embedding_model`, `text_model`, `embedding_url`, `chat_url`).

Run: `cd ai-python; $env:OPENCODE_SESSION_ID=$null; $env:UV_OFFLINE=1; uv run --frozen pytest tests/test_provider_config.py -q`
Expected: FAIL (missing fields/properties/env parsing).

- [ ] **Step 2: Implement config and health fields**
  - Add validation in `Settings.__post_init__` for both provider fields using constants.
  - Add `embedding_mode`/`generation_mode` properties implementing the resolution contract above; keep existing properties unchanged.
  - Read new env vars in `load_settings()` with defaults; pass to `Settings`.
  - Add health fields in `main.py`; keep existing field order/keys and update no `/v1`.

- [ ] **Step 3: Run tests and full Python suite**

Run: `cd ai-python; $env:OPENCODE_SESSION_ID=$null; $env:UV_OFFLINE=1; uv run --frozen pytest -q`
Expected: new tests plus existing 57 pass (>=63 total).

- [ ] **Step 4: Commit**

```bash
git add ai-python/app/config.py ai-python/app/main.py ai-python/tests/test_provider_config.py
git commit -m "feat(ai-python): add per-capability embedding and generation provider config"
```

---

### Task 2: `ai-python` Ollama embeddings adapter and capability routing

**Files:**
- Modify: `ai-python/app/llm_client.py`
- Create: `ai-python/tests/test_ollama_embeddings.py`
- Test: existing `ai-python/tests/test_api.py`, `test_demo_mode.py`, `test_llm_client.py`, `test_upstream_validation.py`, `test_llm_client_pooling.py`

**Interfaces:**
- Consumes: `Settings.embedding_mode`/`generation_mode`, `Settings.ollama_base_url`, `Settings.ollama_embedding_model`, `Settings.embed_batch_size`, existing `EmbedResult`, `UpstreamApiError`, `MissingApiKeyError`, `DemoModeUnsupportedError`, `_client_scope()`.
- Produces:
  - `LlmClient.embed(texts)` routes `demo` -> `demo_embed`, `ollama` -> new `async def _embed_ollama(self, texts: list[str]) -> EmbedResult`, `cloud` -> existing OpenAI-compatible path requiring `embedding_api_key`.
  - `LlmClient.generate(question, chunks)` and `describe_image(...)` route by `generation_mode` (`demo` or `cloud`); cloud still requires `llm_api_key` (503/`MissingApiKeyError`); demo image -> `DemoModeUnsupportedError` (501).
  - New private helper `async def _post_ollama_embed(self, client: httpx.AsyncClient, payload: dict[str, Any]) -> dict[str, Any]` calling `POST {ollama_base_url.rstrip('/')}/api/embed` with JSON payload and **no** Authorization header; maps errors per contract.
- Ollama validation contract: response JSON must be an object; `embeddings` non-empty list of non-empty numeric (`int|float`, not `bool`) finite vectors, count equal to batch length, consistent dimension across batches; response `model` if present must be a string (fallback configured model); carries per-batch `embed_batch_size`; empty `texts` returns `EmbedResult(vectors=[], model=configured_model, dim=0)` without HTTP. Error mapping (all sanitized, no URL/keys): HTTP 404 -> `UpstreamApiError(404, "Ollama embedding model '<model>' is not available. Run: ollama pull <model>")`; other HTTP >=400 -> `UpstreamApiError(502, "Ollama embedding request failed (HTTP <status>).")`; transport/timeout -> `UpstreamApiError(503, "Ollama embedding service is unavailable.")`; invalid JSON/non-object/shape/count/vector errors -> `UpstreamApiError(502, ...)` with clear safe messages matching existing style.

- [ ] **Step 1: Write failing tests in `ai-python/tests/test_ollama_embeddings.py`**

Cover, using `respx` mocks (OLLAMA_URL `http://ollama.test:11434`, no real network):
- `test_local_embedding_calls_ollama_api_and_returns_vectors`: settings ollama/demo, respx POST `/api/embed` returns `{"model":"qwen3-embedding:0.6b","embeddings":[[0.1,0.2],[0.3,0.4]]}`; `await client.embed(["a","b"])` -> vectors match, `model=="qwen3-embedding:0.6b"`, `dim==2`; request body `{"model":"qwen3-embedding:0.6b","input":["a","b"]}`; request has no `Authorization` header; `client._client` pooling created only for Ollama.
- `test_ollama_embedding_batches_preserve_order`: `embed_batch_size=2`, 3 texts -> 2 POSTs with `input` batches `["t0","t1"]`, `["t2"]`; response vectors concatenated in order; model fallback when response omits `model`.
- `test_local_embedding_empty_texts_makes_no_http_call`: `await client.embed([])` returns empty vectors/dim 0/model configured and `len(respx.calls) == 0`.
- `test_local_embedding_with_demo_generation_never_calls_cloud`: embed hits only Ollama; `await client.generate("Q?", [ChunkInput(...)])` returns extractive demo answer with `[DEMO extractive, no LLM]` and no chat URL call; `describe_image` raises `DemoModeUnsupportedError` (status 501).
- `test_local_embedding_with_cloud_generation_uses_both_backends`: settings embedding ollama + generation cloud + `llm_api_key="sk-secret"` + embedding_api_key="" ; embed hits Ollama (no auth header), generate hits chat URL with `Authorization: Bearer sk-secret`; no embedding API key required.
- `test_ollama_embedding_404_model_missing_is_sanitized`: 404 body `{"error":"model ... not found"}` -> `UpstreamApiError`, `status_code==404`, message contains model name and `ollama pull`, does not contain `http://`, URL host, or secret.
- `test_ollama_embedding_http_and_transport_errors_are_sanitized`: 500 -> status 502 safe message; `respx` `httpx.ConnectError("boom http://internal")` -> status 503 safe message without URL/raw error; JSON invalid / non-object / missing embeddings -> status 502.
- `test_ollama_embedding_rejects_invalid_vectors`: parametrize count mismatch, empty vector, ragged dimensions across batches, string/bool/NaN/Infinity values -> `UpstreamApiError(502)` each; no vectors returned.
- `test_demo_and_cloud_paths_unchanged`: auto no keys still demo/no HTTP; programmatic external no keys still raises `MissingApiKeyError`; existing tests unchanged.

Run targeted test: expect FAIL for missing Ollama behavior/imports.

- [ ] **Step 2: Implement routing and Ollama adapter in `llm_client.py`**
  - Route `embed`, `generate`, `describe_image` via `embedding_mode`/`generation_mode` instead of global `effective_mode`.
  - Implement `_embed_ollama` and `_post_ollama_embed`; keep existing cloud path behavior and error text intact.
  - Keep `_post_json` unchanged for cloud; do not add dependencies.

- [ ] **Step 3: Run targeted and full Python suite**
Run: `cd ai-python; $env:OPENCODE_SESSION_ID=$null; $env:UV_OFFLINE=1; uv run --frozen pytest -q`
Expected: all new tests plus existing 57+ pass; no network leaks.

- [ ] **Step 4: Commit**

```bash
git add ai-python/app/llm_client.py ai-python/tests/test_ollama_embeddings.py
git commit -m "feat(ai-python): add Ollama embedding adapter and capability routing"
```

---

### Task 3: Gateway health sanitization and UI provider labels

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java` (`sanitizeAiPythonHealth`)
- Modify: `gateway-java/src/main/resources/static/app.js` (`fetchHealth` label logic)
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/HealthSanitizationTest.java`
- Test: full Java suite (any exact-shape health assertions found by test run)

**Interfaces:**
- Consumes: `/api/health` `ai_python` object, `embedding_mode`/`generation_mode` from Task 1; legacy `mode` and `api_key_configured`.
- Produces: sanitized `/api/health` `ai_python` object with additive fields `embedding_mode` and `generation_mode` (string or `null` like `mode`; whitelist only; never URLs/models/keys/raw errors). `/v1/health` unchanged (still `{status, documents, chunks}`). UI pill labels:
  - legacy/missing new fields: existing behavior unchanged;
  - `embedding_mode=="demo"` and `generation_mode=="demo"` -> `DEMO (extractive)` (`pill-warn`);
  - `embedding_mode=="ollama"` and `generation_mode=="demo"` -> `Local embeddings · DEMO` (`pill-ok`);
  - `embedding_mode=="ollama"` and `generation_mode=="cloud"` -> `Local embeddings · External AI` (`pill-ok` if `api_key_configured`, else `Local embeddings · External AI (no API key)` `pill-warn`);
  - cloud/cloud or legacy external -> existing `External AI` / `External AI (no API key)` logic.

- [ ] **Step 1: Write failing Java test assertions**
  - Update `HealthSanitizationTest.orchestratorHealthKeepsOnlySanitizedFields` AI mock body to include `"embedding_mode":"ollama","generation_mode":"demo"` (plus unsafe fields) and assert exact `ai_python` fields include `status`, `api_key_configured`, `mode`, `embedding_mode`, `generation_mode`; assert values; assert no leaked URL/model/error/secret. Update unreachable-health exact field assertions to expect nullable `embedding_mode`/`generation_mode` too (or fallback null). Add any missing test for gateway `/api/health` exposing new values safely.
  - Update/add test proving raw values (`ollama`/`demo`) are allowed while unknown/dangerous fields are dropped.

Run: `cd gateway-java; .\mvnw.cmd -q -Dtest=HealthSanitizationTest test`
Expected: FAIL because sanitized response lacks new fields.

- [ ] **Step 2: Implement gateway sanitization + UI labels**
  - In `sanitizeAiPythonHealth`, whitelist/put `embedding_mode` and `generation_mode` with string-or-null behavior, keeping order/serialization JSON-safe.
  - In `app.js` `fetchHealth`, implement label branches above with existing escaping; no new DOM ids.
  - Keep `/v1/health` minimal unchanged.

- [ ] **Step 3: Run Java suite and JS syntax**
Run: `cd gateway-java; .\mvnw.cmd -q clean test` -> all 120+ pass.
Run: `node --check gateway-java/src/main/resources/static/app.js` -> exit 0.

- [ ] **Step 4: Commit**

```bash
git add gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java gateway-java/src/main/resources/static/app.js gateway-java/src/test/java/com/ragv2/gateway/HealthSanitizationTest.java
git commit -m "feat(gateway): expose embedding/generation modes and local-provider UI labels"
```

---

### Task 4: Ollama Compose overlay, env template, and config CI

**Files:**
- Modify: `compose.yaml` (`ai-python.environment` additions)
- Create: `compose.ollama.yaml`
- Modify: `.env.example`
- Modify: `.github/workflows/ci.yml` (compose-config job: validate Ollama overlay and pull profile)

**Interfaces:**
- Consumes: release/dev/benchmark Compose overlays and existing env interpolation.
- Produces:
  - `compose.yaml` `ai-python` env:
    - `EMBEDDING_PROVIDER: "${EMBEDDING_PROVIDER:-auto}"`
    - `LLM_PROVIDER: "${LLM_PROVIDER:-auto}"`
    - `OLLAMA_BASE_URL: "${OLLAMA_BASE_URL:-http://ollama:11434}"`
    - `OLLAMA_EMBEDDING_MODEL: "${OLLAMA_EMBEDDING_MODEL:-qwen3-embedding:0.6b}"`
  - `compose.ollama.yaml`:
    - `ollama` service: `image: ollama/ollama:0.40.24`, `pull_policy: missing`, `restart: unless-stopped`, `security_opt: [no-new-privileges:true]`, env `OLLAMA_HOST: "0.0.0.0:11434"`, `expose: ["11434"]` (no `ports`), volume `ollama_data:/root/.ollama`, healthcheck using image CLI (`["CMD", "ollama", "list"]` verified during implementation), logging `json-file` 10m x3, deploy limits `${OLLAMA_CPUS:-2.0}` / `${OLLAMA_MEMORY_LIMIT:-2g}`.
    - `ollama-pull` service: same pinned image, `profiles: ["pull"]`, `restart: "no"`, no ports/volumes, env `OLLAMA_HOST: "http://ollama:11434"` + `OLLAMA_EMBEDDING_MODEL: "${OLLAMA_EMBEDDING_MODEL:-qwen3-embedding:0.6b}"`, `depends_on.ollama.condition: service_healthy`, shell command to run `ollama pull "$OLLAMA_EMBEDDING_MODEL"`.
    - `volumes: ollama_data:`.
  - `.env.example`: keep active lines demo-ready (`AI_MODE=auto`, bind/limits defaults, no active secrets). Add commented provider-selection section (`EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`); rewrite Ollama option with internal overlay commands, model tiers/sizes/default, local+demo config, local+cloud note, reset/re-ingest warning; retain existing OpenCode/generic cloud blocks and comments.
  - CI compose-config validates `compose.yaml`, dev, benchmark overlay, `compose.ollama.yaml`, and `compose.ollama.yaml` with `AI_PYTHON_WORKERS=4` and profile `pull` (e.g. `AI_PYTHON_WORKERS=4 docker compose -f compose.yaml -f compose.ollama.yaml --profile pull config -q`).

- [ ] **Step 1: Write config files and run validation**
  - Make exact edits above.
  - Validation commands (all with empty env file / no real `.env`):
    - `docker compose --env-file .superpowers/sdd/plug-and-play-mvp/empty.env -f compose.yaml config -q`
    - same with `-f compose.dev.yaml`, `-f compose.benchmark.yaml`, `-f compose.ollama.yaml`, and `-f compose.ollama.yaml -f compose.dev.yaml`
    - with overlay inspect JSON: `ollama` has no `ports`, has `expose` 11434 and `ollama_data`; `ollama-pull` requires `--profile pull`; base `ai-python` env includes new vars with defaults.
    - CI YAML parse via Python/PyYAML.
  - Confirm default configs/images unchanged and `compose.ollama.yaml` does not alter gateway/rust services.

- [ ] **Step 2: Commit**

```bash
git add compose.yaml compose.ollama.yaml .env.example .github/workflows/ci.yml
git commit -m "feat(compose): add optional Ollama overlay and provider env example"
```

---

### Task 5: Bash setup script and tests

**Files:**
- Create: `scripts/setup.sh`
- Create: `scripts/test_setup.sh`
- Modify: `.github/workflows/ci.yml` (run bash setup test in CI; e.g., compose-config job)

**Interfaces:**
- Consumes: `.env.example`, `compose.yaml`, `compose.dev.yaml`, `compose.ollama.yaml`, Docker Compose CLI; existing `.env` optionally.
- Produces `scripts/setup.sh` supporting flags in Global Constraints:
  - interactive menu when `--mode` absent (Cloud vs Local; local tier 0.6b/4b/8b; local generation demo/cloud; cloud provider opencode/generic);
  - noninteractive with flags + keys from env/existing `.env`; hidden interactive prompts (`read -rsp`) when TTY; missing required cloud key exits nonzero before modifying `.env`;
  - env update helper behavior:
    - if `ENV_FILE` exists: backup to `${ENV_FILE}.bak.<YYYYMMDD-HHMMSS>` (unique suffix if needed) and preserve all unrelated lines/comments; update or insert managed keys: `AI_MODE` (`external` cloud, `auto` local), `EMBEDDING_PROVIDER` (`cloud` cloud, `ollama` local), `LLM_PROVIDER` (`cloud` cloud or local+cloud, `demo` local+demo), `OLLAMA_BASE_URL=http://ollama:11434`, and for local `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:<tier>`; cloud fields:
      - opencode preset (cloud or local+cloud): write generic vars with OpenCode defaults: `LLM_API_KEY=<key>`, `LLM_CHAT_URL=https://opencode.ai/inference/go/openai/v1/chat/completions`, `LLM_MODEL=deepseek-v4.1-flash`; if cloud mode also `EMBEDDING_API_KEY=<key>`, `EMBEDDING_URL=https://opencode.ai/inference/go/openai/v1/embeddings`, `EMBEDDING_MODEL=gemini-embedding-2`;
      - generic preset (cloud): `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY` (default same as LLM key), `EMBEDDING_URL`, `EMBEDDING_MODEL` with defaults from `.env.example` (Gemini URLs/models); local+cloud generic writes only LLM vars (`LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`);
      - if `ENV_FILE` absent: copy `.env.example` to `ENV_FILE` first (backup not needed), then apply updates.
    - Existing values can be reused when interactive prompt left blank; env vars override prompts for noninteractive.
  - Model switch warning: if existing `.env` had a different effective embedding provider/model (e.g., `EMBEDDING_PROVIDER`/`OLLAMA_EMBEDDING_MODEL`/embedding cloud model differ from target), print warning mentioning incompatible existing vectors, `docker compose down -v`, re-ingest; never delete volumes.
  - Compose orchestration: compose args = `--env-file "$ENV_FILE"` + `-f compose.yaml` + (`-f compose.dev.yaml` if `--dev`) + (`-f compose.ollama.yaml` if local); local runs `docker compose ... --profile pull run --rm ollama-pull` then `docker compose ... up -d --wait`; cloud runs `up -d --wait` only; `--dry-run` updates env/prints commands without executing Docker.
  - Prints next-step URLs/modes without secrets; no key values in stdout/stderr.
- Tests in `scripts/test_setup.sh` (bash, stdlib tools only):
  - Setup test temp dir; create stub `docker` executable in temp PATH logging args to a log file and returning 0; use temp env file path; run setup noninteractively with env vars; assert:
    1. local+demo with preexisting `.env` (custom `RAG_API_KEY`, `GATEWAY_BIND`, `RAG_AUTH_MODE`, limits, comments, old cloud keys) updates managed keys, preserves unrelated lines byte-for-byte/comments, creates backup containing original, env has expected values, docker log shows `-f compose.ollama.yaml`, `--profile pull run --rm ollama-pull`, then `up -d --wait`; no secret in captured output.
    2. missing `.env` copies `.env.example` and updates managed keys.
    3. tier `4b` + switching from old `ollama` `0.6b` prints warning with `down -v`/re-ingest; no volume deletion; new model tag written.
    4. local+cloud generic with env `LLM_API_KEY=sk-test` writes `LLM_PROVIDER=cloud`, LLM vars, `EMBEDDING_PROVIDER=ollama`, no embedding key required; docker overlay/pull present.
    5. cloud opencode with env `OPENCODE_GO_KEY` or `LLM_API_KEY` writes cloud/cloud, `AI_MODE=external`, OpenCode endpoints/models via generic vars; docker args exclude `compose.ollama.yaml`/pull, preserve `RAG_API_KEY`.
    6. invalid `--mode`/`--embedding-tier`/missing required key exits nonzero and leaves `.env` unchanged.
    7. `--dry-run` updates env but records no docker invocations.
  - `bash -n scripts/setup.sh scripts/test_setup.sh`.

- [ ] **Step 1: Write `scripts/test_setup.sh` first (RED)**
Run: `bash scripts/test_setup.sh` -> FAIL because `scripts/setup.sh` missing.

- [ ] **Step 2: Implement `scripts/setup.sh`**
  - Implement arg parsing, prompts, env update/backup, warning, compose orchestration, `--dry-run`; use `set -euo pipefail`, quote paths, store secrets only in variables/env file, never echo.
  - Prefer small helper functions (`env_get`, `env_set`, `resolve_embedding_identity`, `run_compose`) for testability.

- [ ] **Step 3: Run bash tests + syntax + fix**
Run: `bash scripts/test_setup.sh` and `bash -n scripts/setup.sh scripts/test_setup.sh` -> PASS.

- [ ] **Step 4: Add CI step and commit**
  - Add `bash scripts/test_setup.sh` step in `.github/workflows/ci.yml` (compose-config job).
```bash
git add scripts/setup.sh scripts/test_setup.sh .github/workflows/ci.yml
git commit -m "feat(setup): add Bash guided setup for cloud and local Ollama embeddings"
```

---

### Task 6: PowerShell setup script, Windows wrapper, and tests

**Files:**
- Create: `scripts/setup.ps1`
- Create: `setup.cmd`
- Create: `scripts/test_setup.ps1`
- Modify: `.github/workflows/ci.yml` (run PowerShell setup tests with `pwsh` on ubuntu-latest)

**Interfaces:**
- Consumes: same contracts/files as Task 5; existing `.env.example`, compose files, Docker Compose.
- Produces:
  - `scripts/setup.ps1` with parameters `-Mode`, `-EmbeddingTier`, `-Generation`, `-Provider`, `-Dev`, `-DryRun`, `-EnvFile`, `-Yes`; same interactive/noninteractive behavior, hidden prompts via `Read-Host -AsSecureString`, env update/backup/warning/orchestration/output as Task 5 (same managed key values and flags resulting in identical `.env` output for the same inputs). Use `.env` line-based preserve/update logic compatible with Windows PowerShell 5.1+ and PowerShell 7.
  - Root `setup.cmd` double-click wrapper: resolves its own directory, invokes `powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\setup.ps1" %*`; pauses only when launched without arguments/double-click so automation args are not blocked.
- `scripts/test_setup.ps1` (UTF-8, works on Windows PowerShell 5.1 and PowerShell 7/Unix `pwsh`): temp dir stub `docker` executable (`.cmd` on Windows / shell script on Unix) logging args; temp env file; covers same core cases as bash tests (preserve/backup, local+demo + pull ordering, tier switch warning, local+cloud, cloud opencode, invalid args/unchanged env, no secret output, dry-run no docker). Exits nonzero on assertion failure, prints concise pass count.

- [ ] **Step 1: Write `scripts/test_setup.ps1` first (RED)**
Run (Windows): `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1` -> FAIL because `scripts/setup.ps1` missing.

- [ ] **Step 2: Implement `scripts/setup.ps1` and `setup.cmd`**
  - Mirror Task 5 behavior exactly; parse parameters explicitly, validate before modifying files; stub-friendly `docker` invocation (no interactive `Read-Host` in noninteractive path); use temp/safe file writes preserving encoding/line endings where practical (UTF-8 without BOM; write `.env` UTF-8).
  - Validate script parse via PowerShell parser (`[System.Management.Automation.Language.Parser]::ParseFile(...)` no errors).

- [ ] **Step 3: Run PowerShell tests and syntax**
Run: `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1` -> PASS; also run `pwsh -NoProfile -File scripts/test_setup.ps1` if available. Verify `setup.cmd` content/behavior (wrapper check).

- [ ] **Step 4: Add CI step and commit**
  - Add `pwsh -NoProfile -File scripts/test_setup.ps1` step in `.github/workflows/ci.yml` (alongside bash test).
```bash
git add scripts/setup.ps1 scripts/test_setup.ps1 setup.cmd .github/workflows/ci.yml
git commit -m "feat(setup): add PowerShell guided setup and Windows wrapper"
```

---

### Task 7: Documentation, CI Ollama end-to-end smoke, and final verification

**Files:**
- Modify: `README.md`
- Modify: `docs/USAGE.md`
- Modify: `.github/workflows/ci.yml` (add Ollama smoke job or extend smoke; ensure job timeout/failure logs/cleanup)
- Test/validate: full Python/Java suites, benchmark harness tests, setup tests (bash + PowerShell), compose configs, real Ollama E2E locally if Docker available.

**Interfaces:**
- Consumes: all previous tasks; GitHub Actions Ubuntu runner with Docker Compose; release `compose.yaml` + `compose.dev.yaml` (new ai-python code must be built locally because GHCR `0.1.0` images predate this feature) + `compose.ollama.yaml`.
- Produces:
  - CI job `ollama-smoke` (Ubuntu, CPU, `timeout-minutes: 30`):
    1. checkout;
    2. write/export env: `AI_MODE=auto`, `EMBEDDING_PROVIDER=ollama`, `LLM_PROVIDER=demo`, `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b`, `OLLAMA_BASE_URL=http://ollama:11434`, `GATEWAY_BIND=127.0.0.1`, `GATEWAY_PORT=8080`;
    3. `docker compose -f compose.yaml -f compose.dev.yaml -f compose.ollama.yaml --profile pull run --rm ollama-pull` (pull model explicit/foreground);
    4. `docker compose -f compose.yaml -f compose.dev.yaml -f compose.ollama.yaml up -d --build --wait --wait-timeout 300`;
    5. verify `GET /healthz` ok, `GET /api/health` shows `ai_python.embedding_mode=="ollama"`, `generation_mode=="demo"`, and run `bash scripts/smoke.sh` (which exercises Ollama embeddings on ingest/query);
    6. verify only gateway has a published host port / Ollama not published; show logs on failure; `down -v --remove-orphans` in `if: always()`.
  - `docs/USAGE.md`:
    - update TOC with "Local embeddings with Ollama" section (and update old Ollama/provider bullets to point there);
    - document model tiers/sizes/context, CPU default + NVIDIA GPU note (NVIDIA Container Toolkit; manual compose reservation), RAM expectations for 4b/8b;
    - setup scripts usage: Windows double-click `setup.cmd`, PowerShell/Bash interactive examples, noninteractive flags examples (`--mode local --embedding-tier 0.6b --generation demo --dev`, cloud example), backup/warning behavior;
    - manual Compose commands (`--profile pull run --rm ollama-pull`, `up -d --wait`), `EMBEDDING_PROVIDER`/`LLM_PROVIDER` resolution table with legacy `AI_MODE` compatibility, health fields, switching/reset (`down -v`/re-ingest/dimension 409), troubleshooting (model missing/pull, port/memory, Ollama logs, `api_key_configured` nuance, dev overlay vs release images);
    - config reference additions (`OLLAMA_*`, `OLLAMA_CPUS`, `OLLAMA_MEMORY_LIMIT`).
  - `README.md`: short mention in "Demo vs real AI" and/or quickstart docs of local embeddings via Ollama + `setup` scripts; link `docs/USAGE.md`; keep short.
  - Local/coordinator validation (Docker active): run CI-equivalent Ollama E2E with `qwen3-embedding:0.6b` via dev overlay; verify ingest/query output sources and `/api/health` modes; verify Ollama container has no host port; verify setup script interactive/noninteractive produce expected `.env` using temp env file/fake docker and actual start with real docker if feasible; clean up stack/volumes; no secrets in tracked files.

- [ ] **Step 1: Update docs and CI job**
- [ ] **Step 2: Run full validation**
  - Python: `cd ai-python; $env:OPENCODE_SESSION_ID=$null; $env:UV_OFFLINE=1; uv run --frozen pytest -q`
  - Java: `cd gateway-java; .\mvnw.cmd -q clean test`
  - Benchmark harness: `python -m unittest discover -s scripts -p "test_benchmark.py" -v`
  - Setup: `bash scripts/test_setup.sh`; `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
  - Compose configs with empty env for base/dev/benchmark/ollama/pull profile; YAML parse CI; `node --check gateway-java/src/main/resources/static/app.js`; `git diff --check`; secret scan.
  - Real E2E local if Docker available (pull `ollama/ollama:0.40.24` + model 0.6b; dev build + ollama overlay; smoke + `/api/health` assertions; health check; cleanup).
  - Expected: all suites green; E2E smoke passes; release GHCR images untouched (note in docs that release images must be published after merge for default release mode; `--dev` builds this branch).

- [ ] **Step 3: Independent review handoff**
  - Commit docs/CI task changes and provide branch summary/evidence; dispatch independent whole-branch reviewer per SDD workflow; fix findings and re-review; coordinator final validation; no push/merge until approved/published per user direction.

- [ ] **Step 4: Commit**
```bash
git add README.md docs/USAGE.md .github/workflows/ci.yml
git commit -m "docs: document local Ollama embeddings and add CI smoke"
```
