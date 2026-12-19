# Front 3A — Tenancy, Multi-key RBAC, Per-key Rate Limits Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Introduce Flyway-managed schema migrations, tenant isolation across gateway DB + Rust index, static multi-key tenants/roles, and per-key rate limiting while preserving legacy single-key and open-local behavior.

**Architecture:** Flyway migrations convert the existing H2 `documents` table to a composite `(tenant_id, doc_id)` key; the Rust index stores `tenant_id` per chunk with per-tenant BM25 statistics and a serde-default snapshot migration; a registry authenticates SHA-256-hashed configured keys and `AuthFilter` populates identity attributes enforced by an `AuthorizationPolicy`.

**Tech Stack:** Spring Boot 3.5 / Java 21, Flyway, H2, JdbcClient, Axum/Rust, MockMvc/Mockito.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (sections 4 and 10)

## Global Constraints

- Repo content/docs/UI in English; keep `/v1` + legacy `/api` synchronous responses/statuses unchanged except new permissions/errors for multi-key.
- Never log/return raw API keys or read the real `.env`; tests use properties/temp files.
- Gateway API keys (`RAG_API_KEY`, `RAG_API_KEY_PREVIOUS`, `RAG_API_KEYS`) stay gateway-only; never pass to `ai-python`/Ollama.
- Default single-key/open-local behavior must remain backwards compatible; local exposure/open mode maps to default-tenant admin.
- Follow TDD; run full Python/Java/Rust suites affected plus `git diff --check`; local commits only.
- Cross-model workflow: coordinator owns dispatch; implementers/reviewers must not dispatch subagents; every agent runs Muse Ember 1.1 or DeepSeek V4.1 Flash 1214 at max effort; DeepSeek-authored work reviewed by Ember and Ember-authored work by DeepSeek per `AGENTS.md`.

## Review Focus

- Existing 0.2.0 H2 database and Rust `index.json` snapshot must migrate without losing documents/chunks; same external `doc_id` in two tenants must coexist and never leak across tenants (including deletion, query filters, BM25 stats, jobs later).
- Valid key with insufficient role returns 403 (not 401) and does not count as auth failure; invalid key remains 401; open-local mode preserves legacy/UI/tests.
- Startup validation for public/api_key modes must consider both legacy and multi-key entries and reject duplicate keys/names without printing key material.
- Rate limit buckets for different keys must be independent, while auth failures remain per client IP.
- Tenant IDs and key JSON parsing must reject malformed values/unknown fields deterministically.

---

### Task 1: Flyway baseline and tenant-aware documents schema/repository

**Files:**
- Modify: `gateway-java/pom.xml` (add `org.flywaydb:flyway-core` only, BOM-managed 11.7.2 with H2 support bundled in core — verified during implementation: no `flyway-database-h2` artifact exists in Maven Central at any version, and the 11.7.2 core jar contains `org.flywaydb.core.internal.database.h2.*`; verify resolution in Task test)
- Delete: `gateway-java/src/main/resources/schema.sql`
- Create: `gateway-java/src/main/resources/db/migration/V1__baseline.sql`
- Create: `gateway-java/src/main/resources/db/migration/V2__tenancy.sql`
- Modify: `gateway-java/src/main/resources/application.yml` (`spring.sql.init.mode: never`; Flyway settings)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/repository/DocumentRepository.java`
- Modify affected tests/callers compile (`RepositoryTest`, test setup if relying on schema.sql)
- Create: `gateway-java/src/test/java/com/ragv2/gateway/FlywayMigrationTest.java`

**Interfaces:**
- Repository methods (pin):
  `insertProcessing(String tenantId, String docId, String filename, String contentType, long sizeBytes)`
  `updateReady(String tenantId, String docId, String filename, String contentType, long sizeBytes, int chunkCount)`
  `markReady(String tenantId, String docId, int chunkCount)`
  `markFailed(String tenantId, String docId, String errorMessage)`
  `findById(String tenantId, String docId) -> Optional<Dtos.DocumentRecord>`
  `findAll(String tenantId) -> List<Dtos.DocumentRecord>`
  `count(String tenantId) -> int`; `countAll() -> int`; `deleteById(String tenantId, String docId) -> int`.
- Produces: migration baseline properties for later V3+ migrations.

- [ ] **Step 1: Write failing migration/repository tests:**
  - `FlywayMigrationTest`: (a) fresh in-memory DB migrates to latest, inserts same `doc_id` in `default` and `tenant-a`, reads/deletes each independently; (b) legacy H2 file DB seeded with 0.2.0 `documents` DDL + one READY row, run Flyway with baseline-on-migrate config (or programmatic Flyway with `baselineOnMigrate(true).baselineVersion("1")`), assert row retained with tenant `default`, and a second tenant can insert same doc_id. Use `@TempDir`.
  - `DocumentRepositoryTest`: tenant-scoped CRUD/isolation; `count` per tenant vs `countAll`.
- [ ] **Step 2: Run failing tests:** `mvn -B test -Dtest=FlywayMigrationTest,DocumentRepositoryTest` in `gateway-java` (or `sh ./mvn-retry.sh ...`) → missing migration/Flyway failure.
- [ ] **Step 3: Implement:**
  - `V1__baseline.sql`: exact old `CREATE TABLE IF NOT EXISTS documents (...)` DDL with `CREATE INDEX IF NOT EXISTS` optional not needed.
  - `V2__tenancy.sql`: create `documents_v2` with `tenant_id VARCHAR(64) NOT NULL DEFAULT 'default'`, `doc_id VARCHAR(64) NOT NULL`, old columns, PK `(tenant_id, doc_id)`; `INSERT ... SELECT 'default', ... FROM documents`; `DROP TABLE documents`; `ALTER TABLE documents_v2 RENAME TO documents`; `CREATE INDEX ix_documents_tenant_created ON documents (tenant_id, created_at DESC)`. Verify H2 supports statements (if `RENAME` syntax differs, use H2-supported equivalent proven by test).
  - Application yml: `spring.sql.init.mode: never`, `spring.flyway.enabled: true`, `spring.flyway.baseline-on-migrate: true`, `spring.flyway.locations: classpath:db/migration`.
  - Repository implement tenant SQL with `WHERE tenant_id = :tenantId AND doc_id = :docId`; `findAll` ordered `created_at DESC, doc_id DESC`; `mapRow` unchanged fields.
  - Update existing tests/callers to the pinned tenant-aware repository signatures while preserving assertions; no controller behavior changes yet.
- [ ] **Step 4: Verify** tests pass + `git diff --check`.
- [ ] **Step 5: Commit:** `git add ... && git commit -m "feat(db): add Flyway migrations and tenant-scoped documents"`.

---

### Task 2: Rust tenant isolation with per-tenant BM25 statistics

**Files:**
- Modify: `engine-rust/src/models.rs`
- Modify: `engine-rust/src/index.rs`
- Modify: `engine-rust/src/routes.rs`
- Modify: `engine-rust/src/lib.rs` if routes/states change
- Modify/add Rust tests in `engine-rust/src/index.rs` / `engine-rust/tests` (follow existing test placement)

**Interfaces (stable across 3B/3C/3D; 3B adds model fields only, never new method parameters):**
- Models: `tenant_id` on `StoredChunk` (`#[serde(default = "default_tenant")]`), `IndexRequest`, `SearchRequest`; `#[serde(default = "default_tenant")]` helper returns `"default"`.
  - `IndexRequest` derives `Debug`/`Clone` and implements `Default` manually with `tenant_id = "default"` and empty fields.
  - `SearchRequest` derives `Debug`/`Clone` and implements `Default` manually with `tenant_id = "default"`, `mode = SearchMode::Hybrid`, other options `None`/empty.
- `HybridIndex` methods (final parameter lists):
  `pub fn upsert_document(&mut self, request: IndexRequest) -> Result<usize, IndexError>` (validate `request.tenant_id`/doc_id/dim/chunks/vectors; replace only same `(tenant_id, doc_id)`)
  `pub fn delete_document(&mut self, tenant_id: &str, doc_id: &str) -> Result<usize, IndexError>`
  `pub fn search(&self, request: &SearchRequest) -> Result<Vec<SearchHit>, IndexError>`
  `pub fn document_count(&self) -> usize` counts distinct `(tenant_id, doc_id)` pairs (not just doc_id); `chunk_count()` remains total chunks.
- Routes: validate tenant pattern before index/search/delete; index handler saves `doc_id`/`dim`/`total_chunks` before moving `request` into `upsert_document`; search handler calls `guard.search(&req)`; delete accepts `?tenant_id=` query (`DeleteQuery` with serde default `"default"`). Invalid tenant → `IndexError::BadRequest("Invalid tenant_id.")` → 400.
- Per-tenant BM25 stats: `doc_freqs`, `avg_doc_len`, chunk count scoped by tenant; embedding dimension remains global.
- Test literals use `IndexRequest { doc_id, filename, dim, chunks, ..Default::default() }` / `SearchRequest { query_text, query_vector, top_k, mode, doc_ids, ..Default::default() }` so adding defaulted fields in 3B does not churn existing tests.

- [ ] **Step 1: Write failing Rust tests:**
  - Same `doc_id` in `default` and `tenant-a`: upsert different texts/vectors; search in each tenant returns only its own; delete in tenant-a leaves default intact; `document_count()` equals 2 distinct tenant/doc pairs and decrements only when last pair deleted.
  - Legacy snapshot compatibility: write JSON snapshot fixture without `tenant_id`; load; chunks accessible under `default`; search works.
  - Tenant BM25 isolation: identical document in tenant-b produces identical BM25 score/ranking when tenant-a has extra docs/chunks (doc_freqs/avg_doc_len per tenant); no cross-tenant term-stat influence.
  - Invalid tenant id on index/search/delete → 400; existing tests without `tenant_id` still behave on `default`.
  - Dimension mismatch across tenants still 409.
- [ ] **Step 2: Run failing test:** `cargo test --locked` in `engine-rust` (compile/test failures expected).
- [ ] **Step 3: Implement:**
  - Add serde defaults, manual `Default` impls, and tenant validation; refactor `HybridIndex` to request-based `upsert_document(IndexRequest)`/`search(&SearchRequest)` and distinct `(tenant_id, doc_id)` `document_count()`; update index/search/route handlers and delete route query extractor (Axum `Query`).
  - Add per-tenant stats structure (e.g., `HashMap<String, TenantStats>` rebuilt/recomputed on load/mutations) and use in `search`/`score_bm25`; candidates always filter by `tenant_id` first then optional `doc_ids`; update replace/delete filtering by composite key; snapshot writer persists `tenant_id` on chunks; loader accepts missing field as default.
  - Update existing Rust unit tests to construct `IndexRequest`/`SearchRequest` with `..Default::default()` so future defaulted fields will not require test churn.
- [ ] **Step 4: Verify:** `cargo test --locked`; `cargo fmt --check` if rustfmt available; `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust && git commit -m "feat(engine): add tenant isolation and per-tenant BM25 stats"`.

---

### Task 3: Gateway tenant plumbing (clients, orchestrator, controllers)

**Files:**
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/Dtos.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/client/EngineRustClient.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/ApiController.java`
- Modify tests: `RagOrchestratorTest`, `V1ApiTest`, `ApiControllerTest`, `UpsertIngestTest`, `DeleteDuringIngestRaceTest`, client tests, etc. (AuthFilter is not modified in this task; controllers pass `"default"` as a temporary explicit tenant until Task 5 switches them to `RequestIdentity.from(request).tenant()`.)

**Interfaces:**
- `Dtos.IndexRequest` adds `@JsonProperty("tenant_id") String tenantId`; `Dtos.SearchRequest` adds `@JsonProperty("tenant_id") String tenantId` (add backward-compatible overloaded constructors if helpful for tests, but production callers must set tenant).
- `EngineRustClient.deleteDocument(String tenantId, String docId)` sends `DELETE /documents/{docId}?tenant_id={tenantId}`; index/search send request body tenant.
- Temporary identity in Task 3: controllers call `RagOrchestrator` tenant methods with `"default"` (explicitly temporary) while keeping all existing tests green; Task 5 adds `RequestIdentity` and switches controllers to `RequestIdentity.from(request).tenant()`. `RagOrchestrator.health()` switches from removed `repository.count()` to `repository.countAll()` so `/api/health.gateway.documents_in_db` remains the aggregate count; add/update health test for this.
- `RagOrchestrator` tenant methods with `String tenantId` first parameter:
  `IngestOutcome ingestWithDocId(String tenantId, String requestedDocId, String filename, String contentType, byte[] bytes)`
  `Dtos.IngestResponse ingest(String tenantId, String rawFilename, String contentType, byte[] bytes)`
  `List<Dtos.DocumentRecord> listDocuments(String tenantId)`
  `Optional<Dtos.DocumentRecord> findDocument(String tenantId, String docId)`
  `boolean deleteDocumentIfPresent(String tenantId, String docId)`
  `void deleteDocument(String tenantId, String docId)`
  `Dtos.QueryResponse query(String tenantId, Dtos.QueryRequest request)`
  Keep default-tenant overloads delegating to `"default"` for existing unit-test compile compatibility; controllers always call tenant-aware methods (Task 5 passes request identity tenant).
- Doc locks hash `tenantId + "\u0000" + docId`; repository calls tenant-scoped; engine requests include tenant.

- [ ] **Step 1: Write failing tests:**
  - `RagOrchestratorTest`: ingest/query/delete for tenant-a calls repository and engine clients with `tenantId="tenant-a"`; locks isolate same docId across tenants (can verify concurrent behavior or request args); existing behavior for default preserved.
  - `EngineRustClient` MockWebServer tests assert JSON `tenant_id` and delete query parameter.
  - Controller test (temporary or task 5 integration) verifies default tenant calls still work.
- [ ] **Step 2: Run failing tests** in `gateway-java`.
- [ ] **Step 3: Implement** DTO fields, client encoding, orchestrator tenant parameters/locks/repository/clients, update existing tests to new signatures/assertions preserving coverage.
- [ ] **Step 4: Verify** full Java test suite `sh ./mvn-retry.sh test` (or `mvn -B test`) + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(gateway): plumb tenant id through orchestrator and engine calls"`.

---

### Task 4: Multi-key configuration registry and startup validation

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/ApiKeysProperties.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/ApiRole.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/ApiPermission.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/ApiKeyIdentity.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/ApiKeyRegistry.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/config/SecurityStartupValidator.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/config/SecurityProperties.java` (pin exact edits: delete ONLY the two missing-key throws in the compact constructor—`api_key` branch and default public branch; keep mode/exposure normalization, `normalizeKey` validation, `off` warning, `allowedHosts`; add `boolean isAuthRequired(boolean anyApiKeyConfigured)` and remove the old no-arg `isAuthRequired()`, updating all callers/tests; keep legacy `hasAnyKey()` meaning legacy keys only)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/GatewayApplication.java` (`@EnableConfigurationProperties` add `ApiKeysProperties`)
- Modify: `gateway-java/src/main/resources/application.yml` (add `rag.api-keys.json: ${RAG_API_KEYS:}`, `rag.api-keys.file-path: ${RAG_API_KEYS_FILE:}`)
- Create tests: `ApiKeyRegistryTest`, `SecurityStartupValidatorTest`, update `SecurityPropertiesTest`

**Interfaces:**
- Records/enums:
  `ApiKeysProperties(String json, String filePath)` bound to `rag.api-keys`.
  `enum ApiRole { ADMIN, INGEST, QUERY, READ }` (parse case-sensitive lowercase from JSON; reject uppercase/unknown).
  `enum ApiPermission { READ, INGEST, QUERY, DELETE }`.
  `record ApiKeyIdentity(String name, String tenant, Set<ApiRole> roles, boolean authenticated)` with `boolean allows(ApiPermission p)`:
  ADMIN→all; DELETE→ADMIN only; READ→READ/QUERY/INGEST/ADMIN; INGEST→INGEST/ADMIN; QUERY→QUERY/ADMIN.
  `ApiKeyRegistry`: constructor `(ApiKeysProperties, SecurityProperties)` loads/validates; methods `boolean hasAnyKey()` (true if legacy current/previous OR configured entries exist), `Optional<ApiKeyIdentity> authenticate(String presentedKey)`, `ApiKeyIdentity localAnonymous()` (`name="local"`, tenant `"default"`, roles `Set.of(ADMIN)`, authenticated=false). Retains only SHA-256 hashes and non-secret identity metadata after construction (no raw key strings); `toString()` redacts identities/never prints keys/raw JSON.
- Startup rules: env+file both set → error; file missing/unreadable/malformed → error; entries 1..256; names/keys unique across entries + `legacy`/`legacy-previous`; roles non-empty subset; tenant/name patterns; key rules identical to legacy (32–256, no whitespace/control); JSON unknown fields rejected (`ObjectMapper` configured `FAIL_ON_UNKNOWN_PROPERTIES`); legacy `RAG_API_KEY` → identity `legacy`, tenant `default`, roles `[ADMIN]`; `RAG_API_KEY_PREVIOUS` → `legacy-previous`, same. `SecurityStartupValidator` validates auth mode requirements using registry+legacy with **exact legacy messages** when no legacy and no configured keys exist:
  - `RAG_AUTH_MODE=api_key` and no keys → `IllegalStateException("RAG_API_KEY is required when RAG_AUTH_MODE=api_key.")`.
  - `auto` + public exposure + no keys → `IllegalStateException("RAG_API_KEY is required when RAG_EXPOSURE=public. Set RAG_EXPOSURE=local only for loopback-only development.")`.
  - `auto` + local with no keys → allowed (open-local).
  - Multi-key-only configurations satisfy both requirements.
  - Existing `SecurityPropertiesTest` runner-only cases (previously expecting `new SecurityProperties(...)` to throw) are rewritten to construct `ApiKeyRegistry` + `SecurityStartupValidator` and assert the same failure messages/conditions; constructor-only tests assert normalization/off warning/allowedHosts/isAuthRequired(boolean) without throwing for missing keys.
- Errors and logs must not include raw keys (test with sentinel key strings, including `toString()`/exception messages).

- [ ] **Step 1: Write failing tests** in `ApiKeyRegistryTest`/`SecurityStartupValidatorTest`:
  - env JSON and file load; multiple keys map names/tenants/roles; legacy keys map admin default; authenticate valid/invalid; constant-time loop not directly testable but ensure no early return mismatch.
  - Reject both env+file, malformed JSON, unknown field, duplicate name, duplicate key (including legacy key duplicate), invalid key length/whitespace, invalid tenant/name patterns, empty/unknown role, >256 entries; assert exception message does not contain the raw key.
  - Startup validator cases: api_key no keys fails; public auto no keys fails; public auto with multi-key passes; local auto no keys passes; local auto with multi-key passes (auth required semantics later).
- [ ] **Step 2: Run failing tests** in `gateway-java`.
- [ ] **Step 3: Implement** per pinned Interfaces: delete ONLY the two missing-key throws in `SecurityProperties` compact constructor; keep normalization/`normalizeKey`/`off` warning/`allowedHosts`/legacy `hasAnyKey()`; replace no-arg `isAuthRequired()` with `isAuthRequired(boolean anyApiKeyConfigured)` and update all callers/tests; implement `SecurityStartupValidator` with the exact legacy messages when no legacy or configured key exists; add properties yml/binding; rewrite `SecurityPropertiesTest` runner-only cases to construct registry+validator while preserving assertions. Ensure `SecurityStartupValidator` bean is constructed eagerly at startup.
- [ ] **Step 4: Verify** Java tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(auth): add multi-key tenant registry and startup validation"`.

---

### Task 5: AuthFilter identity, AuthorizationPolicy RBAC, per-key rate limits, controllers

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/RequestIdentity.java`
- Create: `gateway-java/src/main/java/com/ragv2/gateway/security/AuthorizationPolicy.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/AuthFilter.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/RateLimitService.java`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java`, `ApiController.java` (use `RequestIdentity.from(request).tenant()`)
- Create/modify tests: `V1SecurityFoundationTest`, `SecurityFiltersTest`, `ApiKeyAuthIntegrationTest`, new `MultiKeyRbacIntegrationTest`, `RateLimitServiceTest` / `TenantIsolationTest`

**Interfaces:**
- `RequestIdentity` record/class read from request attribute `AuthFilter.IDENTITY_ATTRIBUTE = "rag.identity"`; `static RequestIdentity from(HttpServletRequest)` returns attribute or `ApiKeyRegistry.localAnonymous()`-equivalent; fields `name, tenant, roles, authenticated`; `boolean allows(ApiPermission)`.
- `AuthFilter`:
  - required decision: `securityProperties.isAuthRequired(registry.hasAnyKey())`.
  - Gate order pinned: compute `path`; if `!isProtected(path)` (includes public paths `/healthz`, `/api/health`, `/v1/health`, `/v1/openapi.yaml` and all non-API UI/static paths) pass through **without identity or AuthorizationPolicy** (so public OpenAPI/health/UI stay 200 for any key/open-local). Only protected `/api`/`/v1` paths enter auth/policy.
  - If not required on a protected path: attach local anonymous identity attributes (authenticated false; `CLIENT_KEY_ATTRIBUTE` unchanged/null), apply policy (local admin passes), continue.
  - If required on a protected path: extract key, `registry.authenticate`; invalid/missing → existing auth-failure rate limit + 401 ProblemDetails; valid → set attributes/identity and `CLIENT_KEY_ATTRIBUTE` hex hash; apply `AuthorizationPolicy`; if missing permission → 403 ProblemDetails `forbidden`, detail `API key lacks required permission '<lowercase-permission>'.`; do not consume auth-failure bucket.
  - Policy tests must include: read-only key `GET /v1/openapi.yaml` → 200 public; any key/open-local `GET /` → 200 UI; low-privilege key unknown `/v1/not-real` → 403 admin-only; public `/v1/health` no key → 200.
- `AuthorizationPolicy` path/method mapping per design §4.3 including future paths (`/v1/ingest/jobs`, `/v1/ingest/jobs/{id}`, `/v1/embeddings`, `/v1/chat/completions`, `/v1/models`) and default admin for other protected `/api`/`/v1`; static method/class testable.
- `RateLimitService`: category mapping adds POST `/v1/ingest/jobs`→INGEST, `/v1/embeddings`/`/v1/chat/completions`→QUERY; client ID for authenticated identity `"key:" + identity.name()` else remote address; tests per-key independence.
- Controllers pass `RequestIdentity.from(request).tenant()` to all orchestrator methods; legacy `/api` passes tenant too; default behavior for legacy single key/open-local unchanged.

- [ ] **Step 1: Write failing tests:**
  - `MultiKeyRbacIntegrationTest` (`@SpringBootTest`/MockMvc, mocked upstream clients, temp H2): configure `rag.api-keys.json` via `@TestPropertySource` with admin/ingest/query/read keys in tenants a/b (and a separate `@Nested`/context for legacy `RAG_API_KEY` mapping to admin/default), assert permission matrix for endpoints (GET docs, POST ingest/query, DELETE, unknown `/v1/unknown` admin-only), public OpenAPI/health/UI access from read-only keys/open-local, 401 invalid, 403 detail/code, no auth-failure bucket consumption for 403.
  - Tenant isolation via controller+repository (mock upstreams): ingest/list/get/delete/query with tenant-a vs tenant-b same docId; tenant-b cannot see/delete tenant-a doc (404); repository/engine args carry tenant; list returns only own.
  - `RateLimitServiceTest` with low limit: two key identities each get full quota; invalid auth still limited per IP.
  - Existing `SecurityFiltersTest`, `ApiKeyAuthIntegrationTest`, `V1SecurityFoundationTest` adjusted only where constructor/identity attributes changed; behavior assertions preserved.
- [ ] **Step 2: Run failing tests** in `gateway-java`.
- [ ] **Step 3: Implement** RequestIdentity, AuthorizationPolicy, AuthFilter/registry attributes/policy, RateLimit changes, controller tenant usage; keep public/open-local compatibility.
- [ ] **Step 4: Verify** full Java suite `mvn -B test`/`sh ./mvn-retry.sh test`; `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(auth): enforce multi-key RBAC and tenant isolation"`.

---

### Task 6: Config, Compose, OpenAPI, and documentation

**Files:**
- Modify: `compose.yaml` (gateway env `RAG_API_KEYS`, `RAG_API_KEYS_FILE`)
- Modify: `.env.example` (documented example, quoting, roles, legacy mapping, aggregate health note, document `RAG_API_KEYS_FILE` requires mode `600`/restricted permissions and contains secrets)
- Modify: `gateway-java/src/main/resources/static/v1/openapi.yaml` (auth/roles/tenancy description, errors; version stays 0.2.0)
- Modify: `docs/USAGE.md` sections 9/10/11 (auth, limits, config reference) and setup note if relevant
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/V1OpenApiTest.java` if assertions added (keep existing assertions)
- Modify: `scripts/test_setup.sh`, `scripts/test_setup.ps1` (add regression case in both asserting an existing `RAG_API_KEYS` line is preserved untouched by setup updates)

**Interfaces:**
- Gateway-only env additions; no new env in ai-python/ollama.
- OpenAPI documents key roles/permissions, tenant boundary, aggregate health counts, 403 forbidden.

- [ ] **Step 1: Add failing assertions:** Compose config test/grep shows gateway env includes both keys but ai-python/ollama do not; OpenAPI test asserts description/403 schema mention; setup tests assert existing `RAG_API_KEYS` line preserved.
- [ ] **Step 2: Update files** with exact docs/examples consistent with design; no secrets.
- [ ] **Step 3: Verify:** Compose config with temp env/no `.env` (never read real `.env`), OpenAPI/Java tests, setup tests, `scripts/setup.sh`/`.ps1` dry-run smoke if useful, `git diff --check`.
- [ ] **Step 4: Commit:** `git add ... && git commit -m "docs: document multi-key tenants, RBAC and migration"`.
