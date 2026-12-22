# Hybrid RAG Engine v2 — Interface Agent Handoff

Snapshot: 2026-12-22
Repository: `C:\RAGv2` (`fareloj/hybrid-rag-engine-v2`)
Branch: `main`
Parent commit: `0f10432` (`docs: add interface agent context snapshot`)
Handoff commit: local commit on top of `0f10432` adding this file and its README link (not pushed)
Remote `origin/main`: `eec02ac` (`chore(release): bump version to 0.3.1`, tag `v0.3.1`)
Local state: clean working tree; `main` is 2 commits ahead of `origin/main`.

Read `docs/INTERFACE_AGENT_CONTEXT.md` first; it is the descriptive snapshot of
the project and interface-facing structure for the new interface work.

## 1. Handoff purpose

The next task is creating a new interface for the RAG. No design, plan, or
implementation for that new interface has started. The existing built-in UI is
still the static vanilla JavaScript interface described in
`docs/INTERFACE_AGENT_CONTEXT.md`.

Undecided product/architecture points that need a decision before
implementation:

- Whether the new interface replaces the current static UI at `/` or is added
  alongside it under another path or separate origin/service.
- Frontend stack/build pipeline (current UI has none: plain HTML/CSS/JS served
  from `gateway-java/src/main/resources/static/`).
- Which capabilities are in the first interface scope (the current UI only has
  document upload/list/delete, document selection, hybrid/vector/bm25 mode,
  `top_k`, API key, synchronous query, sources, and timings; streaming, async
  jobs, metadata filters, weights, MMR, pagination, tenants/RBAC, and OpenAI
  endpoints are not in the current UI).

## 2. Work completed before this handoff

The onboarding/backend-integration workstream and two release bumps are done,
tested, and pushed:

- `v0.3.0` (`21d9068`) and `v0.3.1` (`eec02ac`) are annotated tags pushed to
  `origin`; existing tags `v0.1.0` and `v0.2.0` remain untouched.
- Credential/endpoint pairing security fix (`51827ea`) prevents cross-origin
  provider key reuse.
- Onboarding and backend integration tasks (`e1df6a3`..`edf2c8d`) added isolated
  demo setup, Docker daemon checks, `docs/INTEGRATION.md`, scoped `/v1/ingest`
  error mapping, configurable timeouts, strict limits, `/readyz`, mode-aware
  `/v1/models` and streaming labels, OpenAPI validation, and related tests.
- First-run docs simplification (`41a3cfd`, `31507e8`): guided setup first in
  README Quick start, Windows `Invoke-RestMethod` examples, web UI first,
  minimal `.env.example`, full `docs/ENV_REFERENCE.md`.
- Local-only commit `0f10432` added `docs/INTERFACE_AGENT_CONTEXT.md` and its
  README link. It has not been pushed; pushing requires explicit user approval.

Cross-family reviews by Muse Ember 1.1 at max effort are recorded under the
git-ignored `.superpowers/sdd/onboarding-backend-integration/` directory:

- `review-report.md` — implementation review: Ready, 0 Critical / 0 Important /
  7 Minor parked.
- `plan-conformance-report.md` and `plan-conformance-fixes.md` — plan conformance
  audit, fix commit, and scoped re-review.
- `onboarding-docs-review-report.md` — onboarding docs review, fixes, and
  scoped re-review (Ready, 0 Critical / 0 Important / 2 Minor parked).
- `final-validation.md` — local suite and integration-example evidence.

## 3. Open parked items from prior reviews

All are non-blocking and were explicitly parked by coordinator ruling:

1. Health probe timeout does not cancel the underlying HTTP call
   (`HealthProbeService.java`), and `ReadinessService` joins futures without a
   per-future guard.
2. Interactive typed key source `EXPLICIT` bypasses the OpenCode custom-origin
   check in both setup scripts.
3. Bash `url_origin` accepts only lowercase `http://`/`https://` schemes
   (fail-closed parity gap).
4. Parallel readiness test uses a wall-clock `<750ms` assertion
   (`ReadinessServiceTest.java`).
5. Docs/help say demo "never reads `.env`" although interactive mode performs
   one sanctioned pre-menu read to choose the default.
6. OpenAPI validator pins are duplicated between CI and
   `scripts/requirements-openapi.txt`.
7. README punctuation restoration is partial (cosmetic); env-variable docs test
   uses substring matching (content currently correct; `RAG_API_KEYS_FILE` is
   present in `docs/ENV_REFERENCE.md`).
8. Task 12 integration examples were executed against an equivalent local stack
   (offline Rust build container + venv uvicorn + gateway jar) instead of the
   prescribed Compose project, because image pulls were not allowed; this is
   recorded transparently in `final-validation.md`.

## 4. Interface-relevant state

- Existing UI assets: `gateway-java/src/main/resources/static/index.html`,
  `app.js`, `styles.css`, `ui-status.js`; served at `/` by the gateway. There
  is no frontend package manager or build step. `scripts/test_ui_status.mjs`
  is run by CI (`node scripts/test_ui_status.mjs`).
- Gateway base URL: `http://localhost:8080`; only `gateway-java` publishes a
  port (`127.0.0.1:8080` default). `ai-python` (`8001`) and `engine-rust`
  (`8002`) are internal Compose-network services.
- Current UI uses legacy `/api` endpoints (`/api/health`, `/api/documents`,
  `/api/query`). The modern `/v1` surface supports sync/async ingest jobs,
  idempotency, streaming `/v1/query` SSE, metadata filters, vector/BM25 weights,
  MMR rerank, cursor pagination, and OpenAI-compatible endpoints.
- Authentication: `Authorization: Bearer <key>` or `X-API-Key: <key>`; keys
  never in query strings. Current UI keeps the key in tab `sessionStorage`
  under `ragv2.apiKey`. Public paths: `/healthz`, `/readyz`, `/api/health`,
  `/v1/health`, `/v1/openapi.yaml`, and static UI paths.
- Auth modes: `auto` (loopback open only when no key configured; any key
  requires auth; non-loopback without key fails startup), `api_key` (always
  require key), `off` (explicit dev-only disable). Multi-key static registry
  supports tenants and `admin|ingest|query|read` roles; there is no login,
  session, OAuth, or runtime key-management API.
- CORS: disabled by default (`RAG_CORS_ALLOWED_ORIGINS` empty sends no CORS
  headers). A same-origin UI served by the gateway needs no CORS; a UI on
  another origin needs its exact origin configured in
  `RAG_CORS_ALLOWED_ORIGINS` (and host/Origin rules in local exposure).
- Streaming: `/v1/query` and `/v1/chat/completions` SSE use HTTP `POST` with
  JSON bodies; browser `EventSource` is GET-only and cannot set
  `Authorization`, so `fetch` streaming is the browser-compatible path.
- Demo mode: no keys needed; embeddings `demo-embedding-384`, answers
  `demo-extractive` prefixed `[DEMO extractive, no LLM]`; images unsupported
  (`422` on `/v1/ingest`, `501` on legacy `/api`); zero hits return `200` with
  fallback answer, `model: null`, `sources: []`.
- Health: `/healthz` liveness, `/readyz` backend readiness (public, sanitized
  reasons), `/v1/health` `{status, documents, chunks}`, `/api/health` sanitized
  aggregate with effective `embedding_mode`/`generation_mode` and key booleans.
  `/metrics` is gateway-only and not an interface data endpoint.
- Limits/defaults and error shapes are documented in `docs/USAGE.md` and
  `docs/ENV_REFERENCE.md`; OpenAPI contract is
  `gateway-java/src/main/resources/static/v1/openapi.yaml` (also served at
  `/v1/openapi.yaml`, version `0.3.1`).
- Embedding dimension is persisted by the Rust index; switching providers to an
  incompatible dimension returns `409 conflict` until reset/re-ingest.
- If the new interface changes static assets only, it ships inside the
  `gateway-java` jar/image. A separate service or origin would add Compose,
  image, release workflow, CI, CORS, auth, and docs surface area.

## 5. Repository and environment facts

- Working directory: `C:\RAGv2`, Windows, PowerShell; Git Bash available at
  `C:\Program Files\Git\bin\bash.exe`; `pwsh` (PowerShell 7) is not installed on
  this host. Python project venv: `ai-python\.venv`.
- Docker Desktop is installed; the daemon may need to be started. Release
  `0.3.1` images are published to GHCR by the tag workflow; local Docker images
  previously present were older (`0.1.0`/local dev) and should not be assumed to
  match HEAD.
- Never read, print, or commit the real `C:\RAGv2\.env`. Use
  `.superpowers/empty.env` or temp files for Compose/config checks.
- Do not pull images or Ollama models without explicit approval; do not delete
  Docker volumes.
- Repository content, docs, UI, comments, and commits are in English.
- `AGENTS.md` "Current workstream" section still carries the 2026-12-19
  priorities and has not been updated for the new-interface task.

## 6. Last recorded validation

From the `0.3.1` release cycle and final local runs:

- `python scripts/test_docs.py` — 14 tests, OK
- `python scripts/test_monitoring.py` — 11 tests, OK
- `uv run --no-project --with openapi-spec-validator==0.9.0 --with PyYAML==6.0.4 python scripts/validate_openapi.py` — valid
- `docker compose --env-file .superpowers/empty.env config -q` — exit 0
- `cd ai-python; uv run --frozen pytest -q` — 192 passed
- `cd gateway-java; .\mvnw.cmd -B test` — 471 tests, 0 failures/errors
- `bash scripts/test_setup.sh` — 294 passed, 0 failed
- `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/test_setup.ps1`
  — 347 passed, 0 failed
- `git diff --check` — clean

Relevant commands to rerun after interface changes are in `docs/USAGE.md`
(section 13) and `README.md` (Documentation and development). Integration
examples and the live demo stack were validated against an equivalent local
stack; see `.superpowers/sdd/onboarding-backend-integration/final-validation.md`.

## 7. Workflow and constraints for the next agent

- Preserve `/v1` and legacy `/api` contracts, demo mode, and existing security
  boundaries unless the task explicitly changes them.
- Follow the cross-model workflow in `AGENTS.md`: coordinator owns dispatch,
  agents do not dispatch their own subagents, every subagent/reviewer runs at
  maximum reasoning effort on Muse Ember 1.1 or DeepSeek V4.1 Flash 1214, and
  DeepSeek-authored design/plan/code/docs must receive independent cross-family
  Muse Ember 1.1 (`opencode-go/muse-ember-1.1#max`) review with fixes returning
  to the author family and re-review.
- User approval of design/plan is required before implementation begins.
- Keep task briefs, reports, review packages, and rulings in `.superpowers/`;
  do not commit scratch artifacts or secrets.
- Do not push, merge, tag, publish releases/images, or delete branches/volumes
  without explicit user approval. Existing release tags are immutable; new
  compatible features get a new minor tag, fixes get a new patch tag, and
  version defaults, package metadata, OpenAPI version, and docs update together.
- Preserve the guardrails: no model weights in Git/images, no Docker socket
  mounts, `RAG_API_KEY` never reaches `ai-python`/Ollama, no secrets or internal
  URLs in responses/UI.
