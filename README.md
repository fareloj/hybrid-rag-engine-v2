# Hybrid RAG Engine v2

[![Release](https://img.shields.io/github/v/release/fareloj/hybrid-rag-engine-v2)](https://github.com/fareloj/hybrid-rag-engine-v2/releases/latest)
[![CI](https://github.com/fareloj/hybrid-rag-engine-v2/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/fareloj/hybrid-rag-engine-v2/actions/workflows/ci.yml)
[![Security](https://github.com/fareloj/hybrid-rag-engine-v2/actions/workflows/security.yml/badge.svg?branch=main)](https://github.com/fareloj/hybrid-rag-engine-v2/actions/workflows/security.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Stack](https://img.shields.io/badge/stack-Java%2021%20%C2%B7%20Python%203.12%20%C2%B7%20Rust%201.85-blue)](docs/USAGE.md#1-overview-and-architecture)
[![Docker multi-arch](https://img.shields.io/badge/GHCR-linux%2Famd64%20%2B%20linux%2Farm64-blue)](https://github.com/fareloj/hybrid-rag-engine-v2/releases/latest)

A **plug-and-play, polyglot Retrieval-Augmented Generation (RAG) engine** built from scratch with **Java**, **Python**, and **Rust**.

Ingest documents, search a hybrid index (exact cosine similarity + BM25 + RRF), and get grounded answers with citations - no API keys required to start. Docker Compose boots the full stack in demo mode, a single `.env` enables cloud AI providers, and an optional Ollama overlay adds local embeddings (guided setup scripts for Windows, macOS, and Linux).

[Quick start](#quick-start) · [Backend integration guide](docs/INTEGRATION.md) · [Detailed usage guide](docs/USAGE.md) · [Environment reference](docs/ENV_REFERENCE.md) · [MIT License](LICENSE)

## Quick start

### 0. Download the repository

```bash
git clone https://github.com/fareloj/hybrid-rag-engine-v2.git
cd hybrid-rag-engine-v2
```

Alternatively, use **Code -> Download ZIP** on the GitHub repository page, extract the archive, and open a terminal in the extracted `hybrid-rag-engine-v2` directory.

Requirements: Docker Desktop (Windows/macOS) or Docker Engine with Docker Compose v2 (Linux), with the Docker daemon running. The release images support `linux/amd64` and `linux/arm64` and use `docker compose up --wait`.

### 1. Guided setup (recommended, especially on Windows)

- **Windows:** double-click [`setup.cmd`](setup.cmd) in the repository root.
- **PowerShell:** `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1`
- **macOS / Linux:** `bash scripts/setup.sh`

The first menu option is **Quick start demo (no keys, no .env changes)**. Other options configure local Ollama embeddings or a cloud provider. The scripts check Docker, Compose, and the daemon, write or update `.env` only when needed, and start the stack.

### 2. Or start the demo manually

```bash
docker compose up -d --wait
```

Open **http://localhost:8080** in your browser. No key and no `.env` are required. For a local build without registry images, see [docs/USAGE.md](docs/USAGE.md#3-quick-start-without-env).

### 3. Verify in the web UI

The fastest check is the built-in web UI at **http://localhost:8080**: upload a document and ask a question there.

Optional health checks and the OpenAPI contract:

```bash
curl http://localhost:8080/healthz
# {"status":"ok"}

curl http://localhost:8080/v1/health
# {"status":"ok","documents":0,"chunks":0}
```

```powershell
Invoke-RestMethod http://localhost:8080/healthz
Invoke-RestMethod http://localhost:8080/v1/health
```

- Web UI: **http://localhost:8080**
- OpenAPI 3.1.1 contract: **http://localhost:8080/v1/openapi.yaml**
- End-to-end smoke test: `bash scripts/smoke.sh` or `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke.ps1` (`pwsh -NoProfile -File scripts\smoke.ps1` also works if PowerShell 7 is installed)

### 4. Ingest and query via the API

Try the web UI first; use these examples when you are ready to call the API. On Windows PowerShell 5.1, use the PowerShell block below (`curl` is an alias for `Invoke-WebRequest`; `curl.exe` is available, but join multi-line Bash commands onto one line and keep JSON quoting in mind).

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{"text":"Warranty policy: the warranty period is 12 months for all products.","filename":"faq.md","doc_id":"faq"}'
# 201 {"doc_id":"faq","filename":"faq.md","status":"ready","chunks":1,"created":true}

curl -X POST http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question":"What is the warranty period?","top_k":5,"mode":"hybrid"}'
```

```powershell
$ingest = @{
  text = "Warranty policy: the warranty period is 12 months for all products."
  filename = "faq.md"
  doc_id = "faq"
} | ConvertTo-Json

Invoke-RestMethod -Method Post -Uri "http://localhost:8080/v1/ingest" `
  -ContentType "application/json" -Body $ingest

$query = @{
  question = "What is the warranty period?"
  top_k = 5
  mode = "hybrid"
} | ConvertTo-Json

Invoke-RestMethod -Method Post -Uri "http://localhost:8080/v1/query" `
  -ContentType "application/json" -Body $query
```

Repeating `doc_id` performs a safe upsert (`200`, `created:false`); a failed replacement preserves the previous READY document. Multipart upload also works with Bash/curl (`-F "file=@README.md" -F "doc_id=readme"`) or via the web UI, supporting `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, and `.webp`.

### 5. Stop or reset

- Release-only start: `docker compose down`
- Dev-overlay start: `docker compose -f compose.yaml -f compose.dev.yaml down`
- Add `-v` only when you intentionally want to delete the data volumes (destructive: permanently deletes metadata, the index, and cached Ollama models).

## Demo mode vs real AI

- **Demo:** `AI_MODE=auto` with no provider key, or `AI_MODE=demo`. Deterministic 384-d token-hash embeddings (`demo-embedding-384`) and extractive answers prefixed with `[DEMO extractive, no LLM]`, with inline `[n]` citations and model `demo-extractive`. No network calls and no keys. Images require an external provider (`ai-python` returns `501`; `/v1/ingest` maps it to `422 unprocessable_entity`, while legacy `/api` preserves `501`). Demo embeddings are not a production semantic model.
- **Real AI:** copy the minimal [`.env.example`](.env.example) to `.env`, uncomment **one** provider block, set a key, and restart with the same compose command. Supported: OpenCode Go, any OpenAI-compatible provider, or local embeddings with Ollama (optional `compose.ollama.yaml` overlay; no embedding API key). `AI_MODE=external` without a key returns `503`; there is no silent fallback. The complete annotated settings reference (auth, CORS, metrics, limits, timeouts, jobs, image pinning, resources) is in [docs/ENV_REFERENCE.md](docs/ENV_REFERENCE.md).
- **Local embeddings with Ollama / guided setup:** the guided setup at the top of Quick start configures Qwen3-Embedding `0.6b`/`4b`/`8b` (CPU by default) and demo or cloud answers. Release images `v0.2.0+` (current `v0.3.1`) include this feature, and `--dev`/`-Dev` builds locally from source. See [Local embeddings with Ollama](docs/USAGE.md#6-local-embeddings-with-ollama) for tiers, GPU notes, and manual Compose commands.
- **Changing modes:** the Rust index persists the embedding dimension. Switching demo ↔ external, changing providers with a different dimension, or changing Ollama embedding models returns `409 conflict`; equal-dimension model switches are not auto-detected, so reset or re-ingest when switching. Reset volumes with `docker compose down -v` (this also deletes the cached Ollama models) and start again.

## Expose and protect

By default everything binds to loopback (`127.0.0.1:8080`). To expose the gateway on another interface, you **must** set a strong API key (32-256 characters, no whitespace/control characters) and, while metrics are enabled (the default), a metrics bearer token (16-256 characters; 32+ recommended) - or explicitly disable metrics with `RAG_METRICS_ENABLED=false`; otherwise the gateway fails at startup:

```bash
RAG_API_KEY=$(openssl rand -hex 32)
RAG_METRICS_TOKEN=$(openssl rand -hex 32)
GATEWAY_BIND=0.0.0.0 RAG_API_KEY="$RAG_API_KEY" RAG_METRICS_TOKEN="$RAG_METRICS_TOKEN" docker compose up -d --wait
curl -H "Authorization: Bearer $RAG_API_KEY" http://localhost:8080/v1/documents
```

In PowerShell, set `$env:RAG_API_KEY`, `$env:RAG_METRICS_TOKEN` (or `$env:RAG_METRICS_ENABLED="false"`), and `$env:GATEWAY_BIND="0.0.0.0"` before starting (or put them in `.env`; never commit `.env`). To generate random values in Windows PowerShell 5.1 or PowerShell 7:

```powershell
$keyBytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($keyBytes)
$env:RAG_API_KEY = -join ($keyBytes | ForEach-Object { $_.ToString("x2") })
$tokenBytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($tokenBytes)
$env:RAG_METRICS_TOKEN = -join ($tokenBytes | ForEach-Object { $_.ToString("x2") })
$env:GATEWAY_BIND = "0.0.0.0"
docker compose up -d --wait
```

Loopback exposure may omit `RAG_METRICS_TOKEN` while metrics are enabled; non-loopback exposure with metrics enabled requires it at startup (see [docs/USAGE.md](docs/USAGE.md#9-authentication-and-exposure)). Send API keys as `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`. Keys are never accepted in query strings. `RAG_AUTH_MODE=auto|api_key|off` controls enforcement and `RAG_API_KEY_PREVIOUS` supports rotation. Local exposure enforces a `Host`/`Origin` allowlist; cross-origin browser clients can opt in to a configurable CORS origin allowlist (`RAG_CORS_ALLOWED_ORIGINS`, disabled by default with no CORS headers). OpenAI-compatible `/v1/embeddings`, `/v1/chat/completions` (sync and SSE), and `/v1/models` endpoints plus `/v1/query` SSE streaming are available. Put public deployments behind a TLS reverse proxy.

## Why Hybrid RAG Engine v2

- **True hybrid retrieval:** exact dense cosine similarity + Okapi BM25 lexical search fused with Reciprocal Rank Fusion (RRF). The Unicode-aware chunker respects paragraph, sentence, and word boundaries.
- **Plug-and-play by default:** one Docker Compose command runs the full stack. With no `.env` and no keys, `AI_MODE=auto` starts an offline demo with deterministic 384-d embeddings and extractive cited answers.
- **External-service-ready API:** a strict `/v1` HTTP API for ingest, query, document management, and health, plus a static OpenAPI 3.1.1 contract.
- **Search controls and pagination:** optional `/v1` document metadata and query filters, weighted hybrid RRF, deterministic MMR reranking (off by default), and tenant-scoped cursor pagination with `Link`/`X-Total-Count` headers.
- **Safe defaults:** only the gateway is published (on loopback), single-key auth fails closed when exposed, limits and rate limits are built in, errors use RFC 9457 and are sanitized, and API keys never reach the AI service.
- **Built-in web UI:** upload documents, manage the index, ask questions, inspect sources, and see per-service latency at `http://localhost:8080`.
- **Clear service boundaries:** Java orchestrates API/UI/metadata, Python handles parsing/embeddings/generation, and Rust owns chunking/search/index persistence. See [Overview and architecture](docs/USAGE.md#1-overview-and-architecture).

## Benchmarks

Demo mode on the released `0.1.0` images, measured on one local Windows 11 + Docker Desktop host ([methodology, raw JSON, and scaling](docs/BENCHMARKS.md)); best observed results, not portable guarantees:

- **297 RPS** - peak hybrid query throughput at concurrency 32 (gateway 4 CPUs; 3.86× the 1-CPU default baseline)
- **5.7 ms p50** - best query latency (BM25, concurrency 1, warm cache; p95 37.1 ms)
- **50.7 docs/s** - best sequential ingest throughput (24 docs → 72 chunks; 152 chunks/s, warm repeat)

## Release notes and image sizes

- **v0.3.1 (current):** simplified first-run onboarding: guided setup first in Quick start, Windows PowerShell `Invoke-RestMethod` examples, web UI first, minimal provider starter `.env.example`, full annotated [environment reference](docs/ENV_REFERENCE.md), and review/test hardening.
- **v0.3.0:** isolated no-key demo setup with Docker daemon checks, runnable backend integration guide, scoped `/v1/ingest` parse-error mapping, configurable upstream/stream/health-probe timeouts, strict limits with `0`-unlimited query/ingest rate limits, bounded `/readyz` readiness, mode-aware `/v1/models` and demo streaming labels, validated OpenAPI contract, and fail-closed credential/endpoint pairing.
- **v0.2.0:** provider-splitting configuration, local Ollama embeddings overlay, guided setup, and reproducible benchmark harness.

Approximate first-pull download sizes for the release images, estimated from GHCR OCI manifest layer metadata for `0.2.0` on 2026-12-22 (compressed layers; unpacked disk usage is larger; `0.3.1` image sizes may differ slightly — inspect current sizes with `docker buildx imagetools inspect <image>:0.3.1`):

| Image | `linux/amd64` | `linux/arm64` |
| --- | --- | --- |
| `gateway-java` | ~95.3 MiB | ~95.0 MiB |
| `ai-python` | ~69.9 MiB | ~69.2 MiB |
| `engine-rust` | ~33.6 MiB | ~33.3 MiB |
| **Total** | **~198.8 MiB** | **~197.5 MiB** |

Allow additional disk space for unpacked images and data volumes, and several minutes on slow links. Run `docker compose pull` first if you want visible pull progress.

## Documentation and development

- **[docs/INTEGRATION.md](docs/INTEGRATION.md)** - runnable backend integration guide (auth, sync/async ingest, polling, query/SSE, OpenAI subset, retries, limits, deployment checklist).
- **[docs/USAGE.md](docs/USAGE.md)** - full guide: deployment, demo vs external AI, `/v1` and legacy `/api` references, auth/security, limits, backup/restore, tests, and troubleshooting.
- **[docs/ENV_REFERENCE.md](docs/ENV_REFERENCE.md)** - complete annotated environment reference; `.env.example` is the minimal provider starter.
- **[docs/INTERFACE_AGENT_CONTEXT.md](docs/INTERFACE_AGENT_CONTEXT.md)** - descriptive snapshot of the project and interface-facing structure.
- **[docs/INTERFACE_AGENT_HANDOFF.md](docs/INTERFACE_AGENT_HANDOFF.md)** - handoff state, open items, and workflow context for the interface work.
- **[docs/OPERATIONS.md](docs/OPERATIONS.md)** - operations guide: Prometheus `/metrics` scraping and alerts (`ops/monitoring/`), structured logs/`X-Request-Id`, validated backup/restore scripts, soak tests, and the CI matrix.
- **[docs/BENCHMARKS.md](docs/BENCHMARKS.md)** - reproducible `/v1` benchmark harness and v0.1.0 demo-mode results.
- **Tests:** Python (`cd ai-python; uv run --frozen pytest -v`), Java (`cd gateway-java; .\mvnw.cmd test` or `mvn -B test`), Rust (`cd engine-rust; cargo test --locked`), benchmark harness (`python -m unittest discover -s scripts -p "test_benchmark.py" -v`), soak harness (`python -m unittest discover -s scripts -p "test_soak.py" -v`), and monitoring (`python scripts/test_monitoring.py`).
- **CI:** [`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs Python, Java, and Rust unit suites, benchmark/soak/monitoring harness tests, and setup/backup-restore script tests (including PowerShell 5.1) on an Ubuntu/Windows matrix; Ubuntu-only jobs validate Compose without `.env`, run the demo-mode Docker smoke with backup/restore E2E, and run the Ollama smoke. [`.github/workflows/nightly.yml`](.github/workflows/nightly.yml) runs the gateway soak harness against the dev demo stack and uploads its JSON report. Tags `v*` trigger the GHCR release workflow.

| Path | Role |
| --- | --- |
| `gateway-java/` | Public API (`/v1` + legacy `/api`), web UI, orchestration, H2 metadata |
| `ai-python/` | Parsing, embeddings, grounded generation, offline demo mode |
| `engine-rust/` | Unicode chunker, hybrid cosine + BM25 + RRF index, persistence |
| `compose.yaml`, `compose.dev.yaml`, `compose.benchmark.yaml`, `compose.ollama.yaml` | Release stack, local-build overlay, benchmark worker override, optional local Ollama embeddings overlay |
| `scripts/`, `setup.cmd` | Smoke tests, `/v1` benchmark harness, guided setup scripts, and test utilities |
| `docs/` | Detailed usage guide, environment reference, integration guide, and benchmark report |

## License

MIT - see [LICENSE](LICENSE).
