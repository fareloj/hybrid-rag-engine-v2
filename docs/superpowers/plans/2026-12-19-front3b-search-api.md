# Front 3B — Search and Document API Improvements Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add flat document metadata/filtering, weighted hybrid RRF, deterministic MMR reranking, and cursor pagination to the `/v1` API without changing default behavior.

**Architecture:** Flyway `V3` stores metadata JSON in H2 and `IndexRequest` carries metadata to Rust; query options (`metadata_filters`, weights, MMR) flow through strict V1 validation → orchestrator → `EngineRustClient` → `HybridIndex::search`; `/v1/documents` adds tenant-scoped keyset pagination via `Link`/`X-Total-Count` headers while keeping the bare-array body.

**Tech Stack:** Spring Boot/JdbcClient/Jackson, Rust Axum index, JUnit/MockMvc, Cargo tests.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (section 5 and 10)

## Global Constraints

- English-only content/docs; preserve `/v1` and legacy `/api` response bodies/default behavior; no new required fields.
- Tenant isolation from 3A applies to metadata, filters, and pagination; never expose cross-tenant documents/metadata.
- No model weights or new runtime dependencies for MMR; no real `.env` access; local commits only.
- TDD and full affected suites + `git diff --check`.

## Review Focus

- Metadata validation rejects non-flat values/control chars/oversized JSON and preserves/round-trips `{}`; replacing a document without metadata clears old metadata consistently in H2 and Rust.
- Default query scores/ordering are unchanged with omitted weights/rerank; invalid/zero/negative/NaN weights, lambda without MMR, MMR with BM25, malformed metadata filters all return 400 before upstream work.
- MMR is deterministic, returns top_k distinct chunks, handles tied scores/single candidate/zero vectors/negative cosine safely, and never mutates score fields.
- Pagination handles equal `created_at` timestamps without skips/duplicates, respects tenant boundary and total counts, rejects cursor without limit/invalid base64/foreign tenant doc id; empty page/Link headers correct.

---

### Task 1: Metadata schema, ingest validation/storage, document response

**Files:**
- Create: `gateway-java/src/main/resources/db/migration/V3__document_metadata.sql`
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/Dtos.java` (`DocumentRecord` metadata map + 8-arg compatibility constructor; `IndexRequest` metadata map + overloaded constructor)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/model/V1Dtos.java` (`IngestJsonRequest` metadata field; `Document` metadata);
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Validation.java` (`parseIngestJson`, new `parseMetadata(JsonNode)`, `parseMetadataString(String)`, `validateMetadataFilter`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java` (JSON + multipart ingest metadata field; multipart allowlist `file`, `doc_id`, `metadata`; `Document` mapping)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/repository/DocumentRepository.java` (metadata_json read/write insert/update; map row)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java` (tenant+metadata ingest overloads; send metadata in `Dtos.IndexRequest`)
- Modify tests: `V1ValidationTest`, `V1ApiTest`, `DocumentRepositoryTest`, `RagOrchestratorTest`, `FlywayMigrationTest`, `ApiControllerTest`/legacy tests as needed
- Modify OpenAPI `IngestJsonRequest`, `IngestMultipartRequest`, `IngestRequest`, `Document` schemas + descriptions; add V2? no version bump.

**Interfaces:**
- `V1Validation.parseMetadata(JsonNode node) -> Map<String,String>` and `parseMetadataString(String raw) -> Map<String,String>`:
  - null/missing → empty map; non-object/non-string fields → IllegalArgumentException;
  - ≤32 entries; key `^[A-Za-z0-9._-]{1,64}$`; value textual ≤256 chars, reject ISO control chars; compact serialized JSON ≤4096 UTF-8 bytes (serialize with Jackson sorted/insertion order; tests assert rejection at 4097 bytes and acceptance at boundary).
- `Map<String,String> validateMetadataFilter(JsonNode node)` same key/value/count limits (no 4096 total maybe same limit apply for consistency; unknown/empty map → null).
- `RagOrchestrator` adds:
  `IngestOutcome ingestWithDocId(String tenantId, String requestedDocId, String filename, String contentType, byte[] bytes, Map<String,String> metadata)`
  `Dtos.IngestResponse ingest(String tenantId, String rawFilename, String contentType, byte[] bytes, Map<String,String> metadata)`
  existing overloads delegate with `Map.of()`.
- `Dtos.DocumentRecord` new component `Map<String,String> metadata` (JSON property `metadata`); add constructor `(docId, filename, contentType, sizeBytes, status, chunkCount, errorMessage, createdAt)` delegating `Map.of()` for existing tests. V1 Document includes metadata; legacy `/api/documents` gains additive metadata.
- Index JSON includes `metadata` object.

- [ ] **Step 1: Write failing tests:**
  - Validation unit tests for boundary/rejections (non-object, array/number/bool value, ≤32/33 entries, key regex, 256/257 value chars, control char, serialized size boundary, duplicate JSON keys behavior deterministic last wins? pin: Jackson tree already collapses; no test needed).
  - `V1ApiTest` ingest JSON with metadata → 201/200 body `IngestOutcome` document metadata? V1 ingest response does not include metadata; GET `/v1/documents/{id}` returns metadata `{}` default and populated; list includes; multipart `metadata` JSON string accepted and invalid rejected; unknown field still rejected; replace without metadata clears metadata to `{}`; repository stores metadata for tenant.
  - `RagOrchestratorTest` verifies `Dtos.IndexRequest.metadata` equals input and H2 repository metadata updated; existing default calls send empty map.
  - `FlywayMigrationTest` asserts legacy DB gains `metadata_json='{}'` default.
- [ ] **Step 2: Run failing tests** in `gateway-java`.
- [ ] **Step 3: Implement** migration, validation, DTO/repository/controller/orchestrator plumbing, OpenAPI updates; keep legacy `/api/documents` upload metadata default `{}`.
- [ ] **Step 4: Verify** Java tests + `git diff --check`.
- [ ] **Step 5: Commit:** `git add gateway-java && git commit -m "feat(api): add document metadata to ingest and responses"`.

---

### Task 2: Rust metadata storage and metadata filter search + gateway plumbing

**Files:**
- Modify: `engine-rust/src/models.rs` (`IndexRequest`, `SearchRequest`, `StoredChunk` metadata via serde default)
- Modify: `engine-rust/src/index.rs` (store metadata per chunk; filter candidates by all metadata_filters)
- Modify: `engine-rust/src/routes.rs` (pass metadata/filters; validation)
- Modify: `gateway-java/.../model/Dtos.java` (`IndexRequest`/`SearchRequest` metadata/filter fields + overloads; `V1Dtos.QueryRequest` `metadata_filters`; `V1Validation.parseQueryJson` allow `metadata_filters`)
- Modify: `gateway-java/.../service/RagOrchestrator.java` (send filters; `Dtos.QueryRequest` extended with backward-compatible 4-arg constructor or separate internal query options)
- Modify tests/add: Rust index/route tests, `V1ValidationTest`, `V1ApiTest`, `EngineRustClientTest`, `RagOrchestratorTest`
- Modify OpenAPI `QueryRequest`, descriptions.

**Interfaces:**
- Rust:
  `IndexRequest { ..., #[serde(default)] metadata: HashMap<String,String> }`;
  `StoredChunk { #[serde(default)] metadata: HashMap<String,String> }` (persisted);
  `SearchRequest { ..., #[serde(default)] metadata_filters: Option<HashMap<String,String>> }`.
  Candidate filter: match tenant/document filter AND `filters.iter().all(|(k,v)| chunk.metadata.get(k) == Some(v))`; empty filter map equivalent to None. Metadata on upsert applies to every chunk of the doc; old snapshots load empty metadata.
- Gateway:
  `V1Dtos.QueryRequest` adds `@JsonProperty("metadata_filters") Map<String,String> metadataFilters`;
  `Dtos.SearchRequest` adds `@JsonProperty("metadata_filters") Map<String,String> metadataFilters` (overloaded 5-arg constructor delegates null map);
  `Dtos.QueryRequest` gains overload/fields: `(String question, Integer topK, String mode, List<String> docIds, Map<String,String> metadataFilters, Double vectorWeight, Double bm25Weight, String rerank, Double rerankLambda)` with existing 4-arg constructor defaulting nulls; orchestrator forwards.
  V1 query validation allows fields `question, top_k, mode, doc_ids, metadata_filters, vector_weight, bm25_weight, rerank, rerank_lambda` (later fields validated in Tasks 3/4; this task validates metadata_filters only and rejects unknown others? To keep tests passing sequentially: add allowed field names for all but parse only metadata_filters in this task; or implement validation for all fields in respective tasks updating allowed set; prefer adding all allowed field names + metadata parser now, weight/rerank validation in later tasks rejects? If allowed but ignored until later task, tests for later fail. Better add allowed set field names now and reject values for not-yet implemented? Sequential plan tasks: Task 2 only add metadata_filters to allowed set; Task 3 adds weights; Task 4 adds rerank; no issue.)
- Legacy `/api/query` unchanged.

- [ ] **Step 1: Write failing tests:**
  - Rust: metadata persists across snapshot reload; filtering single/multi key AND; missing metadata excluded by filter; empty filter returns all; same docId across tenants with different metadata filtered independently; metadata serde missing defaults.
  - Gateway: V1 query with `metadata_filters` valid/invalid (400 details) passed in `Dtos.SearchRequest` to mock engine; legacy query body/shape unchanged; document metadata stored in H2 and engine index request test from Task 1 still passes with filters field.
- [ ] **Step 2: Run failing tests** in Rust + Java.
- [ ] **Step 3: Implement** Rust fields/filter/snapshot; gateway DTO/validation/orchestrator/OpenAPI.
- [ ] **Step 4: Verify** `cargo test --locked`, Java tests, `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust gateway-java && git commit -m "feat(search): store document metadata and filter query results"`.

---

### Task 3: Weighted hybrid RRF

**Files:**
- Modify: `engine-rust/src/models.rs` (`SearchRequest`: `vector_weight: Option<f64>`, `bm25_weight: Option<f64>`)
- Modify: `engine-rust/src/index.rs` (validate weights; apply weighted RRF; tests)
- Modify: `engine-rust/src/routes.rs` (pass weights)
- Modify: `gateway-java` (`Dtos.SearchRequest`, `V1Dtos.QueryRequest` adds `Double vectorWeight`/`Double bm25Weight` JSON `vector_weight`/`bm25_weight`, `V1Validation`, `V1Controller`, `RagOrchestrator`) forwarding; tests `V1ValidationTest`, `V1ApiTest`, `RagOrchestratorTest`, Rust tests; OpenAPI.

**Interfaces:**
- Validation (gateway & Rust): defaults 1.0 each; numeric finite; `0.0 <= weight <= 100.0`; `vector_weight + bm25_weight > 0.0`; both zero/negative/>100/non-finite (Rust direct) → 400; gateway non-number/negative/>100/sum zero → `IllegalArgumentException` with clear message (e.g., `vector_weight and bm25_weight must be between 0 and 100 with a positive sum.`).
- Rust hybrid formula: `score = (if vector rank r_v: w_v / (60 + r_v) else 0) + (if bm25 rank r_b: w_b / (60 + r_b) else 0)`; default 1.0/1.0 bit-identical ranking/scores to current behavior; weights ignored for vector/bm25 modes; no normalization (ratio equivalent).
- Gateway `V1Validation.parseQueryJson` accepts numeric JSON nodes (not strings/bools), defaults null if absent (Rust applies 1.0), sends values in `Dtos.SearchRequest`; legacy `/api/query` unchanged (4-arg defaults null).

- [ ] **Step 1: Write failing tests:**
  - Rust: default scores/ranking equal `w=1,1`; high vector weight moves vector-favored doc above bm25-favored doc; zero vector weight equals pure BM25 contribution (within hybrid union); invalid negative/zero-sum/>100/NaN weights → 400; weights ignored in bm25/vector.
  - Gateway: validation boundaries (0, 100, 100.01, -0.1, 0/0, strings, bools, scientific notation? JSON number accepted as double), forwarded to engine request; `V1ApiTest` response unchanged.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** model/validation/index/routes/gateway/OpenAPI.
- [ ] **Step 4: Verify** cargo + Java suites + `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust gateway-java && git commit -m "feat(search): support weighted hybrid RRF fusion"`.

---

### Task 4: MMR reranking

**Files:**
- Modify: `engine-rust/src/models.rs` (`SearchRequest` fields `rerank: Option<RerankMode>` or default enum `None|Mmr` lowercase, `rerank_lambda: Option<f64>`)
- Modify: `engine-rust/src/index.rs` (MMR algorithm + tests)
- Modify: `engine-rust/src/routes.rs` (validation)
- Modify: gateway DTO/V1Validation/V1Controller/RagOrchestrator (`V1Dtos.QueryRequest` adds `String rerank` and `Double rerankLambda` JSON `rerank`/`rerank_lambda`); tests; OpenAPI.

**Interfaces:**
- Exactly design §5.3 algorithm and validation:
  - Rust enum `RerankMode { None, Mmr }` default None (`#[serde(rename_all = "lowercase")]`); `rerank_lambda` default 0.7; valid `[0,1]` finite; lambda present with `rerank != mmr` → 400 `rerank_lambda requires rerank=mmr`; `rerank=mmr` with `SearchMode::Bm25` → 400 `rerank=mmr requires vector or hybrid mode`; unknown rerank string → serde/400 (Axum 422? ensure route JSON deserialization error maps to 4xx; gateway validates before sending).
  - Algorithm steps 1–6 in design; pool = `min(50, max(k, k*4))`; relevance normalized min/max (equal → 1.0); cosine clamped [0,1]; tie-break earlier pool rank; deterministic sort before pool `score desc, chunk_id asc`; returned hits retain original `score`, `vector_score`, `bm25_score`; default rerank None returns existing `top_k` behavior (with deterministic tie-break only).
- Gateway validation on `/v1/query`: `rerank` string `"none"|"mmr"` default `"none"`, `rerank_lambda` number [0,1] default 0.7 only with mmr, mmr rejected with mode bm25; forward to Rust (`rerank` null/default when none; lambda; `SearchRequest`).
- Legacy `/api/query` remains defaults/ignores.

- [ ] **Step 1: Write failing Rust tests** using small handcrafted vectors:
  - default None unchanged; lambda=1 returns pure relevance order; duplicate near-identical chunks with lambda=0.7/0.0 promotes diverse chunk; lambda=0 maximizes diversity after first; top_k respected and pool capped at 50; tie scores deterministic by chunk_id; single candidate/empty pool; zero vectors similarity 0; negative cosine clamped; BM25+mmr 400; invalid lambda/rerank/lambda-without-mmr 400; score fields unchanged from unreranked scores.
  - Gateway validation tests and forwarding/OpenAPI.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** Rust enum/fields/validation/MMR + gateway validation/forwarding/OpenAPI.
- [ ] **Step 4: Verify** cargo + Java + `git diff --check`.
- [ ] **Step 5: Commit:** `git add engine-rust gateway-java && git commit -m "feat(search): add deterministic MMR reranking"`.

---

### Task 5: Document cursor pagination

**Files:**
- Create: `gateway-java/src/main/java/com/ragv2/gateway/service/DocumentCursor.java` (or controller/util package)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/repository/DocumentRepository.java` (`findPage(tenantId, Instant beforeCreatedAt, String beforeDocId, int fetchLimit)`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/controller/V1Controller.java` (`listDocuments(@RequestParam limit, cursor, HttpServletRequest)` returning `ResponseEntity<List<V1Dtos.Document>>`)
- Modify tests: `DocumentRepositoryTest`, `V1ApiTest`, new `V1PaginationTest`; OpenAPI `/v1/documents` params/headers; docs.

**Interfaces:**
- Cursor utility: `static String encode(Instant createdAt, String docId)` → unpadded base64url of `"v1|" + createdAt.toString() + "|" + docId`; `record Cursor(Instant createdAt, String docId)` `static Cursor decode(String raw)` validating length ≤512, base64url decodable, 3 parts, `v1`, `Instant.parse`, docId pattern `[A-Za-z0-9._-]{1,64}`; failures throw `IllegalArgumentException("Invalid pagination cursor.")`.
- Repository `findPage` SQL: `WHERE tenant_id = :tenantId [AND (created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND doc_id < :beforeDocId))] ORDER BY created_at DESC, doc_id DESC LIMIT :limit`; H2 supports LIMIT param; test with equal timestamps inserted via SQL to verify tie-break.
- Controller:
  - `limit` absent + cursor absent → existing full list; set `X-Total-Count` (tenant count) always.
  - `limit` present: validate 1..200 else IllegalArgumentException `"limit must be between 1 and 200."` (Spring parse type mismatch already 400 validation_error); cursor decoded if present; fetch `limit + 1` and truncate; `hasMore` if extra; `X-Total-Count`; if hasMore add `Link: </v1/documents?limit=<limit>&cursor=<url-safe nextCursor>>; rel="next"` with nextCursor encoded from last returned document `(createdAt, docId)`; `cursor` without `limit` → 400 `"cursor requires limit."`.
  - Headers added via `ResponseEntity.ok().headers(...).body(docs)`; body remains bare array; legacy `/api/documents` unchanged.
- OpenAPI query parameters, headers, 400 description. USAGE docs pagination example.

- [ ] **Step 1: Write failing tests:**
  - Unit `DocumentCursor` roundtrip, invalid strings (bad base64, missing parts, wrong prefix, invalid instant, bad docID, too long).
  - Repository pagination with > limit docs, same created_at tie-break, tenant isolation.
  - MockMvc: no params returns full body + X-Total-Count; `limit=2` returns 2 + Link next; follow cursor pages until 3 pages/no Link, no duplicates/missing; tie timestamps; `cursor` without limit 400; invalid cursor/limit 400; tenant-b sees only own docs/count; Link header format exact and URL-safe.
- [ ] **Step 2: Run failing tests.**
- [ ] **Step 3: Implement** cursor/repository/controller/OpenAPI/docs.
- [ ] **Step 4: Verify** Java suites + `git diff --check`; update USAGE search/API sections and README if needed (short).
- [ ] **Step 5: Commit:** `git add gateway-java docs && git commit -m "feat(api): paginate v1 document listing with cursors"`.
