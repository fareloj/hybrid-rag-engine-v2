# Design Document: Hybrid 3-Service RAG (Java + Python + Rust)

**Date:** 2026-12-17
**Status:** Approved (user directed implementation in `C:\RAGv2`)
**Project Directory:** `C:\RAGv2`

---

## 1. Intent & Why

Build a Retrieval-Augmented Generation (RAG) system from scratch as an exploratory, hands-on engineering project using a **hybrid 3-service architecture** where **Java**, **Python**, and **Rust** each handle the part of the pipeline where they excel.

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- End-to-end RAG over local uploaded documents (`.pdf`, `.md`, `.txt`): parse -> chunk -> embed -> index -> hybrid search -> grounded LLM answer with inline citations `[1]`, `[2]`.
- Meaningful 3-language division of labor:
  - **`gateway-java` (Java 21/25 + Spring Boot + Maven):** Public REST API, service orchestration, file-backed metadata DB (H2), per-service latency telemetry, and minimalist built-in web UI (`/`).
  - **`ai-python` (Python 3.12 + `uv` + FastAPI):** Document text extraction (`.pdf`, `.md`, `.txt`), batched embedding calls, and grounded chat completion calls against external OpenAI-compatible APIs (natively reading `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL` as well as generic `LLM_*`/`EMBEDDING_*` overrides).
  - **`engine-rust` (Rust + Axum):** Unicode-aware sliding-window chunker + exact dense cosine similarity + Okapi BM25 lexical search + Reciprocal Rank Fusion (RRF) + atomic disk persistence.
- Single-command startup via `docker compose up --build`, with native local execution supported for every service.
- Automated unit and integration tests for all 3 services using mocked upstream HTTP calls (no live API spend during tests).

### Non-Goals (v1)
- Authentication, multi-tenancy, RBAC.
- Approximate nearest neighbors (HNSW) or distributed vector sharding.
- OCR for scanned/image-only PDFs, DOCX/XLSX/audio/video.
- Persistent multi-turn chat history DB, SSE streaming.
- 4th external database container.

### Anti-Goals
- Artificial/proxy-only services.
- Heavy black-box RAG frameworks (`LangChain`, `LlamaIndex`, `Spring AI`, `LangChain4j`).
- Logging, printing, or committing `.env` / API keys.

---

## 3. Environment & Configuration

- `C:\RAGv2\.env` (gitignored, never printed or committed) provides:
  - `OPENCODE_GO_KEY`
  - `ENDPOINT_OPENCODE` (`https://opencode.ai/inference/openai/v1/embeddings`)
  - `ENDPOINT_TEXT_OPENCODE` (`https://opencode.ai/inference/openai/v1/chat/completions`)
  - `EMBEDDING` (`gemini-embedding-2`)
  - `TEXT_MODEL` (`deepseek-v4.1-flash`)
- Generic overrides (`LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL`) take precedence when set, enabling instant switching to Gemini, OpenAI, OpenRouter, Groq, or Ollama.

---

## 4. Service Contracts (HTTP/JSON)

### `ai-python` (`:8001`)
- `GET /health` -> `{ "status": "ok", "api_key_configured": bool, "embedding_model": str, "text_model": str, "embedding_url": str, "chat_url": str }`
- `POST /parse` (`multipart/form-data`, field `file`) -> `{ "filename": str, "text": str, "char_count": int, "page_count": int | null }` (415 unsupported extension, 422 empty/unextractable text)
- `POST /embed` (`{ "texts": str[] }`) -> `{ "vectors": float[][], "model": str, "dim": int }` (503 if key missing; propagates upstream 402/401/429/5xx cleanly with sanitized error message)
- `POST /generate` (`{ "question": str, "chunks": [{ "citation_id": int, "filename": str, "text": str }] }`) -> `{ "answer": str, "model": str, "usage": dict | null }`

### `engine-rust` (`:8002`)
- `GET /health` -> `{ "status": "ok", "document_count": usize, "chunk_count": usize, "embedding_dim": usize | null }`
- `POST /chunk` (`{ "doc_id": str, "text": str, "chunk_size": usize?, "chunk_overlap": usize? }`) -> `{ "chunks": [{ "chunk_id": str, "index": usize, "text": str, "char_start": usize, "char_end": usize }] }`
- `POST /index` (`{ "doc_id": str, "filename": str, "dim": usize, "chunks": [{ "chunk_id": str, "index": usize, "text": str, "vector": f32[] }] }`) -> `{ "doc_id": str, "indexed_chunks": usize, "total_chunks": usize, "dim": usize }` (409 on embedding dim mismatch; 400 on invalid vector lengths or empty chunks)
- `POST /search` (`{ "query_text": str, "query_vector": f32[]?, "top_k": usize?, "mode": "hybrid"|"vector"|"bm25"?, "doc_ids": str[]? }`) -> `{ "results": [{ "chunk_id", "doc_id", "filename", "index", "text", "score", "vector_score", "bm25_score" }] }`
- `DELETE /documents/{doc_id}` -> `{ "doc_id": str, "removed_chunks": usize }`

### `gateway-java` (`:8080`)
- `GET /` -> Static minimalist web UI
- `GET /api/health` -> Aggregated status of gateway + `ai-python` + `engine-rust`
- `POST /api/documents` (`multipart/form-data`, field `file`) -> Orchestrates parse -> chunk -> embed -> index -> saves metadata (`READY` or `FAILED`), returns `201` with document record + `timings_ms`
- `GET /api/documents` -> Lists all documents newest-first
- `DELETE /api/documents/{doc_id}` -> Deletes from `engine-rust` and metadata DB, returns `204`
- `POST /api/query` (`{ "question", "top_k"?, "mode"?, "doc_ids"? }`) -> Orchestrates embed (skipped in `bm25` mode!) -> search -> generate (skipped when 0 hits), returns `{ "answer", "model", "sources", "timings_ms": { "embed", "search", "generate", "total" } }`
