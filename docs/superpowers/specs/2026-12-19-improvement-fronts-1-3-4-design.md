# Improvement Fronts 1, 3 and 4 — Design

**Date:** 2026-12-19
**Status:** Proposed (awaiting Ember review and user approval)
**Scope:** Robustness/release quick wins (front 1), Product/API phase 2 (front 3), and Observability/operations (front 4). Front 2 (local chat/LLM generation, reindex/model-switch safety) is explicitly out of scope for now.

## 1. Goals and constraints

This design evolves Hybrid RAG Engine v2 without breaking the existing synchronous `/v1` contract, the legacy `/api` contract, the web UI, demo mode, or existing tests. All repository content, code, docs, and UI text remain in English.

Hard constraints carried from `AGENTS.md`:

- SemVer tags are immutable; no tag, push, merge, or release happens without user approval. Implementation stays on a local branch and in local commits until approved.
- Images stay generic (no model weights, no Docker socket, no secrets baked). `RAG_API_KEY` and new gateway API keys never reach `ai-python` or Ollama; provider keys for generation/embedding remain in `ai-python` only.
- Never read, print, or commit the real `.env`. Tests/Compose checks use temporary env files or shell env.
- Follow cross-model workflow: coordinator (DeepSeek) authors design/plans; one Ember reviewer reviews them; implementation is split across DeepSeek/Ember with cross-family review; user approves this design and plans before implementation starts.
- TDD for behavior changes; run Python 86+, Java 122+, Rust, benchmark harness, setup Bash and PowerShell suites, Compose config checks, and `git diff --check` before completion.
- Local host disk is constrained (~1.6 GB free); verification must avoid heavy local Ollama model pulls. Real Ollama validation stays in the existing GitHub Actions `ollama-smoke` job. Docker tests use the dev Compose demo stack unless explicitly noted.

New features are additive and opt-in where they can change behavior; defaults preserve current behavior.

## 2. Delivery order and plan map

The fronts are split into independently testable plans because front 3 is a set of subsystems, not one change:

1. **Front 1** — robustness/release quick wins (independent; can run first).
2. **Front 3A** — tenancy, multi-key RBAC, per-key rate limits, persistence migrations (foundation for 3B–3D).
3. **Front 3B** — search/document API improvements: metadata, weighted RRF, MMR reranking, cursor pagination.
4. **Front 3C** — asynchronous ingest jobs and idempotency (builds on 3A/3B).
5. **Front 3D** — OpenAI-compatible endpoints, configurable CORS, SSE streaming (builds on 3A–3C).
6. **Front 4** — observability and operations, implemented after 3C/3D so metrics, logs, backup/restore, soak, and CI matrix cover the new endpoints and jobs.

Front 1 is independent of 3/4; within front 3, 3A must precede 3B/3C/3D; 3B and 3C both touch ingest/query paths and should be sequential; 3D follows them. Front 4 follows 3C for async-job gauges and structured streaming logs.

## 3. Front 1 — Robustness and release quick wins

### 3.1 Maven retry/backoff and build caching

- Add `gateway-java/mvn-retry.sh` (POSIX sh), invoked by Dockerfile and CI. It runs `mvn -B "$@"`, retrying failed builds with exponential backoff. Defaults: `MVN_RETRY_ATTEMPTS=5`, `MVN_RETRY_BASE_DELAY=2` seconds (delays 2/4/8/16). On final failure it exits with Maven's status. It must never hide a genuine compilation/test failure: retries cover any non-zero Maven exit because Maven Central 429 is indistinguishable from a build error; logs show each attempt and the final pass/fail. `MVN_RETRY_BASE_DELAY=0` is used in unit tests.
- Unit test `scripts/test_mvn_retry.sh` uses a fake `mvn` on `PATH` to prove: first-attempt success (1 call), success on third attempt (3 calls), exhausted attempts (non-zero exit, exact call count), and arguments forwarded. Added to CI setup tests.
- `gateway-java/Dockerfile` uses `# syntax=docker/dockerfile:1.7` and BuildKit cache mounts scoped by `TARGETARCH`:
  - `COPY pom.xml mvn-retry.sh ./`
  - `RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q dependency:go-offline`
  - after copying sources: `RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q package -DskipTests`
- `ai-python/Dockerfile` uses a uv cache mount (`id=uv-${TARGETARCH}`, target `/root/.cache/uv`). `engine-rust/Dockerfile` declares `ARG TARGETARCH` in the builder, mounts the cargo registry at `/usr/local/cargo/registry` and the build output at `/cache/target` (`CARGO_TARGET_DIR=/cache/target`) keyed by `TARGETARCH`, and after the release build copies the binary out of the cache mount to `/app/engine-rust-bin` inside the same `RUN`; the runtime stage copies `/app/engine-rust-bin` to `/usr/local/bin/engine-rust` (BuildKit cache-mount contents are otherwise not committed to the image layer). Gateway builder also declares `ARG TARGETARCH` for `m2-${TARGETARCH}`.
- CI Java test job invokes `sh ./mvn-retry.sh test` in `gateway-java` (works on Linux and Windows via Git Bash; see front 4 matrix).

### 3.2 Setup script and review minors

Apply to both `scripts/setup.sh` and `scripts/setup.ps1` with matching behavior and tests:

1. **Empty values:** `--mode=`, `--embedding-tier=`, `--generation=`, `--provider=`, `--env-file=` (Bash) and passed empty/whitespace values (PowerShell) fail with the same message used when the flag has no value. Empty `--env-file=` must not reach path resolution.
2. **Non-interactive cloud preservation:** when mode/generation requires cloud and the script is non-interactive, each of `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_URL`, `EMBEDDING_MODEL` resolves as: process environment value → existing env-file value → provider preset/default. Currently existing env-file custom values are ignored in non-interactive mode and overwritten by presets; fix both scripts. Interactive prompts keep showing process/env-file/default precedence.
3. **Compose preflight before touching env:** when not dry-run, prerequisite checks verify both `docker` exists and `docker compose version` succeeds. Failure exits before creating, backing up, or updating the env file. Message: `Docker Compose plugin is not available. Install Docker Compose v2 or use --dry-run.`
4. **Restricted backups from creation:**
   - Bash: create backups under `umask 077` (`(umask 077; cp -- "$file" "$backup")`) so mode is 600 from first byte; keep final `chmod 600` best-effort. New env copies stay umask 077.
   - PowerShell: on Unix, create backup and temp files with mode 600 from creation via `sh -c 'umask 077; cp -- "$1" "$2"'` (or equivalent create-then-write without a permissive window). On Windows, apply an ACL that removes inheritance and grants only the current user (using .NET `FileSecurity`/`SetAccessRuleProtection`; no reliance on localized group names). Apply to new `.env`, backups, and temp update files. Existing permissions helper gains this behavior; tests verify mode 600 on Unix and restricted ACL on Windows.
5. **`--yes`/`-Yes` wording and behavior:** `--yes`/`-Yes` only applies to non-interactive execution and requires an explicit mode. Without a mode, both scripts fail with the same message style: Bash `No --mode provided; pass --mode cloud or --mode local when using --yes.` and PowerShell the equivalent `-Mode`/`-Yes` wording. Help text in both scripts says: `Do not prompt; requires --mode/-Mode (non-interactive).` Remove the misleading "accept defaults/skip optional prompts" wording.
6. **Mixed provider labels in the web UI:** `app.js` currently mislabels mixed mode pairs (e.g., Ollama embeddings + cloud generation shows `(no API key)` because `/health.api_key_configured` requires both keys; cloud embeddings + demo generation is unlabeled). Add additive ai-python health fields `llm_api_key_configured` and `embedding_api_key_configured` (booleans), pass them through gateway `sanitizeAiPythonHealth`, and compute labels from `embedding_mode` + `generation_mode` with correct key booleans:
   - `demo` + `demo`: `DEMO (extractive)` (warn)
   - `ollama` + `demo`: `Local embeddings · DEMO` (ok)
   - `ollama` + `cloud`: `Local embeddings · Cloud generation` (ok iff LLM key; warn otherwise)
   - `cloud` + `demo`: `Cloud embeddings · Demo generation` (ok iff embedding key; warn otherwise)
   - `cloud` + `cloud`: `Cloud embeddings · Cloud generation` (ok iff both keys; warn otherwise)
   - `demo` + `cloud`: `Demo embeddings · Cloud generation` (ok iff LLM key; warn otherwise)
   - unknown pair/unreachable: existing safe fallback.
   Move the pure label function into `gateway-java/src/main/resources/static/ui-status.js` (loaded before `app.js`; CommonJS export guarded for Node tests) and test with `node --test scripts/test_ui_status.mjs` (or plain `node scripts/test_ui_status.mjs`). Add CI assertion.

### 3.3 CI hardening

- Keep existing CI jobs; add:
  - Compose assertion that `docker compose -f compose.yaml -f compose.ollama.yaml config --services` contains `ollama`/`ai-python`/`engine-rust`/`gateway-java` and does **not** contain `ollama-pull`; with `--profile pull --services` it does include `ollama-pull`.
  - Python test in `ai-python/tests/test_ollama_embeddings.py` covering `httpx.ReadTimeout` → `UpstreamApiError(503)` with sanitized message, plus the existing count/dim/404 suite.
  - Windows PowerShell setup test job (`windows-latest`, `pwsh -NoProfile -File scripts/test_setup.ps1`); front 4 expands the full Linux/Windows unit matrix.
  - CI concurrency to cancel superseded PR runs, per-job `timeout-minutes`, and reuse of `mvn-retry.sh` and UI status test.
- Existing `permissions: contents: read` remains; security workflows get their own explicit permissions.

### 3.4 Non-root and read-only containers

- Runtime images create uid/gid `10001` (`ragv2`), own writable app/data directories, and switch `USER 10001:10001`:
  - `gateway-java`: create `/app` and `/data` owned by 10001:10001; runtime jar readable; `USER 10001:10001`.
  - `ai-python`: create user 10001; chown `/app`; replace runtime `uv run ...` command with direct `/app/.venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8001` (front 4 later adds `--no-access-log`); set `PYTHONDONTWRITEBYTECODE=1`, `PYTHONUNBUFFERED=1`, and `PYTHONPATH=/app` (direct venv entrypoint must resolve the `app` package); `USER 10001:10001`. This removes runtime uv cache writes and avoids `.pyc` writes on a read-only rootfs.
  - `engine-rust`: runtime apt installs `ca-certificates curl tar` (tar also supports backup/restore helper containers); create user 10001, own `/data` and `/app`; `USER 10001:10001`.
- `compose.yaml` services `ai-python`, `engine-rust`, `gateway-java` add:
  - `read_only: true`
  - `tmpfs: ["/tmp:rw,noexec,nosuid,size=128m"]` (engine-rust may use 32m; standardize 128m for simplicity)
  - `cap_drop: ["ALL"]`
  - existing `security_opt: no-new-privileges:true` stays.
- `compose.ollama.yaml`: `ollama` service adds `read_only: true`, `cap_drop: ["ALL"]`, and tmpfs `/tmp:rw,noexec,nosuid,size=256m` (models remain in `ollama_data`). One-shot `ollama-pull` adds `read_only: true`, `cap_drop: ["ALL"]`, tmpfs `/tmp` and ephemeral `/root/.ollama` so the CLI cannot write outside tmpfs; the model is downloaded by the server into `ollama_data` over HTTP. CI `ollama-smoke` is the validation gate.
- **Existing volume migration:** volumes created by images ≤0.2.0 are root-owned. Document a one-time ownership fix in `docs/USAGE.md` before first start of hardened images, without automatic volume deletion:
  ```
  docker compose run --rm --no-deps --user 0 --cap-add CHOWN --entrypoint sh gateway-java -c 'chown -R 10001:10001 /data'
  docker compose run --rm --no-deps --user 0 --cap-add CHOWN --entrypoint sh engine-rust -c 'chown -R 10001:10001 /data'
  ```
  Services drop all capabilities (`cap_drop: ALL`), so the one-time helper must explicitly add back only `CAP_CHOWN` with `--cap-add CHOWN` (include `-f compose.ollama.yaml` only if using overlay; no `down -v`).
- CI smoke asserts containers run as uid 10001 for the three app services and `HostConfig.ReadonlyRootfs=true`, while ingest/query still pass (proving `/data` writes and `/tmp` work). Ollama smoke covers the Ollama hardening.

### 3.5 SBOM, Trivy, Dependabot, CodeQL

- `release.yml`: add `sbom: true` and `provenance: mode=max` to `docker/build-push-action` so published images carry buildx SBOM/provenance attestations; keep existing tags/digests semantics and release matrix. Document how to inspect attestations with `docker buildx imagetools inspect` and that attestation manifests appear with unknown platform entries in registries.
- Add `.github/workflows/security.yml` (push, PR, weekly schedule, manual dispatch):
  - `contents: read`, `security-events: write` permissions.
  - Trivy filesystem vulnerability scan (`vuln` scanner, `HIGH,CRITICAL`, `ignore-unfixed`, fail on findings) producing SARIF uploaded via `github/codeql-action/upload-sarif`.
  - Trivy config scan (`misconfig` scanner, `HIGH,CRITICAL`) over Dockerfiles/Compose; fix all actionable findings (hardened containers above) and fail on unignored findings. Any accepted finding must be documented with a narrow `.trivyignore` entry and justification in the workflow/README, never blanket-ignore severities.
  - Generate a CycloneDX SBOM for the repository (`trivy fs --format cyclonedx --output ragv2-sbom.cdx.json .`) and upload as workflow artifact. Tests and lockfiles are included; `.env`/`.superpowers` are not committed.
- `.github/dependabot.yml`: weekly updates, grouped minor/patch where supported, for `github-actions` (`/`), `docker` in each service directory, `maven` (`/gateway-java`), `uv` (`/ai-python`; if `uv` ecosystem rejection occurs, use `pip` ecosystem with `uv.lock`/`pyproject.toml` verified), and `cargo` (`/engine-rust`). Limit open PRs (5 per ecosystem), assign no secrets.
- `.github/workflows/codeql.yml`: CodeQL for `python` and `javascript-typescript` (build mode none) and `java-kotlin` (manual build: setup Java 21, `mvn -B -DskipTests package` in `gateway-java` using Maven; retry wrapper optional). Rust is not supported by CodeQL and is covered by Trivy/Dependabot. Trigger on push/PR and weekly schedule; permissions `security-events: write`, `contents: read`.
- Docs: `docs/USAGE.md` security/upgrade notes; README keeps short pointers, no verbose scanning instructions.

## 4. Front 3A — Tenancy, multi-key RBAC, per-key rate limits, migrations

### 4.1 Persistence migrations with Flyway

- Add `org.flywaydb:flyway-core` only to `gateway-java/pom.xml` (BOM-managed 11.7.2; H2 support is bundled in flyway-core itself — verified: there is no `flyway-database-h2` artifact in Maven Central at any version, and the 11.7.2 core jar contains `org.flywaydb.core.internal.database.h2.*`; verify resolution in migration test); remove `src/main/resources/schema.sql`; disable Spring SQL init (`spring.sql.init.mode: never`) and enable Flyway with `baseline-on-migrate: true` (existing 0.2.0 H2 databases have no Flyway history and must migrate without data loss). Migrations live in `db/migration/`.
- `V1__baseline.sql` recreates the 0.2.0 `documents` table (`CREATE TABLE IF NOT EXISTS documents (...)` exactly as `schema.sql`). Fresh databases run V1 then V2; existing databases get a baseline at version 1 and run V2+.
- `V2__tenancy.sql` creates `documents_v2` with `tenant_id VARCHAR(64) NOT NULL DEFAULT 'default'`, `doc_id VARCHAR(64) NOT NULL`, existing columns, `PRIMARY KEY (tenant_id, doc_id)`, copies all rows with `tenant_id='default'`, drops old `documents`, renames `documents_v2` to `documents`, and adds index `ix_documents_tenant_created (tenant_id, created_at DESC)`. A migration test seeds a legacy H2 file with V1 DDL + one row and verifies migration retains the row under the default tenant and allows the same `doc_id` in another tenant.
- Remove `schema.sql` references; tests use Flyway on in-memory/file H2 (`DB_CLOSE_DELAY=-1`).

### 4.2 Multi-key configuration and identity

- New Spring properties `rag.api-keys.json` (`RAG_API_KEYS`) and `rag.api-keys.file-path` (`RAG_API_KEYS_FILE`), exposed through `ApiKeysProperties`. Setting both is a startup error. File is UTF-8 JSON with the same shape as the env value.
- `RAG_API_KEYS` JSON is an array of objects with exactly `name`, `key`, `tenant`, `roles`:
  - `name`: `^[a-z0-9][a-z0-9._-]{0,31}$`, unique across entries and legacy names.
  - `key`: same validation as legacy keys (32–256 chars, no whitespace/control), unique against all legacy and configured keys.
  - `tenant`: `^[a-z0-9][a-z0-9._-]{0,31}$`.
  - `roles`: non-empty list from `admin`, `ingest`, `query`, `read`.
  - Allowed entries: 1–256. Unknown/missing fields, duplicate names/keys/tenants-per-key or malformed JSON fail startup with a message that never includes key material.
- Legacy `RAG_API_KEY` → identity `legacy` with tenant `default`, roles `[admin]`; `RAG_API_KEY_PREVIOUS` → identity `legacy-previous`, tenant `default`, roles `[admin]`. Existing rotation behavior is preserved. Legacy keys stay supported indefinitely for single-tenant deployments.
- `ApiKeyRegistry` hashes valid keys with SHA-256 and authenticates in constant time over all entries. It retains only hashes and non-secret metadata after construction (no raw key strings), redacts keys from `toString()`, and `RAG_API_KEYS_FILE` is documented to require mode `600`/restricted permissions. `AuthFilter` sets request attributes: existing `rag.clientKey` (hex hash), `rag.authenticated`, plus `rag.identity` (`ApiKeyIdentity`), `rag.tenant`, and key name.
- **Auth-required semantics:** keep existing rules, extended to configured keys: `off` disables auth; `api_key` requires a valid key; `auto` with local exposure requires a key if any legacy/multi key is configured, otherwise open-local; `auto` with public exposure requires keys and fails startup if none. `SecurityProperties` retains normalization/allowedHosts/`off` warning and the legacy `hasAnyKey()` helper, but its compact constructor no longer throws for missing keys; it exposes `isAuthRequired(boolean anyApiKeyConfigured)` (old no-arg `isAuthRequired()` is removed and callers/tests updated). `SecurityStartupValidator` sees both legacy and multi-key registries and throws the exact legacy messages when no legacy and no configured keys exist (`RAG_API_KEY is required when RAG_AUTH_MODE=api_key.` / `RAG_API_KEY is required when RAG_EXPOSURE=public. Set RAG_EXPOSURE=local only for loopback-only development.`), so multi-key-only public deployments become valid. `ApiKeyRegistry.hasAnyKey()` returns true when legacy or configured keys exist. Existing `SecurityPropertiesTest` runner-only cases are rewritten to run the validator with the registry while preserving their assertions. Open-local/unauthenticated requests map to an internal identity with tenant `default`, all permissions, `authenticated=false`, name `local` — preserving demo/UI and legacy tests.
- Legacy `/api/*` endpoints enforce the same identity/tenant/role rules; in single-key/default/open-local deployments they behave exactly as before.
- Errors: invalid/missing key remains `401 unauthorized` (with existing auth-failure rate limit by client IP). Valid key lacking permission returns `403` RFC 9457 ProblemDetails with code `forbidden` and detail `API key lacks required permission '<permission>'.` (detail includes lowercase permission name).

### 4.3 Roles and authorization policy

Effective permissions:

| Role | Grants |
| --- | --- |
| `admin` | all (`read`, `ingest`, `query`, `delete`) |
| `ingest` | `ingest`, `read` |
| `query` | `query`, `read` |
| `read` | `read` |

Endpoint mapping (`AuthorizationPolicy`, evaluated in `AuthFilter` **only for protected `/api`/`/v1` paths after public-path exemption and after authentication**; public paths remain `/healthz`, `/api/health`, `/v1/health`, `/v1/openapi.yaml`; non-API static UI `/` never passes through policy; open-local protected paths attach the local anonymous identity before policy):

- `POST /v1/ingest`, `POST /v1/ingest/jobs`, legacy `POST /api/documents` → `ingest`.
- `POST /v1/query`, legacy `POST /api/query`, future `POST /v1/embeddings`, `POST /v1/chat/completions` → `query`.
- `GET /v1/documents`, `GET /v1/documents/{id}`, legacy `GET /api/documents`, future `GET /v1/ingest/jobs/{id}`, future `GET /v1/models` → `read`.
- `DELETE /v1/documents/{id}`, legacy `DELETE /api/documents/{id}` → `delete` (admin only).
- Any other non-public path under `/api` or `/v1` → `admin` (deny-by-default for future endpoints).
- `/metrics` is not under `/api`/`/v1`; front 4 owns its optional token.

### 4.4 Tenant isolation across services

- External `doc_id` remains unchanged in all public APIs; identity's `tenant` is the isolation boundary.
- H2 repository methods become tenant-aware: `insertProcessing(tenantId, ...)`, `updateReady(tenantId, ...)`, `markReady(tenantId, ...)`, `markFailed(tenantId, ...)`, `findById(tenantId, docId)`, `findAll(tenantId)`, `deleteById(tenantId, docId)`, `count(tenantId)`, plus `countAll()` for aggregate health. `RagOrchestrator` methods take `tenantId` (add String first parameter; keep default-tenant overloads delegating to `"default"` for existing unit-test compatibility, never called by controllers); document locks hash `(tenantId, docId)`; `EngineRustClient` sends tenant to Rust. Controllers build `RequestIdentity` from `HttpServletRequest` and pass `identity.tenant()`.
- Rust engine becomes tenant-aware:
  - `StoredChunk` adds `#[serde(default = "default_tenant")] tenant_id`; old snapshots load chunks as `default`.
  - `IndexRequest`, `SearchRequest` add `#[serde(default = "default_tenant")] tenant_id: String`; delete route accepts query parameter `tenant_id` (optional, default `default`). Validate tenant pattern; invalid → 400.
  - `upsert_document(tenant_id, doc_id, ...)` replaces only that tenant's document; `delete_document(tenant_id, doc_id)` removes only that tenant's chunks; search always filters candidates by tenant and `doc_ids`. Same external `doc_id` is allowed in different tenants.
  - BM25 statistics (`doc_freqs`, `avg_doc_len`, corpus chunk count) become per-tenant so one tenant's documents cannot alter another tenant's lexical scores or leak term statistics. Embedding dimension remains global (one deployment-wide embedding model; cross-tenant different dimension still returns 409).
  - `SearchHit` remains unchanged; tenant is not exposed in results.
- `/v1/health` and `/api/health` document/chunk counts stay deployment-wide aggregates for backward compatibility; docs state this explicitly (no document names/content/tenant identifiers are exposed). All document CRUD, query, jobs, idempotency keys, and future OpenAI calls are tenant-scoped.
- Rate limiting: authenticated requests use `key:<identity.name>` for `QUERY`/`INGEST` buckets; failed auth remains per client IP; open-local/unauthenticated requests keep per-IP buckets. New categories include `POST /v1/ingest/jobs` (INGEST), `/v1/embeddings` and `/v1/chat/completions` (QUERY). Limits remain in-memory per gateway instance (documented).

### 4.5 Docs/config

- `compose.yaml` gateway environment adds `RAG_API_KEYS` and `RAG_API_KEYS_FILE` pass-through (empty defaults); nothing new is passed to `ai-python` or Ollama. `.env.example` documents JSON example using single quotes, the file alternative, roles, tenant semantics, legacy key mapping, aggregate health note, and no secrets in commits. `docs/USAGE.md` auth section and OpenAPI description updated. Setup scripts preserve these keys as unrelated lines.

## 5. Front 3B — Search and document API improvements

### 5.1 Document metadata

- Ingestion accepts optional flat string metadata on `/v1/ingest`:
  - JSON field `metadata`: JSON object with ≤32 entries; keys `^[A-Za-z0-9._-]{1,64}$`; values are strings ≤256 chars without ISO control characters; serialized compact JSON ≤4096 UTF-8 bytes.
  - Multipart optional form field `metadata`: a JSON object string validated by the same rules; existing unknown-field rejection allows `file`, `doc_id`, `metadata` only.
  - Omitted or JSON `null` metadata means `{}`. Replacing a document replaces metadata with the new request's metadata.
- Flyway `V3__document_metadata.sql`: `ALTER TABLE documents ADD COLUMN metadata_json VARCHAR(4096) NOT NULL DEFAULT '{}'`. New `MetadataJson` utility owns compact JSON serialization/parsing; repository methods accept `metadataJson` strings and keep the 1-arg `DocumentRepository(JdbcClient)` constructor (internal static/default mapper); `Dtos.DocumentRecord` gains `Map<String,String> metadata` (keep an 8-arg constructor overload defaulting to empty map for existing tests); legacy `/api/documents` response gains the additive `metadata` field; V1 `Document` gains `metadata` (always an object, default `{}`). `RagOrchestrator.health()` uses `repository.countAll()` after tenant-scoping `count(tenantId)`; Rust `document_count()` counts distinct `(tenant_id, doc_id)` pairs so aggregate health stays correct.
- Engine Rust: `IndexRequest` gains `metadata: HashMap<String,String>` (`#[serde(default)]`), applied to every stored chunk for that document; `StoredChunk` persists metadata with serde default empty; `SearchRequest` gains `metadata_filters: Option<HashMap<String,String>>`. Search candidates must match every key/value filter (AND). Empty filter map/JSON null is equivalent to absent. Snapshot compatibility preserved. The 3A request-based `upsert_document(IndexRequest)`/`search(&SearchRequest)` signatures do not change; only model fields with defaults are added.
- Gateway: `Dtos.IndexRequest` carries metadata (`@JsonProperty("metadata")`); `Dtos.SearchRequest` carries `@JsonProperty("metadata_filters")`; V1 `QueryRequest` accepts `metadata_filters` with the same key/value/count limits and the same ≤4096-byte compact JSON limit as ingest metadata (all optional fields treat JSON `null` as absent). Legacy `/api/query` keeps its base-field defaults: valid-typed advanced fields (`metadata_filters`, weights, `rerank`, `rerank_lambda`) are accepted by Jackson and stripped/ignored; malformed advanced field types fail request-body binding with 400 `validation_error` detail `Malformed request body.` Orchestrator forwards metadata on ingest and filters on query. Docs/OpenAPI updated.

### 5.2 Weighted hybrid RRF

- Optional query fields on `/v1/query` (and internal `SearchRequest`): `@JsonProperty` `vector_weight`, `bm25_weight`. Both default to `1.0`; JSON `null` is treated as absent. Validation: JSON numbers (not strings/bools), finite, range `[0.0, 100.0]`, sum > 0; invalid → 400 validation_error. Legacy `/api/query` keeps defaults.
- Rust hybrid fusion uses weighted RRF: for each candidate, `vector_weight / (60 + vector_rank)` when vector-ranked plus `bm25_weight / (60 + bm25_rank)` when BM25-ranked. Defaults 1.0/1.0 reproduce existing scores and rankings exactly (existing score-stable ordering is preserved when rerank is off). Weights are ignored in `vector`/`bm25` modes. Rust direct calls validate finite/nonnegative/sum>0 and return 400 on invalid input.

### 5.3 MMR reranking

- Optional `/v1/query` fields: `rerank` (`@JsonProperty("rerank")`): `"none"` (default) or `"mmr"`; `rerank_lambda` (`@JsonProperty("rerank_lambda")`): number in `[0.0, 1.0]`, default `0.7`, valid only with `rerank=mmr` (otherwise 400 `rerank_lambda requires rerank=mmr`). JSON `null` for either field is treated as absent. `rerank=mmr` requires `mode` `hybrid` or `vector`; with `bm25` return 400 `rerank=mmr requires vector or hybrid mode`. Legacy `/api/query` unsupported fields remain ignored/default. Rust enum variant is named `Off` with `#[serde(rename = "none")]` (plus `Mmr` renamed `"mmr"`) to avoid shadowing `Option::None`; `SearchRequest.rerank` is `Option<RerankMode>` with `#[serde(default)]` so missing **and JSON `null`** both mean `None` = rerank off (legacy `/api/query`, OpenAI chat, and default gateway requests serialize `rerank:null` safely).
- Rust algorithm (in `HybridIndex::search`):
  1. Score all candidates as today (with tenant/metadata/weights). With rerank off, keep the existing stable score-only ordering (no tie-break change; defaults reproduce rankings/scores exactly). For MMR, sort the candidate pool by score desc, then `chunk_id` asc for deterministic ties.
  2. Take candidate pool of size `min(50, max(k, k * 4))` where `k = top_k.clamp(1, 50)`.
  3. Normalize relevance over the pool: `(score - min)/(max - min)`; if `max == min`, every relevance is `1.0`.
  4. Select the highest-relevance candidate first.
  5. Repeatedly choose the remaining candidate maximizing `lambda * relevance - (1 - lambda) * max_cosine_to_selected`, where cosine similarity uses stored vectors/norms and is clamped to `[0.0, 1.0]`; zero-norm vectors yield `0.0`. Tie-break by earlier pool rank.
  6. Return the selected top `k` hits in selection order with their original scores/vector/bm25 fields.
- Gateway validates fields, passes to Rust; OpenAPI documents MMR as diversity reranking (no extra model weights).
- Explicitly deferred: external cross-encoder reranker service. MMR was chosen because it is deterministic, offline, requires no new dependencies/models, and fits the image-generic/local-first constraint.

### 5.4 Document pagination

- Preserve `GET /v1/documents` body as a bare JSON array. Add optional query params:
  - `limit`: integer `1..200`; absent means current unbounded list behavior.
  - `cursor`: opaque string ≤512 chars, valid only with `limit`; `cursor` without `limit` → 400.
- Always return `X-Total-Count` (tenant-scoped document count). When `limit` is present and more rows exist, return `Link: </v1/documents?limit=<limit>&cursor=<next_cursor>>; rel="next"`. Cursor format: unpadded base64url of `v1|<Instant.toString()>|<doc_id>`; decode/validate prefix/instant/doc_id pattern with instant years bounded to `0000`–`9999`; malformed/out-of-range cursors → 400 `validation_error` detail `Invalid pagination cursor.` Cursors are opaque values, not authorization: a syntactically valid cursor produced for another tenant is accepted, but the keyset query and total count remain tenant-scoped and leak nothing; no existence lookup is performed (an existence check would break continuation after a document is deleted between pages).
- Tenant-scoped ordering `created_at DESC, doc_id DESC` (add tie-breaker); keyset query uses `created_at < :createdAt OR (created_at = :createdAt AND doc_id < :docId)`; repository fetches `limit + 1` to detect `hasMore`. Legacy `/api/documents` remains a full list for the UI.

## 6. Front 3C — Asynchronous ingest jobs and idempotency

### 6.1 Data model and queue

- Flyway `V4__ingest_jobs.sql` creates `ingest_jobs`:
  - `job_id VARCHAR(36) PRIMARY KEY`
  - `tenant_id VARCHAR(64) NOT NULL`
  - `idempotency_key VARCHAR(128)` (nullable), `request_hash VARCHAR(64) NOT NULL`
  - `doc_id VARCHAR(64) NOT NULL`, `filename VARCHAR(255) NOT NULL`, `content_type VARCHAR(128)`, `size_bytes BIGINT NOT NULL`, `metadata_json VARCHAR(4096) NOT NULL DEFAULT '{}'`
  - `payload BLOB` (non-null while queued/running; set NULL on terminal state)
  - `status VARCHAR(16) NOT NULL` (`QUEUED|RUNNING|SUCCEEDED|FAILED`), `stage VARCHAR(16)` (`PARSE|CHUNK|EMBED|INDEX`), `chunk_count INT`, `created BOOLEAN`, `error_code VARCHAR(64)`, `error_message TEXT`
  - timestamps `created_at`, `updated_at`, `started_at`, `finished_at` (`TIMESTAMP WITH TIME ZONE`)
  - unique constraint `(tenant_id, idempotency_key)` and index `(tenant_id, created_at DESC)`.
- Queue is DB-backed (H2 table) to survive process restarts without a separate broker. Single gateway instance assumption is explicit (H2 file DB already enforces this architecture).
- New `JobProperties` (`rag.jobs.*`): `workers` (`RAG_ASYNC_INGEST_WORKERS`, default 1, range 1–8), `queueCapacity` (`RAG_ASYNC_INGEST_QUEUE_CAPACITY`, default 16, range 1–1000), `retentionHours` (`RAG_JOB_RETENTION_HOURS`, default 168, min 1), `cleanupIntervalMs` (`RAG_JOB_CLEANUP_INTERVAL_MS`, default 3600000). Validation fails startup on out-of-range values.
- `IngestJobService` owns a `ReentrantLock`/`Condition` queue signal and a bounded pool of worker threads named `ingest-job-worker-N`. Submission checks `countQueued() < queueCapacity` (only QUEUED counts); if full returns 503 ProblemDetails `service_unavailable` with `Retry-After: 5` and does not insert a row. Workers wait for QUEUED work, acquire a shared ingest permit first, then claim the oldest QUEUED job under the queue lock (conditional mark RUNNING, set started_at) and process via `RagOrchestrator`; if no job is found after acquiring, release the permit and continue. Jobs never sit RUNNING while waiting for a permit, so `queueCapacity` remains an effective bound.
- `IngestConcurrencyGuard` becomes a fair semaphore: existing `tryAcquire()`/`release()` preserve sync ingest's 503-when-busy behavior; add blocking interruptible `acquire()` for async workers. Total sync + async ingests never exceed `RAG_MAX_CONCURRENT_INGESTS`. Workers wait for permits without failing jobs; sync path keeps returning 503 immediately. Fairness applies to waiting `acquire()` workers; non-fair `tryAcquire()` may let sync requests barge ahead, which can delay but not break async work. `@EnableScheduling` is placed on `GatewayApplication`.
- Workers set MDC `request_id = job_id` while processing a job (cleared in finally) so async logs correlate with the job; no secret/payload is logged.
- `RagOrchestrator` gains `IngestStageListener` (`onStage(String stage)` called with lowercase `parse`, `chunk`, `embed`, `index` before each upstream operation; existing overloads use a no-op listener). Worker updates `stage`/`updated_at` (errors in listener updates are logged and do not fail the job).
- Worker terminal transitions clear `payload`, set `updated_at`/`finished_at`, and set success fields (`chunk_count`, `created`) or error fields. Error mapping: validation → `validation_error`; payload too large → `payload_too_large`; upstream → `service_unavailable` for 429/503, `conflict` for 409, `upstream_unavailable` otherwise with sanitized/truncated (1000 chars) detail; unexpected → `internal_error` with generic message `Ingest failed.` logged with job/request context only.
- Startup recovery: on service startup, RUNNING rows become FAILED with code `interrupted`, message `Ingest job was interrupted by a service restart; resubmit the document.`, payload cleared; QUEUED rows remain and workers resume them. Graceful shutdown wakes/stops workers (threads interruptible; `@PreDestroy` waits up to 30s). In-flight work interrupted by shutdown may remain RUNNING and is marked interrupted on next startup.
- Retention: scheduled cleanup deletes terminal jobs (SUCCEEDED/FAILED) whose `finished_at < now - retentionHours`, including idempotency keys; cleanup method is directly testable. No payload rows remain after terminal transition.

### 6.2 API contracts

- `POST /v1/ingest/jobs` (JSON or multipart, same validation and limits as `/v1/ingest`, including metadata):
  - Permission `ingest`; JSON body limit filter treats `/v1/ingest/jobs` as an ingest JSON endpoint (21 MiB); multipart max 25 MiB, file/text max 20 MiB, supported extensions and magic-byte checks synchronous before enqueueing.
  - Optional header `Idempotency-Key`: `^[A-Za-z0-9._-]{1,128}$`; invalid → 400. Scope `(tenant, key)`. Request hash is SHA-256 over canonical fields: requested doc_id or empty marker, filename, content_type, metadata (entries sorted by key, length-prefixed), and payload bytes (length-prefixed). Auto-generated doc_ids are not part of the hash; replay returns the original job/doc_id.
  - New job → `202 Accepted`, `Location: /v1/ingest/jobs/{job_id}`, body `IngestJobResponse` (status `queued`).
  - Same key + same hash → `200 OK`, header `Idempotent-Replayed: true`, `Location`, body is the current stored job state. Same key + different hash → `409` ProblemDetails `idempotency_conflict` (`Idempotency-Key was already used with a different request.`). Concurrent identical submissions rely on the unique DB constraint: catch duplicate key, re-read, apply same replay/conflict rules.
  - Queue full → `503` with `Retry-After: 5`.
- `GET /v1/ingest/jobs/{job_id}`: permission `read`; malformed job_id (not canonical UUID 36 chars) → 400 validation_error; unknown or other tenant's job → 404 `not_found`; returns same `IngestJobResponse`.
- `IngestJobResponse` JSON (snake_case):
  ```json
  {
    "job_id": "uuid",
    "status": "queued|running|succeeded|failed",
    "stage": null,
    "doc_id": "external-or-generated-id",
    "filename": "notes.md",
    "created": null,
    "chunks": null,
    "error": null,
    "created_at": "ISO-8601",
    "updated_at": "ISO-8601"
  }
  ```
  `stage` is lowercase `parse|chunk|embed|index` while running or null; `created`/`chunks` populated only on success; `error` is `{"code":"...","message":"..."}` only on failure. Timestamps serialized as ISO-8601 instants.
- Synchronous `POST /v1/ingest` is unchanged (201/200, shared concurrency guard) and still supported.
- AuthorizationPolicy and RateLimit mappings add the job paths; OpenAPI documents both endpoints, Idempotency-Key, Location, 202/200/409/503, response schema, retention and recovery. `.env.example`, Compose gateway env pass-through, and USAGE examples updated.

## 7. Front 3D — OpenAI compatibility, CORS, streaming

### 7.1 Configurable CORS

- New `rag.cors.allowed-origins` (`RAG_CORS_ALLOWED_ORIGINS`, comma-separated, default empty) and `rag.cors.max-age-seconds` (`RAG_CORS_MAX_AGE_SECONDS`, default 600, integer 0–86400; explicit `0` is valid and disables preflight cache; values outside range fail startup; no silent default for invalid bound values). Empty preserves current behavior: no CORS headers. Origins must be exact `http`/`https` origins (`scheme://host[:port]`, bracketed IPv6 literals supported, no path/query/fragment/userinfo; no `*`; empty list items rejected); invalid values fail startup. Stored normalized lowercase. Compose passes `${RAG_CORS_MAX_AGE_SECONDS:-600}` and `${RAG_STREAM_TIMEOUT_MS:-180000}` defaults so unset/empty env values never break primitive binding.
- When non-empty, register a gateway `RagCorsFilter` (OncePerRequestFilter using Spring `UrlBasedCorsConfigurationSource` + custom `DefaultCorsProcessor` rejection) at order `HIGHEST_PRECEDENCE + 5` (after RequestContextFilter, before JsonBodyLimitFilter at +10, LocalExposureGuardFilter at +20, and AuthFilter at +30) so CORS headers wrap all actual responses including 401/403/413/429 filter errors:
  - allowed origins = configured set; methods GET, POST, DELETE, OPTIONS; allowed headers `Authorization`, `X-API-Key`, `Content-Type`, `Idempotency-Key`, `X-Request-Id`; exposed headers `X-Request-Id`, `Retry-After`, `Idempotent-Replayed`, `Location`, `X-Total-Count`, `Link`; allowCredentials false; maxAge configured.
  - Preflight OPTIONS from allowed origins is answered before body-limit/local-guard/auth filters (no 401/413). Actual responses from all inner filters/handlers carry CORS headers for allowed origins.
  - CORS rejection (disallowed origin/method/header, both preflight and actual) is written by the custom processor through `ProblemDetails.write` as 403 ProblemDetails `forbidden_origin` detail `Origin is not allowed.` (OpenAI error envelope on OpenAI paths) without CORS headers, never Spring's bare text 403. Empty config registers no filter and sends no CORS headers.
- `LocalExposureGuardFilter` (local exposure Host/Origin guard) must allow an `Origin` header when it matches the configured CORS allowlist in addition to same-origin; otherwise behavior unchanged. Existing 2-arg constructor `(SecurityProperties, ObjectMapper)` remains as a compatibility constructor using an empty allowlist; Spring uses the 3-arg constructor with `CorsProperties`.
- Gateway only env pass-through (`RAG_CORS_ALLOWED_ORIGINS`, `RAG_CORS_MAX_AGE_SECONDS`); docs/OpenAPI description no longer claims "No CORS headers are sent" unconditionally.

### 7.2 OpenAI error envelope and shared validation

- Paths `/v1/embeddings`, `/v1/chat/completions`, and `/v1/models` (exact or `/v1/models/...`) use OpenAI-style error bodies for all error statuses, including filter errors (and CORS rejections on these paths):
  `{"error":{"message":"<detail>","type":"<type>","param":null,"code":"<problem-code>"}}`,
  `Content-Type: application/json`. `type`: `rate_limit_error` for 429; `server_error` for 5xx; `invalid_request_error` otherwise. `ProblemDetails` centralizes this selection by request path; existing RFC 9457 behavior for other paths is unchanged. Response headers (`X-Request-Id`, existing security headers, CORS when configured) remain.

### 7.3 `POST /v1/embeddings`

- Permission `query`. Request fields: `model` optional string ≤128; `input` required string or non-empty array of non-empty strings (≤256 items; existing 64 KiB JSON body limit applies); `encoding_format` optional `"float"` only (non-string → 400 field type error; other string → 400 validation_error `encoding_format '<safe>' is not supported; use 'float'.` where `<safe>` strips ISO control chars and truncates to 32 chars); `dimensions` must be absent or null (non-null → 400 `dimensions is not supported by this embedding model.`); `user` optional string ≤256 ignored; unknown fields rejected with validation_error. Empty/blank input/items rejected.
- Delegates to `AiPythonClient.embed(texts)`; response:
  ```json
  {"object":"list","data":[{"object":"embedding","index":0,"embedding":[...]}],"model":"<resolved model>","usage":{"prompt_tokens":N,"total_tokens":N}}
  ```
  `data` preserves input order/index. `model` comes from ai-python's resolved model; request `model` is accepted/ignored for compatibility. `usage` is included only when ai-python reports it (non-null) and omitted otherwise.
- `ai-python` `EmbedResult`/`EmbedResponse` gain optional `usage: {prompt_tokens,total_tokens}`: sum upstream OpenAI `usage` integers across batches; map Ollama `prompt_eval_count` sums to prompt/total tokens; demo and missing/malformed usage yield null (never fail an embedding request because usage is absent). Gateway `Dtos.EmbedResponse` reads optional usage. Existing embed behavior/tests preserved.

### 7.4 `POST /v1/chat/completions`

- Permission `query`. Request subset:
  - Required `messages`: array of 1–32 `{role, content}` objects with only those fields; `role` in `system|user|assistant`; `content` string ≤32000 chars; at least one non-blank user message; last user message content is the RAG question (earlier messages are ignored; no chat memory) and must satisfy `maxQueryChars`. Content arrays/multimodal/tool roles/missing fields/unknown message fields → 400 validation_error.
  - Optional `model` string 1–128 chars; `stream` boolean default false; `stream_options` object accepted/ignored (non-object 400); `temperature`, `top_p`, `presence_penalty`, `frequency_penalty` finite numbers; `max_tokens`/`max_completion_tokens` positive integers; `seed` integral JSON number fitting signed 64-bit (negative allowed); `stop` string ≤256 chars or non-empty array of 1–4 strings each ≤256 chars; `user` string ≤256; `n` absent or integer 1. JSON `null` for optional fields is treated as absent. These accepted parameters are validated for type but generation uses the engine's fixed RAG generation prompt/settings (documented). `tools`, `functions`, `response_format`, `logprobs`, `modalities`, `audio` → `Field '<name>' is not supported.`; other unknown fields → `Unknown field '<name>' is not allowed.`.
- Runs tenant-scoped RAG query: embed question, Rust search (`hybrid`, top_k 5, no filters/weights/MMR), generate over the tenant's documents. Empty knowledge base returns the existing fallback answer as assistant content.
- Non-stream response:
  ```json
  {"id":"chatcmpl-<uuid>","object":"chat.completion","created":<epoch-seconds>,"model":"<actual-or-requested-or-ragv2>",
   "choices":[{"index":0,"message":{"role":"assistant","content":"..."},"finish_reason":"stop"}],
   "usage":{"prompt_tokens":N,"completion_tokens":N,"total_tokens":N}}
  ```
  `usage` is included only when ai-python returns generation usage; model resolution: generated model if non-null, else request model if non-blank, else `ragv2`. `Dtos.QueryResponse` public shape stays unchanged; orchestrator adds an internal `QueryOutcome(Dtos.QueryResponse response, Map<String,Object> usage)` accessible via `queryWithUsage(tenantId, request)` while `query` delegates to it.
- Streaming (`stream: true`): `text/event-stream`, `X-Accel-Buffering: no`, OpenAI `chat.completion.chunk` SSE lines:
  - initial chunk with `delta:{"role":"assistant"}` and `finish_reason:null`;
  - one chunk per non-empty upstream delta with `delta:{"content":"..."}`;
  - final chunk with `delta:{}`, `finish_reason:"stop"`, plus `usage` when available;
  - `data: [DONE]`.
  - On upstream error after streaming started: write `data: {"error":{"message":"Upstream generation failed.","type":"server_error","code":"upstream_unavailable"}}\n\n` then `data: [DONE]\n\n`; log details without secrets. Before streaming, retrieval/validation errors return normal HTTP error status (OpenAI error body). All chunks use the same `id`/`created`/`model`; streaming `model` is the requested model when non-blank else `ragv2` (upstream model arrives only in the final internal done event; non-stream responses still resolve the actual generated model).

### 7.5 `GET /v1/models`

- Permission `read`. Returns OpenAI list object `{"object":"list","data":[...]}` with entry `{"id":"ragv2","object":"model","created":0,"owned_by":"hybrid-rag-engine-v2"}` plus best-effort entries for ai-python health `embedding_model`/`text_model` when non-blank and distinct (same shape). If ai-python is unreachable, still return 200 with at least `ragv2`. Deterministic ordering: `ragv2` first, then embedding model, then text model.

### 7.6 Streaming pipeline and `/v1/query` stream option

- **ai-python streaming generation:** `LlmClient.check_generate_ready()` raises `MissingApiKeyError` synchronously when cloud generation lacks a key (demo always ready). `LlmClient.generate_stream(question, chunks)` async iterator yields frozen `StreamEvent(kind, text, model, usage, status, message)` with kind `delta|done|error`:
  - demo: full `demo_generate` answer split into non-empty slices (32 chars each) as deltas, then done with `DEMO_TEXT_MODEL`/no usage;
  - cloud: POST `chat_url` with existing payload + `"stream": true` + `"stream_options": {"include_usage": true}` and Authorization/x-opencode headers (tests mock-assert the payload); parse SSE `data:` lines until `[DONE]`; `[DONE]` marks a complete stream (done event emitted only after it); EOF without `[DONE]` is treated as truncation and yields an `error` event with status 502 and message `"Chat completion streaming API ended unexpectedly."` and no done event; emit each non-empty `choices[0].delta.content` string as delta; `delta.content` missing or JSON `null` is skipped (common OpenAI-compatible providers send null deltas), non-null non-string content is malformed; allow `choices: []` chunks when `usage` is present (final usage chunk) and capture model/usage dicts when valid; update resolved model from chunk `model` only when it is a non-empty string (empty string or missing keeps the previous/configured model; non-string is malformed); malformed JSON/chunk shape or HTTP error/transport error produces an `error` event with sanitized message and status (503 transport, upstream status for HTTP, 502 malformed); never emit done after error. If provider omits usage, done usage stays null. `_post_json` non-stream path unchanged.
- **ai-python endpoint:** `POST /generate/stream` (same `GenerateRequest`) validates, calls `check_generate_ready()` and maps missing key to 503 JSON before streaming; returns `StreamingResponse` with `text/event-stream`, headers `Cache-Control: no-cache`, `X-Accel-Buffering: no`; yields `data: {"type":"delta","text":"..."}\n\n`, final `data: {"type":"done","model":"...","usage":...}\n\n`, or `data: {"type":"error","status":N,"message":"..."}\n\n` (compact JSON, ensure_ascii false). Validation of empty chunks remains Pydantic 422. Tests cover demo join equals non-stream answer, cloud SSE parsing/error sanitization/malformed/missing key, and endpoint streaming.
- **Gateway client:** `AiPythonClient.streamGenerate(String question, List<Dtos.GenerateChunk> chunks, StreamHandler handler)` where `StreamHandler` has `onDelta(String)` and `onDone(String model, Map<String,Object> usage)` (no checked exceptions); it sends `POST /generate/stream`, propagates `X-Request-Id`, consumes SSE lines until stream end, invokes callbacks; non-2xx responses in `exchange` mode read the body directly (capped read), extract `detail` JSON/plain text, and construct `UpstreamServiceException(status, "ai-python", detail)` directly (never call `translate(RestClientResponseException)` because `exchange` does not throw it); `type=error` event throws `UpstreamServiceException` after any emitted deltas; malformed upstream stream/EOF without done → 502. Handler I/O uses `StreamClientDisconnectedException` (unchecked wrapper for `IOException`): callback writes caught `IOException` are wrapped and propagated out without translation; controllers catch it before upstream/generic errors and stop silently (no error SSE event/FINISH chunk) as client disconnect. Existing non-stream methods unchanged.
- **Gateway `/v1/query` streaming:** V1 `QueryRequest` accepts optional boolean `stream` (default false). When false behavior/body unchanged. When true:
  - Retrieval (validation, embed, search, zero-hit detection) runs synchronously before starting the response so 4xx/5xx retrieve errors are normal ProblemDetails; validation still in `V1Validation`.
  - Response `ResponseEntity<StreamingResponseBody>` with `Content-Type: text/event-stream`, header `X-Accel-Buffering: no`, existing no-store/request-id headers. Events:
    - `event: sources\ndata: {"mode":"...","sources":[...]}\n\n` (V1 Source shape, may be empty)
    - `event: delta\ndata: {"text":"..."}\n\n` per generated chunk (zero hits emits the fallback answer as one delta)
    - `event: done\ndata: {"model":"...","mode":"...","usage":...}\n\n` (nulls allowed)
    - on generation error after start: `event: error\ndata: {"code":"upstream_unavailable","detail":"Upstream generation failed."}\n\n` and close.
  - Streaming lambda restores MDC `request_id` captured before returning and removes it in `finally`; async timeout configured (`spring.mvc.async.request-timeout: ${RAG_STREAM_TIMEOUT_MS:180000}`).
- Refactor `RagOrchestrator`: add `RetrievalResult` (`question`, `mode`, `hits`, `sources`, embed/search timings) and `retrieve(tenantId, request)` used by both sync `query` and streaming paths; `queryWithUsage`; generation helper for streamed chunks. Legacy `/api/query` remains synchronous and unchanged.
- OpenAPI documents `/v1/query` `stream` behavior, SSE events, `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`, OpenAI error envelope, and CORS config. Docs clearly state compatibility subset (no tools/multimodal, ignored conversation history, RAG semantics). Signed webhooks are explicitly deferred; existing ingest fields still reject callback/url fields.

## 8. Front 4 — Observability and operations

### 8.1 Prometheus `/metrics`

- **Gateway:**
  - Add `spring-boot-starter-actuator` and `micrometer-registry-prometheus`; expose only Prometheus at `/metrics` (`management.endpoints.web.base-path=/`, `exposure.include=prometheus`, `path-mapping.prometheus=metrics`, `endpoint.prometheus.enabled=${RAG_METRICS_ENABLED:true}`), common tag/service name. Content-type Prometheus text.
  - Optional `rag.metrics.token` (`RAG_METRICS_TOKEN`, default empty): when non-empty, `/metrics` requires `Authorization: Bearer <token>` (constant-time compare, 401 ProblemDetails `unauthorized` with `WWW-Authenticate` on failure); token format when non-empty is 16–256 chars without whitespace/control characters. **Fail-closed public exposure:** when metrics are enabled and `RAG_EXPOSURE` is not a loopback/local exposure, a non-empty token is required at startup (`MetricsStartupValidator` fails startup otherwise); local loopback exposure may leave the token empty (metrics open like health). `RAG_METRICS_ENABLED=false` makes `/metrics` 404 and does not require a token. Token never passed to ai-python/Ollama.
  - Custom `GatewayMetrics` using `MeterRegistry` (injects `ObjectProvider<IngestJobService>` to avoid circular dependency):
    - `rag_ingest_requests_total{outcome=success|failure}`
    - `rag_ingest_stage_seconds{stage=parse|chunk|embed|index|total}` timer
    - `rag_query_stage_seconds{stage=embed|search|generate}` timer
    - `rag_upstream_failures_total{service=ai-python|engine-rust}`
    - `rag_rate_limit_rejections_total{category=query|ingest|auth_failure}` — incremented **only inside `RateLimitService.tryConsume` when a request is denied (429)**, never for allowed 401 auth failures; single instrumentation point so no double count.
    - `rag_ingest_jobs_total{outcome=succeeded|failed}` counter
    - `rag_ingest_jobs_queued`, `rag_ingest_jobs_running` gauges (from `IngestJobService` counts)
    - HTTP server metrics via Micrometer `http_server_requests_seconds_*`; instrument handlers with route templates (Spring's `uri` tag), never raw document ids.
  - Stage timing pin: sync ingest always increments the request counter; `rag.ingest.stage` timers are recorded for each stage in `IngestTimings` (parse/chunk/embed/index) and `stage=total` from `timings.total`; failure/missing-timings records only `stage=total` from measured request duration. Sync query records embed/search/generate; streaming query records embed/search after retrieve and generate duration on stream completion/error. Async jobs record job outcome counter (no ingest stage timers).
  - Tests scrape `/metrics`: expected names/tags present (including every service metric/label referenced by `ops/monitoring/alerts.yml`), counters increase after ingest/query/job/rate-limit operations, token/disabled behavior, 401 without token, public+no-token startup failure, public+token passes, local+no-token passes, no doc id in label values.
- **ai-python:** add `prometheus-client` dependency (update `pyproject.toml` and `uv.lock`). `/metrics` returns Prometheus exposition with:
  - `rag_http_requests_total{method,route,status}` and `rag_http_request_duration_seconds{method,route}` histogram (buckets 0.005..10.0; route is fixed endpoint template from known paths `/parse`, `/embed`, `/generate`, `/generate/stream`, `/health`, `/metrics`, else `other`; status integer);
  - `rag_upstream_requests_total{operation,outcome=success|error}` and `rag_upstream_request_duration_seconds{operation}` for embed/generate/generate_stream/image-describe cloud/ollama calls; `rag_ollama_model_missing_total`; `rag_stream_requests_total`.
  - Pure ASGI middleware records metrics including streaming responses without buffering; `/metrics` is not counted recursively (or marked route `/metrics`; choose exclude to avoid self-noise; tests assert). Existing response behavior unchanged.
- **engine-rust:** hand-rolled `src/metrics.rs` Prometheus registry (atomics + mutex histograms, no new runtime metrics crates) and `/metrics` route:
  - `rag_http_requests_total{method,route,status}`, `rag_http_request_duration_seconds` histogram (implied `_bucket`, `_sum`, `_count`; buckets 0.005,0.01,0.025,0.05,0.1,0.25,0.5,1.0,2.5,5.0; route template from matched path `/health`, `/chunk`, `/index`, `/search`, `/documents/{doc_id}`, `/metrics`, else `unknown`; exclude `/metrics` from instrumentation);
  - `rag_search_requests_total{status}`, `rag_index_changes_total{operation=upsert|delete}`, `rag_chunk_requests_total`, gauges `rag_documents`, `rag_chunks`, `rag_embedding_dim` (0 when unset).
  - `AppState { index: SharedIndex, metrics: Arc<Metrics> }`; handlers use it; metrics layer logs/records responses; tests assert exposition, route normalization, counts, and no doc_id labels.
- Compose does not publish new ports; services expose existing internal ports. Docs explain scrape configs and optional gateway bearer token.

### 8.2 Request correlation and structured logs

- Correlation ID: canonical header `X-Request-Id` (accept incoming matching `^[A-Za-z0-9._-]{1,64}$`, otherwise generate UUID; always echo on responses). Gateway currently does this in `RequestContextFilter`; extend:
  - Gateway `AiPythonClient` and `EngineRustClient` add `X-Request-Id` from MDC `request_id` on all upstream calls when present (including streaming). `RequestContextFilter` logs a structured request-completion event (`method`, `path`, `status`, `duration_ms`, `request_id`) after chain completes; async streaming captures and restores MDC in the streaming executor.
  - ai-python request middleware accepts/generates `X-Request-Id`, stores in contextvar, adds response header, logs one structured completion record; streaming responses preserve header and completion log with captured id.
  - engine-rust middleware accepts/generates `X-Request-Id` (add `uuid` crate v4 to Cargo/lock), inserts into response headers and request extensions, logs structured completion record with request_id/method/path/status/duration_ms.
  - Async job workers set MDC `request_id = job_id` around processing; background health checks via virtual threads (`RagOrchestrator.health()`) do not propagate request_id — this known gap is documented rather than changing health fan-out.
- Structured JSON logs (stdout):
  - Gateway: configure Spring Boot built-in structured logging (`logging.structured.format.console: logstash`, or a formatter verified to emit top-level JSON fields) so each log line is JSON with timestamp, level, logger, message, and top-level `request_id` from MDC. Test using `OutputCaptureExtension` or Logback capture: issue a request with known `X-Request-Id`, parse output JSON line, assert `request_id`, level, message present. Existing manual log lines keep no secrets.
  - ai-python: new `app/logging_config.py` with `JsonFormatter` producing one-line JSON with `timestamp` (UTC ISO-8601), `level`, `service="ai-python"`, `logger`, `message`, optional `request_id` and request fields (`method`, `path`, `status`, `duration_ms`). Configure root logging handler to stdout JSON **and** make `uvicorn`/`uvicorn.error` loggers propagate to the JSON root handler while disabling access logs; runtime `ai-python/Dockerfile` CMD and `compose.benchmark.yaml` command also pass `--no-access-log` (so uvicorn's own `configure_logging()` cannot reintroduce plain access lines). Request middleware logs completion; unit tests format via logging handler capture, endpoint tests assert header/request_id context, and a subprocess uvicorn test launches the app on an ephemeral port with `--no-access-log` and asserts structured JSON stdout with no plain access line.
  - engine-rust: `tracing-subscriber` `json` feature enabled; `main.rs` initializes JSON formatting with env filter; request middleware emits structured `info!` event with fields request_id/method/path/status/duration_ms and a target; unit test uses a buffered JSON subscriber/writer and asserts JSON contains fields; middleware test asserts header propagation. Existing startup log becomes structured JSON.
- No secrets/API keys, auth headers, request bodies, or document text are logged. Path labels are route templates or paths without query strings; tests check keys are not present in captured logs.

### 8.3 Alerts and monitoring assets

- Add `ops/monitoring/prometheus.yml`: scrape jobs for `gateway-java:8080/metrics`, `ai-python:8001/metrics`, `engine-rust:8002/metrics` on the Compose network (comments for optional gateway bearer token using credentials file; never inline secrets).
- Add `ops/monitoring/alerts.yml` Prometheus rules using implemented metric names:
  - `RagServiceDown`: `up == 0` for 2m, critical.
  - `RagGatewayHigh5xxRate`: 5xx ratio from `http_server_requests_seconds_count` > 5% for 5m, warning.
  - `RagGatewayHighLatencyP95`: p95 `http_server_requests_seconds_bucket` > 2s for 10m, warning.
  - `RagIngestQueueBacklog`: `rag_ingest_jobs_queued > 10` for 10m, warning.
  - `RagIngestJobFailures`: `increase(rag_ingest_jobs_total{outcome="failed"}[15m]) > 3`, warning.
  - `RagUpstreamFailures`: `increase(rag_upstream_failures_total[5m]) > 5`, warning.
  All rules carry severity/summary/description labels; expressions match actual metrics exported in tests. Cross-check: gateway/Python/Rust metrics tests assert the metrics+labels referenced by alerts exist in real `/metrics` exposition (e.g. gateway `http_server_requests_seconds_count{bucket/status/uri}`, job gauges/counters, upstream failures), and `test_monitoring.py` whitelists only actually exported metrics plus Prometheus-added `up`.
- Add `docs/OPERATIONS.md` covering metrics endpoint/security, scraping, alert rules, structured log fields and request_id correlation, backup/restore, soak tests, and CI matrix. Link from README/USAGE. A lightweight `scripts/test_monitoring.py` asserts files exist, required alert names/metric references are present, and no inline secrets/tokens appear.

### 8.4 Automated backup and restore

- Add cross-platform scripts: `scripts/backup.sh`, `scripts/backup.ps1`, `scripts/restore.sh`, `scripts/restore.ps1`.
- **Backup CLI:** `backup.sh [--output DIR] [--project NAME] [--include-ollama] [--dry-run] [--yes]`; PowerShell equivalent `-Output`, `-Project`, `-IncludeOllama`, `-DryRun`, `-Yes`. Default output `./backups`. Non-interactive backup stops stateful services briefly, so confirm interactively unless `--yes`.
  - `--project`/`-Project` (or non-empty `COMPOSE_PROJECT_NAME`) is passed as `-p <name>` to Compose; otherwise Compose resolves the project from `.env`/directory. Discover the Compose project containers with `docker compose --project-directory <repo-root> [-p <name>] -f compose.yaml ps -q gateway-java` (and `engine-rust`); require both containers to exist. Derive project/volume names from container mounts/labels; for `--include-ollama`, find the Ollama container by Compose project/service labels (`docker ps -aq --filter label=com.docker.compose.project=<project> --filter label=com.docker.compose.service=ollama`) so custom project names and overlays work.
  - Backup dir `ragv2-backup-<UTC timestamp YYYYMMDD-HHMMSS>/` contains `gateway-data.tar.gz`, `rust-index-data.tar.gz`, optional `ollama-data.tar.gz`, and `manifest.json` (`format_version: 1`, `created_at`, `volumes` mapping, `files` with name/bytes/sha256, `include_ollama`, `services_running`).
  - Use the running gateway container's image as a helper (`docker run --rm --user 0 --entrypoint ... <image> ...`) with the named volume mounted (`/data` for gateway/rust, `/root/.ollama` for Ollama); busybox tar/chown are available in the alpine-based gateway image. No extra image pull; no Docker socket mount.
    - Bash script streams archives to stdout (`tar -C /data -czf - . > <host file>`) so host files are owned by the calling user, and restores from stdin (`docker run --rm -i ... sh -c '...; tar -C /data -xzf -; chown ...' < <host file>`), avoiding root-owned output and bind-mount output paths.
    - PowerShell script uses a bind-mounted backup directory (`-v <hostdir>:/backup`, read-write for backup/restore, read-only for validation) because binary stdin/stdout piping is awkward/fragile across PowerShell versions; helper writes/reads archives inside `/backup`, and host permissions are handled by Docker Desktop on Windows. Windows paths are converted to forward slashes for Docker. Both approaches mount the same volume names and validate checksums; Bash requires `python3` or `python` for manifest JSON (documented; PowerShell uses native JSON).
  - Record which of `gateway-java`/`engine-rust` (and `ollama` when included) were running; stop only running ones (`docker stop`); trap/finally restart them if the backup fails. Archive volumes with `tar -C /data -czf - .`; compute SHA-256 host-side; write manifest atomically; restart previously running containers and wait for health (`docker inspect` health status ready up to 120s). `--dry-run` prints actions without stopping/writing state.
  - No automatic deletion of volumes/backups; `.env` is never archived by default (docs explain config backup separately, never commit/print).
- **Restore CLI:** `restore.sh --from DIR [--project NAME] [--dry-run] [--yes]`; PowerShell equivalent `-From`, `-Project`, `-DryRun`, `-Yes`. Restore is destructive; requires `--yes` or interactive confirmation naming the backup directory.
  - Validate manifest `format_version: 1`, required gateway/rust archives exist, SHA-256 and byte sizes match, and archive integrity (`tar -tzf`) before stopping services. Any mismatch aborts before touching volumes. Unknown extra manifest files are ignored unless required.
  - **Volume target safety:** restore discovers the *current* project containers/volumes (same `--project`/`COMPOSE_PROJECT_NAME` rules as backup) and compares manifest `volumes` (gateway-data, rust-index-data, and ollama-data when included) against currently discovered names; any missing container, missing volume, or name mismatch (e.g., recreated/renamed project) aborts before stopping anything with a clear error. Restore never creates or targets volumes solely from manifest strings.
  - Stop running gateway/engine containers (record state); extract each archive into its currently discovered volume using the gateway image helper as root, clearing the volume content first (`rm -rf /data/* /data/.[!.]* /data/..?*`), extracting with tar, then `chown -R 10001:10001 /data`; restore ollama archive (root-owned) when present in manifest. Restart previously running containers and wait for health; on failure, attempt to restart previously running containers and exit non-zero with diagnostics. Volume deletion (`docker compose down -v`) is never invoked.
- **Tests:** `scripts/test_backup_restore.sh` and `scripts/test_backup_restore.ps1` with stub `docker` cover arg validation, `--project`/`COMPOSE_PROJECT_NAME` passthrough, dry-run, confirmation, project/volume discovery, archive/manifest creation, checksum mismatch abort before stop, current-vs-manifest volume mismatch abort, restore command order, restart-only-was-running, no volume deletion; plus a real Docker E2E step in CI smoke job: deploy demo stack, ingest doc A, run backup with `--yes`, ingest doc B, restore with `--yes`, verify doc B absent/doc A present/health ok and a BM25 query returns doc A from the restored Rust index. PowerShell script bind-mount paths use forward slashes (`C:/...:/backup`) and are exercised with stub docker on Ubuntu pwsh and Windows pwsh/PowerShell 5.1; real Docker E2E is Bash on Ubuntu as the reference validation (docs state PowerShell real-mount behavior is manually validated/stubbed only in CI).

### 8.5 Load and soak tests

- Preserve `scripts/load_test.py` and benchmarks docs. Add `scripts/soak_test.py` (Python stdlib only; runs with system python) that exercises only the published gateway:
  - Args: `--base-url` (default `http://localhost:8080`), `--api-key` or env `RAG_API_KEY`, `--duration` seconds >0 (default 30), `--concurrency` >0 (default 4), `--max-error-rate` 0..1 (default 0.01), `--max-p95-ms` >0 (default 2000), `--json-report PATH`, `--no-ingest` (query/health only).
  - Workers loop until deadline: `GET /v1/health` (expect 200 status ok), `POST /v1/query` BM25 no-match question (expect 200, no LLM), and every N cycles (`--ingest-every`, default 5) ingest unique JSON doc `soak-<runid>-<worker>-<n>` (expect 201/200), GET it (expect 200), DELETE it (expect 204) with best-effort cleanup; sleep small interval default 0.2s. Invalid/rate-limited responses count as errors (docs instruct raised rate limits for load runs).
  - Collect latencies/statuses; report total requests, cycles, RPS, p50/p95/p99, error rate, HTTP status counts; exit non-zero if error rate > threshold or p95 > threshold or no requests; write JSON report atomically if requested. Prints secrets never (API key header only).
- `scripts/test_soak.py` uses stdlib `ThreadingHTTPServer` fake gateway to test success path/report, threshold failure, HTTP errors/network errors, auth header presence (not printed), arg validation. Add to Python CI harness test command. Add `.github/workflows/nightly.yml` (`workflow_dispatch` + daily schedule) that starts dev Compose demo stack with high rate limits, runs `python scripts/soak_test.py --duration 15 --concurrency 4 --json-report soak-report.json`, uploads the report artifact, and cleans up `down -v`. Docs/OPERATIONS explain running longer locally.

### 8.6 Linux/Windows test matrix

- CI unit jobs run on both `ubuntu-latest` and `windows-latest`:
  - Python: `uv run --frozen pytest -v`, benchmark and soak harness tests.
  - Java: setup-java 21, run `sh ./mvn-retry.sh test` (Git Bash on Windows) with Maven cache.
  - Rust: dtolnay toolchain 1.85, rust-cache, `cargo test --locked`.
  - Setup/ops scripts: `scripts/test_setup.sh` and `scripts/test_backup_restore.sh` on Ubuntu (bash); `scripts/test_setup.ps1` and `scripts/test_backup_restore.ps1` on Ubuntu pwsh, Windows pwsh, **and** Windows PowerShell 5.1 (mandatory, preserving the 5.1 support claim). `scripts/test_mvn_retry.sh` on Ubuntu.
- Fix any cross-platform test assumptions uncovered (path separators, CRLF, shell-dependent temp dirs) while preserving assertions. Compose config, Docker smoke, Ollama smoke, backup/restore E2E, and nightly soak remain Ubuntu-only (Docker).
- Each job has a timeout; PR concurrency cancels obsolete runs; permissions remain least-privilege. Docs describe Windows support for unit tests and PowerShell scripts, and Linux Docker E2E.

## 9. Risks, trade-offs, and explicit deferrals

- **Queue durability/single instance:** H2-backed job queue supports restart recovery for a single gateway instance; H2 file mode is already single-instance. Horizontal scaling would need an external queue/DB (deferred).
- **Static API keys:** multi-key config is file/env based, not a user-management API/OIDC; keys rotate by editing config/redeploying. Secrets are never logged or sent to ai-python/Ollama.
- **Shared embedding dimension:** tenants share one deployment embedding model/dim; changing model still requires reset/re-ingest (front 2 deferred). Cross-tenant dimension conflict remains 409.
- **OpenAI compatibility subset:** no tools/function calling, multimodal chat, conversation memory, or base64 embeddings; unsupported fields return clear 400 errors. Signed webhooks deferred due SSRF/retry/secret complexity; OpenAI endpoints chosen as the integration surface.
- **MMR vs cross-encoder:** MMR is deterministic/offline and needs no weights; external cross-encoder reranking deferred. Streaming uses SSE and does not re-stream retrieval-run errors once HTTP headers are sent; pre-stream errors return normal HTTP error codes.
- **Observability scope:** request-id correlation + structured logs + Prometheus metrics + alert rules replace a full OpenTelemetry tracing deployment in this phase to keep all three images lightweight; OTLP tracing can be added later without changing the log/metric contracts.
- **Backup downtime:** backup/restore briefly stops gateway and engine to guarantee H2/index consistency; automated hot backup is deferred. Ollama model data is optional in backups due size.
- **CI resource cost:** Linux/Windows matrix and security scans add CI minutes; scheduled/nightly heavy tests stay off PR path, and Docker/Ollama E2E remains Ubuntu-only.

## 10. Validation strategy

- Per-plan TDD tasks run their focused suites and `git diff --check`; whole-branch/final validation runs full Python, Java, Rust, harness, Bash/PowerShell setup/backup/restore tests, JS UI test, Compose config checks, and Docker smoke (including hardened container, backup/restore E2E, Ollama smoke in CI). Release/tag/push are not part of implementation tasks.
- Cross-family review: every DeepSeek-authored task reviewed by Ember and every Ember-authored task reviewed by DeepSeek at max effort, per `AGENTS.md`; the final branch review covers both families.
