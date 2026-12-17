# Hybrid 3-Service RAG Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task with TDD (RED -> GREEN -> REFACTOR). Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a complete 3-service polyglot RAG system (`gateway-java` + `ai-python` + `engine-rust`) in `C:\RAGv2` with Docker Compose, HTTP/JSON contracts, hybrid cosine+BM25+RRF retrieval, external API integration, built-in web UI, and automated tests.

**Architecture:** `gateway-java` exposes the public REST API + static UI on `:8080`, persists document metadata in file-backed H2, and orchestrates ingestion and query calls across `ai-python` (`:8001` for PDF/MD/TXT parsing, embeddings, and grounded LLM generation) and `engine-rust` (`:8002` for Unicode chunking, exact cosine + Okapi BM25 + RRF search, and atomic disk persistence).

**Tech Stack:** Python 3.12 (`uv`, FastAPI, `httpx`, `pypdf`, `pytest`), Rust (`axum`, `tokio`, `serde`, `serde_json`), Java 21/25 (Spring Boot 3.4, Spring Web, Spring JDBC, H2 file-backed, Maven + Maven Wrapper, JUnit 5 + MockWebServer), Docker Compose.

**Spec:** `C:\RAGv2\docs\superpowers\specs\2026-12-17-hybrid-rag-design.md`

## Global Constraints

- Never print, log, expose in HTTP responses, or commit API keys from `.env`.
- `.env` must remain in `.gitignore` and untouched.
- `ai-python` must natively support `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`, with generic `LLM_*` / `EMBEDDING_*` overrides.
- All automated tests must pass offline with mocked upstream APIs (zero API spend).
- No black-box RAG frameworks (`LangChain`, `LlamaIndex`, `Spring AI`, `LangChain4j`).
- `bm25`-only query mode must skip calling `ai-python /embed`.

## Review Focus

1. **Zero-vector or NaN/dimension-mismatched embeddings in Rust:** must never produce `NaN` scores or panic; mismatched dimensions return `409 Conflict`, zero-norm vectors yield `0.0` similarity.
2. **Unicode/multi-byte Portuguese text in Rust chunker:** slicing must use char boundaries (never raw byte indices that panic on accents like `ç`, `ã`, `é`).
3. **Upstream HTTP 402/401/429 errors in `ai-python`:** must sanitize any echoed key, preserve actionable error context (e.g., empty balance), and propagate cleanly through `gateway-java` without crashing or leaking secrets.
4. **Partial ingestion failure in `gateway-java`:** if `/embed` or `/index` fails after metadata creation, mark document `FAILED` with error reason and do not leave orphan chunks in `engine-rust`.
5. **Empty index or empty search results on `/api/query`:** return a clean grounded fallback answer without calling `/generate` or hallucinating.

---

## File Structure

- `C:\RAGv2\.gitignore`, `C:\RAGv2\.env.example`, `C:\RAGv2\docker-compose.yml`, `C:\RAGv2\README.md`
- `C:\RAGv2\ai-python\`: `pyproject.toml`, `Dockerfile`, `app/{__init__,config,parser,llm_client,main}.py`, `tests/test_{config,parser,llm_client,api}.py`
- `C:\RAGv2\engine-rust\`: `Cargo.toml`, `Dockerfile`, `src/{main,lib,models,chunker,index,routes}.rs`, `tests/api_tests.rs`
- `C:\RAGv2\gateway-java\`: `pom.xml`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties`, `Dockerfile`, `src/main/java/com/ragv2/gateway/{GatewayApplication,config/AppProperties,model/Dtos,repository/DocumentRepository,client/AiPythonClient,client/EngineRustClient,service/RagOrchestrator,controller/ApiController}.java`, `src/main/resources/{application.yml,schema.sql,static/index.html,static/app.js,static/styles.css}`, `src/test/java/com/ragv2/gateway/{DocumentRepositoryTest,RagOrchestratorTest,ApiControllerTest}.java`

---

### Task 1: Python AI Service (`ai-python`)

**Files:**
- Create: `ai-python/pyproject.toml`, `ai-python/Dockerfile`
- Create: `ai-python/app/__init__.py`, `ai-python/app/config.py`, `ai-python/app/parser.py`, `ai-python/app/llm_client.py`, `ai-python/app/main.py`
- Test: `ai-python/tests/test_config.py`, `ai-python/tests/test_parser.py`, `ai-python/tests/test_llm_client.py`, `ai-python/tests/test_api.py`

**Interfaces:**
- Produces HTTP endpoints on `:8001`: `GET /health`, `POST /parse`, `POST /embed`, `POST /generate` matching spec section 4.

- [ ] **Step 1:** Create `ai-python/pyproject.toml` and write failing tests (`test_config.py`, `test_parser.py`, `test_llm_client.py`, `test_api.py`) covering OpenCode + generic env loading, key redaction, PDF/MD/TXT parsing + unsupported/empty errors, batched embeddings, grounded citation prompting, and upstream 402/503 error handling.
- [ ] **Step 2:** Run `uv run pytest` -> verify RED (ImportError / missing modules).
- [ ] **Step 3:** Implement `config.py`, `parser.py`, `llm_client.py`, `main.py`, and `Dockerfile`.
- [ ] **Step 4:** Run `uv run pytest -v` -> verify GREEN (all tests pass).
- [ ] **Step 5:** Commit `ai-python`.

---

### Task 2: Rust Hybrid Search & Chunking Engine (`engine-rust`)

**Files:**
- Create: `engine-rust/Cargo.toml`, `engine-rust/Dockerfile`
- Create: `engine-rust/src/{main,lib,models,chunker,index,routes}.rs`
- Test: `engine-rust/tests/api_tests.rs` (plus unit tests in `chunker.rs` and `index.rs`)

**Interfaces:**
- Produces HTTP endpoints on `:8002`: `GET /health`, `POST /chunk`, `POST /index`, `POST /search`, `DELETE /documents/{doc_id}` matching spec section 4.

- [ ] **Step 1:** Create `Cargo.toml`, `models.rs`, and full unit + integration tests covering Unicode Portuguese chunking with overlap, exact cosine similarity (including zero-vector safety), Okapi BM25, RRF hybrid ranking, `doc_ids` filtering, dimension-mismatch `409 Conflict`, document deletion, and atomic persistence reload.
- [ ] **Step 2:** Implement `chunker.rs`, `index.rs`, `routes.rs`, `lib.rs`, `main.rs`, and `Dockerfile`.
- [ ] **Step 3:** Run `cargo test` if `cargo` or Docker daemon is available; otherwise verify every contract/type carefully and document exact test command for Docker/Cargo verification.
- [ ] **Step 4:** Commit `engine-rust`.

---

### Task 3: Java Gateway, Metadata Store & Minimalist Web UI (`gateway-java`)

**Files:**
- Create: `gateway-java/pom.xml`, `gateway-java/Dockerfile`, Maven Wrapper files
- Create: `gateway-java/src/main/java/com/ragv2/gateway/{GatewayApplication,config/AppProperties,model/Dtos,repository/DocumentRepository,client/AiPythonClient,client/EngineRustClient,service/RagOrchestrator,controller/ApiController}.java`
- Create: `gateway-java/src/main/resources/{application.yml,schema.sql,static/index.html,static/styles.css,static/app.js}`
- Test: `gateway-java/src/test/java/com/ragv2/gateway/{DocumentRepositoryTest,RagOrchestratorTest,ApiControllerTest}.java`

**Interfaces:**
- Consumes: `ai-python` (`:8001`) and `engine-rust` (`:8002`) HTTP contracts.
- Produces: Public HTTP API on `:8080` (`GET /`, `GET /api/health`, `POST /api/documents`, `GET /api/documents`, `DELETE /api/documents/{doc_id}`, `POST /api/query`).

- [ ] **Step 1:** Set up `pom.xml`, Maven Wrapper, `application.yml`, `schema.sql`, and write failing JUnit 5 tests covering H2 metadata persistence, full ingestion happy path + partial failure marking `FAILED`, query orchestration (`hybrid` + `bm25` skipping `/embed` + empty hits skipping `/generate`), latency breakdown (`timings_ms`), delete propagation, and REST controller error mapping.
- [ ] **Step 2:** Run `.\mvnw.cmd test` -> verify RED.
- [ ] **Step 3:** Implement DTOs, repository, HTTP clients, orchestrator, controller, static web UI (`index.html`, `styles.css`, `app.js`), and `Dockerfile`.
- [ ] **Step 4:** Run `.\mvnw.cmd test` -> verify GREEN (all tests pass).
- [ ] **Step 5:** Commit `gateway-java`.

---

### Task 4: Docker Compose, Documentation & Final Verification

**Files:**
- Create: `docker-compose.yml`, `README.md`

- [ ] **Step 1:** Write `docker-compose.yml` wiring all 3 services with persistent volumes (`gateway_data`, `rust_index_data`), healthchecks, `.env` injection into `ai-python`, and internal service URLs.
- [ ] **Step 2:** Write `README.md` with architecture diagram, `.env` setup, Docker Compose quickstart, native dev commands, and `curl` examples.
- [ ] **Step 3:** Run full verification across all available toolchains (`uv run pytest`, `.\mvnw.cmd test`, `git status` ensuring `.env` is ignored and untracked) + fresh-context code review subagent.
- [ ] **Step 4:** Commit final orchestration and docs.
