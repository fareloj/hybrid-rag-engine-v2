# Hybrid RAG Engine v2 — Usage Guide

This guide covers everything needed to run, configure, secure, integrate with, back up, and develop **Hybrid RAG Engine v2**.

- [1. Overview and architecture](#1-overview-and-architecture)
- [2. Requirements](#2-requirements)
- [3. Quick start without `.env`](#3-quick-start-without-env)
- [4. Using published GHCR images](#4-using-published-ghcr-images)
- [5. Demo mode vs real AI](#5-demo-mode-vs-real-ai)
- [6. `/v1` API reference](#6-v1-api-reference)
- [7. Legacy `/api` and UI compatibility](#7-legacy-api-and-ui-compatibility)
- [8. Authentication and exposure](#8-authentication-and-exposure)
- [9. Limits, rate limits, and validation](#9-limits-rate-limits-and-validation)
- [10. Configuration reference](#10-configuration-reference)
- [11. Persistence, backup, and restore](#11-persistence-backup-and-restore)
- [12. Development and testing](#12-development-and-testing)
- [13. Troubleshooting](#13-troubleshooting)
- [14. License](#14-license)

## 1. Overview and architecture

Hybrid RAG Engine v2 is a polyglot Retrieval-Augmented Generation system built without black-box RAG frameworks. Each service owns one part of the pipeline:

```text
Browser / REST client
        │  HTTP :8080 (only published port, loopback by default)
        ▼
┌─────────────────────────────────────────────────────┐
│ gateway-java  (Java 21 + Spring Boot + H2)          │
│ /v1 API · legacy /api · web UI · auth · limits      │
│ metadata volume: gateway_data                       │
└───────────────┬───────────────────────┬─────────────┘
                │ HTTP/JSON (internal)  │ HTTP/JSON (internal)
                ▼ :8001                 ▼ :8002
┌───────────────────────────┐  ┌─────────────────────────────┐
│ ai-python (FastAPI + uv)  │  │ engine-rust (Rust + Axum)   │
│ parse · embed · generate  │  │ chunk · Cosine + BM25 + RRF │
│ demo mode or external AI  │  │ index volume: rust_index_data│
└───────────────────────────┘  └─────────────────────────────┘
```

| Service | Runtime | Responsibilities |
| --- | --- | --- |
| `gateway-java` | Java 21 / Spring Boot 3 / H2 | Public HTTP surface (`/v1`, legacy `/api`, UI `/`), orchestration, staging/upsert, auth/exposure guards, body limits, rate limits, RFC 9457 errors, document metadata. |
| `ai-python` | Python 3.12 / FastAPI / uv | Document parsing (`.pdf`, `.md`, `.txt`; images via external vision model), batched embeddings, grounded answer generation with citations, offline demo mode. |
| `engine-rust` | Rust 1.85 / Axum | Unicode-safe sliding-window chunker, exact cosine similarity, Okapi BM25, Reciprocal Rank Fusion, document filtering, atomic disk persistence. |

Only `gateway-java` publishes a host port. `ai-python` (`8001`) and `engine-rust` (`8002`) are reachable only on the internal Compose network.

Data flow:

1. **Ingest:** parse (`ai-python`) → chunk (`engine-rust`) → embed (`ai-python`) → index (`engine-rust`) → metadata (`gateway-java` H2).
2. **Query:** embed the question (unless `mode=bm25`) → hybrid search (`engine-rust`) → grounded generation with citations (`ai-python`) → lean `/v1` response.

## 2. Requirements

- Docker Desktop or Docker Engine with Docker Compose v2 for the full stack.
- Optional for local development: Java 21, Python 3.12 with `uv`, Rust 1.85 (`cargo`).
- No API keys and no `.env` are required to run in demo mode.

## 3. Quick start without `.env`

From the repository root:

```bash
docker compose up -d --wait
```

- The release `compose.yaml` pulls the public multi-arch images from GHCR (`ghcr.io/fareloj/hybrid-rag-engine-v2-{gateway-java,ai-python,engine-rust}`).
- To build locally without pulling anything from a registry, use the overlay:

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d --build --wait
```

- `compose.dev.yaml` adds local `build:` contexts and dev image tags as a guaranteed offline/local-build fallback.
- No `.env` is read or required: `AI_MODE` defaults to `auto`, and with no provider keys the AI service starts in demo mode.
- `gateway-java` is published at `127.0.0.1:8080` by default. `ai-python` and `engine-rust` are not published.

Verify the stack:

```bash
curl http://localhost:8080/healthz
# {"status":"ok"}

curl http://localhost:8080/v1/health
# {"status":"ok","documents":0,"chunks":0}
```

Open the web UI at **http://localhost:8080** and the OpenAPI 3.1.1 contract at **http://localhost:8080/v1/openapi.yaml**.

Run the end-to-end smoke test (health, ingest, query, read, delete):

```bash
# Linux / macOS / Git Bash
bash scripts/smoke.sh
```

```powershell
# Windows PowerShell
.\scripts\smoke.ps1
```

Both scripts accept `RAG_BASE_URL` (default `http://localhost:8080`) and optional `RAG_API_KEY` (sent as `Authorization: Bearer`, never printed). On Windows PowerShell 5.1, `curl` is an alias for `Invoke-WebRequest`; use `curl.exe` or `Invoke-RestMethod`.

Try ingest and query manually:

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{"text":"Warranty policy: the warranty period is 12 months for all products.","filename":"faq.md","doc_id":"faq"}'
# 201 {"doc_id":"faq","filename":"faq.md","status":"ready","chunks":1,"created":true}

curl -X POST http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question":"What is the warranty period?","top_k":5,"mode":"hybrid"}'
```

Stop the stack with `docker compose -f compose.yaml -f compose.dev.yaml down` or add `-v` to delete the data volumes as well (this permanently deletes metadata and the index).

## 4. Using published GHCR images

The release workflow [`.github/workflows/release.yml`](../.github/workflows/release.yml) runs on tags matching `v*`. It builds and publishes three multi-arch images (`linux/amd64`, `linux/arm64`) with tags `<version without v>` and `sha-<7>`:

```text
ghcr.io/<owner>/hybrid-rag-engine-v2-gateway-java
ghcr.io/<owner>/hybrid-rag-engine-v2-ai-python
ghcr.io/<owner>/hybrid-rag-engine-v2-engine-rust
```

`<owner>` is the GitHub repository owner in lowercase. This repository publishes `v0.1.0` (and later `v*` tags) as public packages; in a fork, publish a tag such as `v0.1.0` and make the packages public for anonymous pulls (if they stay private, run `docker login ghcr.io` before pulling).

The release [`compose.yaml`](../compose.yaml) uses:

```yaml
image: ${RAGV2_IMAGE_PREFIX:-ghcr.io/fareloj}/hybrid-rag-engine-v2-<service>:${RAGV2_VERSION:-0.1.0}
```

The default prefix is `ghcr.io/fareloj`, so `docker compose up -d --wait` works after the images are published and public. To use a fork or custom registry, override `RAGV2_IMAGE_PREFIX`; use `RAGV2_VERSION` if the tag is not `v0.1.0`:

```bash
# Bash / Linux / macOS / Git Bash
RAGV2_IMAGE_PREFIX=ghcr.io/<your-owner> docker compose up -d --wait
# Example for a different version:
RAGV2_IMAGE_PREFIX=ghcr.io/<your-owner> RAGV2_VERSION=0.2.0 docker compose up -d --wait
```

```powershell
# PowerShell
$env:RAGV2_IMAGE_PREFIX = 'ghcr.io/<your-owner>'
docker compose up -d --wait
```

If the images are not available in your registry, use the local-build fallback from section 3:

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d --build --wait
```

Other release options:

- `RAGV2_SOURCE_URL` overrides the OCI `org.opencontainers.image.source` label at build time (also available as a build arg in `compose.dev.yaml`).
- Container resource limits are configurable with `AI_PYTHON_CPUS`, `AI_PYTHON_MEMORY_LIMIT`, `ENGINE_RUST_CPUS`, `ENGINE_RUST_MEMORY_LIMIT`, `GATEWAY_JAVA_CPUS`, and `GATEWAY_JAVA_MEMORY_LIMIT` (defaults: 1.0 CPU / 512m, 1.0 CPU / 512m, 1.0 CPU / 768m).

## 5. Demo mode vs real AI

The `.env` file is **optional**. `compose.yaml` explicitly interpolates the provider variables, so copying [`.env.example`](../.env.example) to `.env` without editing anything keeps the demo-ready configuration. Copying `.env.example` does not change the image prefix: `RAGV2_IMAGE_PREFIX` stays commented and the Compose default remains `ghcr.io/fareloj`; define it in the shell or uncomment it in `.env` to use a fork/custom registry.

### AI mode selection

| `AI_MODE` | Behavior |
| --- | --- |
| `auto` (default) | External mode if any provider key (`LLM_API_KEY`, `EMBEDDING_API_KEY`, or `OPENCODE_GO_KEY`) is non-empty; otherwise demo. |
| `demo` | Force offline demo mode even if keys are present. |
| `external` | Require a provider key; missing keys return `503` on embed/generate and image parsing. No silent fallback. |

An invalid `AI_MODE` fails at startup.

### Demo mode

- Embeddings: deterministic, L2-normalized 384-dimensional token-hash vectors, model `demo-embedding-384`.
- Answers: extractive snippets from the most relevant chunks, with inline `[n]` citations, model `demo-extractive`, and the prefix `[DEMO extractive, no LLM]`.
- No network calls are made; no HTTP client is created.
- Images are not supported in demo: `ai-python` (`POST /parse`) returns `501`; through `/v1/ingest` the gateway exposes this as `502 upstream_unavailable`, while the legacy `/api` preserves the `501`. The UI shows `Python AI: DEMO (extractive)`.
- Demo embeddings are a token hash, not a semantic production model; answers are extracts, not LLM-generated text.
- If no documents exist or search returns zero hits, `/v1/query` returns `200` with a fallback answer, `model: null`, and `sources: []`.

### Real AI providers

Copy `.env.example` to `.env`, uncomment **one** provider block, set your key, and restart with the same Compose command you used (include `-f compose.dev.yaml` if you use the local-build fallback). Never commit `.env`.

1. **OpenCode Go Inference API:** `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`.
2. **Generic OpenAI-compatible provider (OpenAI, Gemini, OpenRouter, Groq):** `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL`. Generic variables take precedence over `OPENCODE_*`.
3. **Ollama (local):** not bundled; run it separately and keep it reachable from the container (for example `http://host.docker.internal:11434/v1/...`). The client requires a non-empty `LLM_API_KEY` (for example `ollama`) to select external mode.

Optional tuning: `EMBED_BATCH_SIZE` (default `32`), `CHUNK_SIZE` (default `800` characters), `CHUNK_OVERLAP` (default `120` characters).

### Switching modes and embedding dimensions

The Rust index persists the embedding dimension in `rust_index_data`, and metadata lives in `gateway_data`. Switching demo ↔ external, changing to a provider with a different embedding dimension (for example Gemini), or reusing old volumes causes `409 conflict` (`Embedding dimension mismatch`). To start over, remove both volumes and start again:

```bash
docker compose down -v
# include "-f compose.yaml -f compose.dev.yaml" if using the dev overlay
```

This deletes documents and the index. Back up first if needed (section 11).

## 6. `/v1` API reference

Base URL: `http://localhost:8080`. JSON fields are `snake_case`. The static contract at `/v1/openapi.yaml` is authoritative for schemas and status codes.

Public endpoints: `GET /healthz`, `GET /v1/health`, `GET /v1/openapi.yaml`, `GET /api/health`, and the static UI (`/`, `/app.js`, `/styles.css`). Data endpoints under `/v1/**` and `/api/**` are protected when authentication is enabled.

### Request and response conventions

- `POST /v1/ingest`, `POST /v1/query`, and document endpoints accept optional auth via `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`.
- `X-Request-Id` is accepted when it matches `[A-Za-z0-9._-]{1,64}`; otherwise the gateway generates a UUID. It is echoed in responses and included in Problem Details and logs.
- API responses include `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, and `Referrer-Policy: no-referrer`. No CORS headers are sent.
- Errors use RFC 9457 `application/problem+json`:

```json
{
  "type": "https://ragv2.local/problems/validation-error",
  "title": "Bad Request",
  "status": 400,
  "detail": "Human-readable sanitized message.",
  "code": "validation_error",
  "request_id": "req-123",
  "instance": "/v1/ingest"
}
```

Provider errors, stack traces, SQL, internal hosts/URLs, and keys are never exposed on `/v1`.

### Endpoints

| Method and path | Purpose |
| --- | --- |
| `GET /healthz` | Liveness: `{"status":"ok"}`. |
| `GET /v1/health` | Minimal aggregate health: `{status, documents, chunks}`; `200` when healthy, `503` with `status: "degraded"` otherwise. |
| `POST /v1/ingest` | Ingest text via JSON or a file via multipart; creates (`201`) or replaces (`200`) by `doc_id`. |
| `POST /v1/query` | Synchronous retrieval-augmented answer with cited sources. |
| `GET /v1/documents` | List document metadata (newest first); lowercase status (`ready`, `processing`, `failed`), no `error_message`. |
| `GET /v1/documents/{doc_id}` | Get one document; `404` when missing. |
| `DELETE /v1/documents/{doc_id}` | Delete a document and its chunks; `204` on success, `404` when missing. |
| `GET /v1/openapi.yaml` | Static OpenAPI 3.1.1 YAML contract. |

### `POST /v1/ingest`

JSON body:

```json
{
  "text": "Warranty policy: the warranty period is 12 months for all products.",
  "filename": "faq.md",
  "doc_id": "faq"
}
```

- `text` is required, UTF-8, non-empty/non-blank, up to 20 MiB, and must not contain NUL bytes.
- `filename` is optional; defaults to `notes.md`; JSON ingest accepts `.md` or `.txt` only, up to 255 characters, with no path separators, NUL, or control characters.
- `doc_id` is optional; when supplied it must match `^[A-Za-z0-9._-]{1,64}$` and must not be `.` or `..`. When omitted, a UUID is generated.
- Unknown fields, including `url` and `callback_url`, are rejected with `400 validation_error`.

Multipart body (`multipart/form-data`):

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -F "file=@README.md" \
  -F "doc_id=readme"
```

- `file` is required and accepts `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`; `doc_id` is optional.
- PDF requires `%PDF-`; PNG, JPEG (`FF D8 FF`), and WebP (`RIFF....WEBP`) magic bytes are validated. `.md`/`.txt` must be valid UTF-8 without NUL bytes.
- Multipart requests are limited to 25 MiB; files to 20 MiB.

Response (`201` new, `200` existing replacement):

```json
{
  "doc_id": "faq",
  "filename": "faq.md",
  "status": "ready",
  "chunks": 1,
  "created": true
}
```

Upsert staging and concurrency:

- Ingestion is serialized per `doc_id`. A replacement stages parse → chunk → embed → index before updating the metadata row. If any stage fails, the previous READY metadata and Rust chunks/chunks index remain intact.
- A new document that fails is marked `FAILED` and its partial index entry is removed.
- By default only one ingest runs at a time (`RAG_MAX_CONCURRENT_INGESTS=1`); concurrent ingest attempts return `503 service_unavailable` with `Retry-After: 1`.
- Documents producing more than `RAG_MAX_CHUNKS_PER_DOC` chunks (default `1000`) return `413 payload_too_large`.

### `POST /v1/query`

Request:

```json
{
  "question": "What is the warranty period?",
  "top_k": 5,
  "mode": "hybrid",
  "doc_ids": ["faq"]
}
```

- `question` is required, non-blank, and 1–4000 characters.
- `top_k` defaults to `5`; values outside `1..20` are clamped (never a `400`).
- `mode` is `hybrid` (default), `vector`, or `bm25`. `bm25` skips embedding generation.
- `doc_ids` is an optional retrieval filter (up to 100 ids, each ≤64 characters). It is **not** an authorization boundary.
- Unknown fields are rejected with `400 validation_error`.

Response:

```json
{
  "answer": "Warranty policy: the warranty period is 12 months for all products. [1]",
  "model": "demo-extractive",
  "mode": "hybrid",
  "sources": [
    {
      "citation_id": 1,
      "doc_id": "faq",
      "filename": "faq.md",
      "chunk_index": 0,
      "snippet": "Warranty policy: the warranty period is 12 months for all products.",
      "score": 0.032
    }
  ]
}
```

With zero hits, `/v1/query` returns `200` with the fallback answer, `model: null`, and `sources: []`. Provider errors on `/v1` are sanitized into `502 upstream_unavailable` (or `503 service_unavailable` with `Retry-After: 1` for upstream rate limiting/availability issues).

### Error codes

| Status | `code` | Meaning |
| --- | --- | --- |
| `400` | `validation_error` | Malformed JSON, unknown field (including `url`/`callback_url`), invalid `doc_id`/filename, blank/oversized question, too many `doc_ids`, or invalid `mode`. |
| `401` | `unauthorized` | Missing or invalid API key; includes `WWW-Authenticate: Bearer realm="ragv2"`. |
| `403` | `forbidden_host` / `forbidden_origin` | Local-exposure `Host` allowlist or same-origin `Origin` check failed. |
| `404` | `not_found` | Unknown route or document. |
| `405` | `method_not_allowed` | Unsupported method for the route; includes `Allow`. |
| `409` | `conflict` | Embedding dimension mismatch with the existing index. |
| `413` | `payload_too_large` | Body/file over limit, chunk cap exceeded, or multipart request over 25 MiB. |
| `415` | `unsupported_media_type` | Unsupported `Content-Type` or multipart file extension. |
| `422` | `unprocessable_entity` | File magic bytes do not match its extension, NUL bytes, or invalid UTF-8. |
| `429` | `rate_limited` | Rate limit exceeded; includes `Retry-After`. |
| `500` | `internal_error` | Unexpected error (sanitized detail only). |
| `502` | `upstream_unavailable` | An upstream service failed (sanitized). |
| `503` | `service_unavailable` | Ingest concurrency busy or upstream temporarily unavailable; includes `Retry-After`. |

## 7. Legacy `/api` and UI compatibility

The legacy `/api` contract and the built-in web UI are preserved for compatibility; the UI continues to use `/api`. Prefer `/v1` for new integrations.

| Area | Endpoints | Notes |
| --- | --- | --- |
| `/v1` (public contract) | `GET /v1/health`, `POST /v1/ingest`, `POST /v1/query`, `GET /v1/documents`, `GET/DELETE /v1/documents/{doc_id}`, `GET /v1/openapi.yaml` | `snake_case`, strict validation, RFC 9457 errors, `X-Request-Id`, security headers, lean responses. |
| `/api` (legacy/UI) | `GET /api/health`, `GET /api/documents`, `POST /api/documents` (multipart), `DELETE /api/documents/{docId}` (always `204`), `POST /api/query` | Uppercase statuses, exposes `error_message`, preserves upstream `detail`/`service` fields and legacy status mapping. |

Legacy examples:

```bash
# Sanitized aggregate health
curl http://localhost:8080/api/health

# Upload a document (.pdf, .md, .txt, .png, .jpg, .jpeg, .webp)
curl -X POST http://localhost:8080/api/documents -F "file=@README.md"

# Hybrid query (Cosine + BM25 + RRF)
curl -X POST http://localhost:8080/api/query \
  -H "Content-Type: application/json" \
  -d '{"question":"What is the warranty period?","top_k":5,"mode":"hybrid"}'
```

When `RAG_API_KEY` is configured, add `-H "Authorization: Bearer $RAG_API_KEY"` or enter the key in the UI's **API key** field. The UI stores the key only in the tab's `sessionStorage` and sends it in `Authorization: Bearer`; it never appears in URLs or logs.

`/api/health` returns sanitized fields only: `status`, `gateway {status, documents_in_db}`, `ai_python {status, api_key_configured, mode}`, and `engine_rust {status, document_count, chunk_count, embedding_dim}` (no URLs, models, or raw errors). It returns `200` only when both upstreams are `ok`, otherwise `503` with `status: "degraded"`.

Legacy `/api` error responses preserve the legacy `detail` and `service` fields additively while still using Problem Details JSON.

## 8. Authentication and exposure

By default the gateway binds to loopback: `GATEWAY_BIND=127.0.0.1` (Compose maps it to `RAG_EXPOSURE`). Local loopback without a key works for demos.

To expose the gateway on another interface, use a valid key (32–256 characters, no whitespace or control characters):

```bash
GATEWAY_BIND=0.0.0.0 RAG_API_KEY=$(openssl rand -hex 32) docker compose up -d --wait
```

In PowerShell, set `$env:GATEWAY_BIND="0.0.0.0"` and `$env:RAG_API_KEY="..."` before starting, or put them in `.env` (never commit `.env`).

| `RAG_AUTH_MODE` | Behavior |
| --- | --- |
| `auto` (default) | Loopback with no key: auth not required. Any configured key: auth required. Non-loopback exposure (`RAG_EXPOSURE` not loopback) without a valid key: **startup fails closed**. |
| `api_key` | Always require a valid key, even on loopback; missing key fails at startup. |
| `off` | Explicitly disables auth; logs a warning. Use only in trusted local development. |

Key handling and rotation:

- `RAG_API_KEY` and optional `RAG_API_KEY_PREVIOUS` must be 32–256 characters with no whitespace/control characters; keys are compared by SHA-256 in constant time.
- During rotation, set the new key in `RAG_API_KEY` and the old one in `RAG_API_KEY_PREVIOUS`; both work until clients migrate, then remove `RAG_API_KEY_PREVIOUS`.
- Send `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`. If both are sent, Bearer wins. Keys in query strings are ignored/rejected.
- `RAG_API_KEY` is injected only into `gateway-java`; it is never passed to `ai-python` or `engine-rust`.

Additional guards and hardening:

- In local exposure, `Host` must match `RAG_ALLOWED_HOSTS` (default `localhost,127.0.0.1,[::1],gateway-java,host.docker.internal`); otherwise `403 forbidden_host`. If an `Origin` header is present, it must equal the request's same `scheme://Host`; otherwise `403 forbidden_origin`. No CORS headers are emitted.
- Public exposure should sit behind a TLS reverse proxy that forwards the API key or terminates TLS and restricts access. The gateway itself does not terminate TLS.
- `/api/health` and `/healthz` are public for container health checks and are sanitized.
- Error bodies and health responses never include stack traces, SQL, internal URLs/hosts, class names, models, or provider billing messages on `/v1`.

## 9. Limits, rate limits, and validation

Default limits (configurable in `.env` / Compose):

| Limit | Default | Environment variable |
| --- | --- | --- |
| File/text size | 20 MiB (20,971,520 bytes) | `RAG_MAX_FILE_BYTES` |
| Multipart request size | 25 MiB | `spring.servlet.multipart.max-request-size` (Spring config; fixed in `application.yml`) |
| Ingest JSON body | 21 MiB (22,020,096 bytes) | `RAG_MAX_INGEST_JSON_BYTES` |
| Query/control JSON body | 64 KiB | `RAG_MAX_JSON_BYTES` |
| Chunks per document | 1000 (excess → `413`) | `RAG_MAX_CHUNKS_PER_DOC` |
| Question length | 4000 characters | `RAG_MAX_QUERY_CHARS` |
| `doc_ids` filter | 100 items, each ≤64 chars | `RAG_MAX_DOC_IDS` |
| Concurrent ingests | 1 (busy → `503` + `Retry-After: 1`) | `RAG_MAX_CONCURRENT_INGESTS` |
| Query rate limit | 60/min per client | `RAG_RATE_LIMIT_QUERY_PER_MINUTE` |
| Ingest rate limit | 10/min per client | `RAG_RATE_LIMIT_INGEST_PER_MINUTE` |
| Failed auth limit | 30/min per client | `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE` |

Rate limits use in-memory token buckets keyed by key hash or client address; they reset when the gateway restarts. Exceeding a limit returns `429 rate_limited` with `Retry-After`.

Validation highlights:

- `doc_id`: `^[A-Za-z0-9._-]{1,64}$`; `.` and `..` rejected.
- JSON ingest filename: `.md`/`.txt` only, default `notes.md`, ≤255 characters, no path separators/NUL/control characters.
- Multipart filenames: path components stripped/sanitized; extension allowlist `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`; magic bytes verified for PDF/PNG/JPEG/WebP; text validated as UTF-8 without NUL.
- Query `top_k` is clamped to `1..20` (not an error); invalid `mode` is `400`.
- Unknown JSON fields (including `url`, `callback_url`, and similar) are rejected with `400 validation_error`. URL ingestion, webhooks/callbacks, and CORS are out of scope for this version.
- Single-tenant deployment: one `RAG_API_KEY` grants access to all documents; `doc_ids` is only a retrieval filter, not per-user authorization.

## 10. Configuration reference

All variables are optional unless noted. `.env` is read by Docker Compose at the repository root; never commit `.env`. `.env.example` contains the full template with commented provider blocks.

### AI mode and providers (`ai-python`)

- `AI_MODE=auto|demo|external` (default `auto`).
- OpenCode Go: `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`.
- Generic: `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL`.
- Ollama: run separately; set `LLM_API_KEY` (e.g. `ollama`), `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_URL`, `EMBEDDING_MODEL`.
- Batching/chunking: `EMBED_BATCH_SIZE=32`, `CHUNK_SIZE=800`, `CHUNK_OVERLAP=120`.

### Gateway binding, auth, limits

- `GATEWAY_BIND=127.0.0.1`, `GATEWAY_PORT=8080`; Compose maps `GATEWAY_BIND` to `RAG_EXPOSURE`.
- `RAG_AUTH_MODE=auto`, `RAG_API_KEY`, `RAG_API_KEY_PREVIOUS`, `RAG_ALLOWED_HOSTS`.
- `RAG_MAX_FILE_BYTES`, `RAG_MAX_CHUNKS_PER_DOC`, `RAG_MAX_QUERY_CHARS`, `RAG_MAX_JSON_BYTES`, `RAG_MAX_INGEST_JSON_BYTES`, `RAG_MAX_DOC_IDS`, `RAG_MAX_CONCURRENT_INGESTS`.
- `RAG_RATE_LIMIT_QUERY_PER_MINUTE`, `RAG_RATE_LIMIT_INGEST_PER_MINUTE`, `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE`.

### Images and resources

- `RAGV2_IMAGE_PREFIX` (default `ghcr.io/fareloj`; override for a fork/custom registry), `RAGV2_VERSION` (default `0.1.0`), `RAGV2_SOURCE_URL`.
- `AI_PYTHON_CPUS`, `AI_PYTHON_MEMORY_LIMIT`, `ENGINE_RUST_CPUS`, `ENGINE_RUST_MEMORY_LIMIT`, `GATEWAY_JAVA_CPUS`, `GATEWAY_JAVA_MEMORY_LIMIT`.

## 11. Persistence, backup, and restore

Two named volumes hold all state and must be backed up and restored **together**:

- `gateway_data` → `/data` in `gateway-java` (H2 metadata)
- `rust_index_data` → `/data` in `engine-rust` (`index.json`)

Compose prefixes logical volume names with the project name (by default the repository folder name). For a folder named `ragv2`, the usual names are `ragv2_gateway_data` and `ragv2_rust_index_data`. Confirm actual names with:

```bash
docker volume ls --filter name=ragv2
```

If your project name differs (for example due to the folder name or `-p` / `COMPOSE_PROJECT_NAME`), substitute the names in the commands below. `docker compose config --volumes` lists only logical names, without the prefix.

Consistent backup (with the stack stopped):

```bash
docker compose stop

docker run --rm \
  -v ragv2_gateway_data:/data \
  -v "$PWD":/backup \
  alpine tar czf /backup/ragv2-gateway-data.tgz -C /data .

docker run --rm \
  -v ragv2_rust_index_data:/data \
  -v "$PWD":/backup \
  alpine tar czf /backup/ragv2-rust-index-data.tgz -C /data .

docker compose start
```

Restore (replaces current volume contents):

```bash
docker compose stop

docker run --rm -v ragv2_gateway_data:/data -v "$PWD":/backup \
  alpine sh -c "tar xzf /backup/ragv2-gateway-data.tgz -C /data"

docker run --rm -v ragv2_rust_index_data:/data -v "$PWD":/backup \
  alpine sh -c "tar xzf /backup/ragv2-rust-index-data.tgz -C /data"

docker compose start
```

In PowerShell, replace `"$PWD"` with `"${PWD}"` and adjust volume names if your project name differs. Include the `compose.dev.yaml` overlay in Compose commands if you use the local-build fallback. Store backups outside the repository and never copy `.env` to public places.

## 12. Development and testing

Test commands:

```bash
# Python (ai-python)
cd ai-python
OPENCODE_SESSION_ID= UV_OFFLINE=1 uv run --frozen pytest -v
```

```powershell
# Python on Windows PowerShell
cd ai-python
$env:OPENCODE_SESSION_ID = $null
$env:UV_OFFLINE = "1"
uv run --frozen pytest -v
```

```bash
# Java (gateway-java)
cd gateway-java
.\mvnw.cmd test        # Windows
mvn -B test            # Linux/macOS with Maven installed
```

```bash
# Rust (engine-rust)
cd engine-rust
cargo test --locked
```

Without Rust installed locally, use the Docker fallback (downloads crates unless cached):

```bash
# Bash/Linux/macOS/Git Bash
docker run --rm -v "$PWD/engine-rust:/app" -w /app rust:1.85-slim cargo test --locked
```

```powershell
# PowerShell
docker run --rm -v "${PWD}\engine-rust:/app" -w /app rust:1.85-slim cargo test --locked
```

Benchmark the running stack (public `/v1` path, demo mode, standard library only):

```bash
# Harness tests
python -m unittest discover -s scripts -p "test_benchmark.py" -v

# Benchmark against a running gateway; see docs/BENCHMARKS.md for rate-limit overrides and environment details
python scripts/benchmark.py --base-url http://localhost:8080 \
  --docs 24 --requests 200 --concurrency 1,8,32 \
  --json-out docs/benchmarks/v0.1.0-demo-local.json
```

The default gateway limits (60 queries/min, 10 ingests/min) will return `429` under benchmark load; use the benchmark-only overrides documented in [BENCHMARKS.md](BENCHMARKS.md).

CI and release:

- `.github/workflows/ci.yml` runs all three test suites, benchmark harness tests, validates `compose.yaml`/`compose.dev.yaml` without `.env`, and executes a demo-mode Docker smoke test with the local-build overlay.
- `.github/workflows/release.yml` runs on tags `v*` and publishes the three multi-arch images to GHCR with `<version>` and `sha-<7>` tags.

Local Docker usage without `.env`: always pass `-f compose.yaml -f compose.dev.yaml` when building locally; `docker compose config` works without a `.env` file.

## 13. Troubleshooting

- **Gateway not ready:** check `docker compose ps` and `docker compose logs gateway-java ai-python engine-rust`; wait for health checks (gateway `start_period` is 30s).
- **`401 unauthorized`:** set `RAG_API_KEY` as `Authorization: Bearer <key>` or `X-API-Key: <key>`; never append it to the URL. In the UI, enter it in the API key field.
- **`403 forbidden_host` / `forbidden_origin`:** you are using a custom hostname or origin in local mode; add it to `RAG_ALLOWED_HOSTS` or use `GATEWAY_BIND=0.0.0.0` with a valid key for non-loopback access.
- **`409 conflict` / `Embedding dimension mismatch`:** you switched demo ↔ external or changed providers with a different embedding dimension on existing volumes. Back up if needed, run `docker compose down -v` (with the dev overlay if used), and start again.
- **Images fail in demo mode:** image parsing requires an external vision-capable provider; demo returns `501` from `ai-python` and `/v1/ingest` maps it to `502 upstream_unavailable`.
- **`502 upstream_unavailable` / `503 service_unavailable`:** check service logs and provider credentials/URLs; `/v1` intentionally hides provider details. For `503` with `Retry-After: 1`, an ingest is already running (default concurrency is 1) or an upstream is rate limited/unavailable.
- **`413 payload_too_large`:** check file/text size (20 MiB), ingest JSON size (21 MiB), multipart request (25 MiB), or chunk count (`RAG_MAX_CHUNKS_PER_DOC`, default 1000).
- **`422 unprocessable_entity`:** file bytes do not match its extension/magic bytes, text contains NUL, or text is not valid UTF-8.
- **Windows `curl` looks wrong:** PowerShell 5.1 aliases `curl` to `Invoke-WebRequest`; use `curl.exe` or `Invoke-RestMethod`.
- **GHCR pull fails:** make sure the `v*` tag was published, use the correct `RAGV2_IMAGE_PREFIX` (default `ghcr.io/fareloj`), and make packages public or run `docker login ghcr.io`. Otherwise use the local-build overlay.
- **Port already in use:** set `GATEWAY_PORT` (for example `8081`) and restart.

## 14. License

Hybrid RAG Engine v2 is distributed under the **MIT License**. See [LICENSE](../LICENSE).
