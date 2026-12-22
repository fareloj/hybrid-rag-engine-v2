# Hybrid RAG Engine v2 — Usage Guide

This guide covers everything needed to run, configure, secure, integrate with, back up, and develop **Hybrid RAG Engine v2**.

For Prometheus scraping/alerts, structured logs and `X-Request-Id` correlation, the validated backup/restore scripts, soak tests, and the CI matrix, see the [Operations guide](OPERATIONS.md). For runnable backend integration examples (auth, sync/async ingest, polling, query/SSE, OpenAI subset, retries, limits, deployment checklist), see the [Backend integration guide](INTEGRATION.md).

- [1. Overview and architecture](#1-overview-and-architecture)
- [2. Requirements](#2-requirements)
- [3. Quick start without `.env`](#3-quick-start-without-env)
- [4. Using published GHCR images](#4-using-published-ghcr-images)
- [5. Demo mode vs real AI](#5-demo-mode-vs-real-ai)
- [6. Local embeddings with Ollama](#6-local-embeddings-with-ollama)
- [7. `/v1` API reference](#7-v1-api-reference)
- [8. Legacy `/api` and UI compatibility](#8-legacy-api-and-ui-compatibility)
- [9. Authentication and exposure](#9-authentication-and-exposure)
- [10. Limits, rate limits, and validation](#10-limits-rate-limits-and-validation)
- [11. Configuration reference](#11-configuration-reference)
- [12. Persistence, backup, and restore](#12-persistence-backup-and-restore)
- [13. Development and testing](#13-development-and-testing)
- [14. Troubleshooting](#14-troubleshooting)
- [15. License](#15-license)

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

### Download the repository

```bash
git clone https://github.com/fareloj/hybrid-rag-engine-v2.git
cd hybrid-rag-engine-v2
```

Alternatively, use **Code -> Download ZIP** on the GitHub repository page, extract the archive, and open a terminal in the extracted `hybrid-rag-engine-v2` directory.

### Prerequisites

- Docker Desktop (Windows/macOS) or Docker Engine with Docker Compose v2 (Linux), with the Docker daemon running.
- `docker compose up --wait` support (Docker Compose v2).
- Release images support `linux/amd64` and `linux/arm64`.
- Optional local embeddings: the `compose.ollama.yaml` overlay downloads the pinned Ollama image and a Qwen3-Embedding model (disk space and RAM depend on the tier; see section 6).
- Optional for local development: Java 21, Python 3.12 with `uv`, Rust 1.85 (`cargo`).
- No API keys and no `.env` are required to run in demo mode.

Approximate first-pull download sizes for the release images, estimated from GHCR OCI manifest layer metadata for `0.2.0` on 2026-12-22 (compressed layers; unpacked disk usage is larger; `0.3.1` image sizes may differ slightly—inspect current sizes with `docker buildx imagetools inspect <image>:0.3.1`):

| Image | `linux/amd64` | `linux/arm64` |
| --- | --- | --- |
| `gateway-java` | ~95.3 MiB | ~95.0 MiB |
| `ai-python` | ~69.9 MiB | ~69.2 MiB |
| `engine-rust` | ~33.6 MiB | ~33.3 MiB |
| **Total** | **~198.8 MiB** | **~197.5 MiB** |

Allow additional disk space for unpacked images and data volumes, and several minutes on slow links. Run `docker compose pull` first if you want visible pull progress.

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
# Windows PowerShell 5.1 or PowerShell 7
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke.ps1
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

### Stop or reset

- Release-only start: `docker compose down`
- Dev-overlay start: `docker compose -f compose.yaml -f compose.dev.yaml down`
- Add `-v` only when you intentionally want to delete the data volumes (destructive: this permanently deletes metadata, the index, and cached Ollama models).

## 4. Using published GHCR images

The release workflow [`.github/workflows/release.yml`](../.github/workflows/release.yml) runs on tags matching `v*`. It builds and publishes three multi-arch images (`linux/amd64`, `linux/arm64`) with tags `<version without v>` and `sha-<7>`:

```text
ghcr.io/<owner>/hybrid-rag-engine-v2-gateway-java
ghcr.io/<owner>/hybrid-rag-engine-v2-ai-python
ghcr.io/<owner>/hybrid-rag-engine-v2-engine-rust
```

`<owner>` is the GitHub repository owner in lowercase. This repository publishes release tags such as `v0.3.1` (and earlier `v0.3.0`, `v0.2.0`, `v0.1.0`) as public packages; in a fork, publish a tag such as `v0.3.1` and make the packages public for anonymous pulls (if they stay private, run `docker login ghcr.io` before pulling).

The release [`compose.yaml`](../compose.yaml) uses:

```yaml
image: ${RAGV2_IMAGE_PREFIX:-ghcr.io/fareloj}/hybrid-rag-engine-v2-<service>:${RAGV2_VERSION:-0.3.1}
```

The default prefix is `ghcr.io/fareloj`, so `docker compose up -d --wait` works after the images are published and public. To use a fork or custom registry, override `RAGV2_IMAGE_PREFIX`; use `RAGV2_VERSION` if the tag is not `v0.3.1`:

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
- The app containers run as non-root uid/gid `10001` (`ragv2`) with read-only root filesystems, a writable `tmpfs` `/tmp`, dropped Linux capabilities, and `no-new-privileges`; the Ollama overlay applies matching hardening. Existing volumes from older images need a one-time ownership fix before the first start; see [Persistence, backup, and restore](USAGE.md#12-persistence-backup-and-restore).

### Supply chain checks, attestations, and dependency updates

- **CI and security workflows:** `.github/workflows/ci.yml` runs the Python, Java, and Rust unit suites, benchmark/soak/monitoring harness tests, and setup/backup-restore script tests on an Ubuntu/Windows matrix (PowerShell scripts under `pwsh` and Windows PowerShell 5.1), while Compose validation, Docker smoke (including backup/restore E2E), and Ollama smoke stay Ubuntu-only. `.github/workflows/security.yml` runs Trivy filesystem vulnerability and misconfiguration scans (`HIGH,CRITICAL`, SARIF uploaded to code scanning, failing on findings) and publishes a CycloneDX SBOM artifact (`ragv2-sbom`, retained 30 days). `.github/workflows/codeql.yml` runs CodeQL for Python, JavaScript/TypeScript, and Java.
- **Narrow Trivy exceptions:** `.trivyignore` may contain only exact, reviewed finding IDs with inline justification; blanket severity/scanner ignores are not allowed. The current accepted entries are two `spring-webmvc` 6.2.19 advisories fixed only in Spring Framework 7.0.9 (a Spring Boot 4 major migration outside Front 1); the gateway uses JSON REST controllers and static UI resources and does not configure `XsltView` or SSE view fragments. Gateway runtime dependencies are kept on patched Spring Boot 3.5.x with Jackson 2.22.4 and Tomcat 10.1.63 overrides.
- **Dependabot:** `.github/dependabot.yml` opens weekly Monday grouped minor/patch updates (limit 5 open PRs per ecosystem) for GitHub Actions, Dockerfiles, Maven (`pom.xml`), uv (`uv.lock`/`pyproject.toml`), and Cargo; it assigns no secrets.
- **Image attestations:** Images built by `.github/workflows/release.yml` for new version tags include Buildx SBOM and max-mode provenance attestations alongside the runnable manifests. Existing tags are immutable and keep whatever attestations they had. Inspect a published image with:

  ```bash
  docker buildx imagetools inspect ghcr.io/<owner>/hybrid-rag-engine-v2-gateway-java:<version>
  docker buildx imagetools inspect ghcr.io/<owner>/hybrid-rag-engine-v2-gateway-java:<version> --format '{{json .SBOM}}'
  ```

  Registry UIs and image lists show attestation manifests as extra `unknown/unknown` platform entries; those entries are metadata and are not runnable container images. Use the `linux/amd64` or `linux/arm64` manifest for the actual service image.

## 5. Demo mode vs real AI

The `.env` file is **optional**. `compose.yaml` explicitly interpolates the provider variables, so copying [`.env.example`](../.env.example) to `.env` without editing anything keeps the demo-ready configuration. `.env.example` is the minimal provider starter; the complete annotated settings reference is in [ENV_REFERENCE.md](ENV_REFERENCE.md). Copying `.env.example` does not change the image prefix: the minimal starter does not set `RAGV2_IMAGE_PREFIX`, so the Compose default remains `ghcr.io/fareloj`; set `RAGV2_IMAGE_PREFIX` in the shell or copy the commented line from [ENV_REFERENCE.md](ENV_REFERENCE.md) into `.env` to use a fork/custom registry.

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
- Images are not supported in demo: `ai-python` (`POST /parse`) returns `501`; through `/v1/ingest` the gateway exposes this as `422 unprocessable_entity` (detail: configure a vision-capable provider), while the legacy `/api` preserves the `501`. The UI shows `Python AI: DEMO (extractive)`.
- Demo embeddings are a token hash, not a semantic production model; answers are extracts, not LLM-generated text.
- If no documents exist or search returns zero hits, `/v1/query` returns `200` with a fallback answer, `model: null`, and `sources: []`.

### Real AI providers

For guided configuration, including local Ollama embeddings, use the setup scripts in [Local embeddings with Ollama](#6-local-embeddings-with-ollama) instead of editing `.env` by hand. Otherwise copy `.env.example` to `.env`, uncomment **one** provider block, set your key, and restart with the same Compose command you used (include `-f compose.dev.yaml` if you use the local-build fallback). Never commit `.env`. The full annotated reference for all optional settings is [ENV_REFERENCE.md](ENV_REFERENCE.md).

1. **OpenCode Go Inference API:** `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`.
2. **Generic OpenAI-compatible provider (OpenAI, Gemini, OpenRouter, Groq):** `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL`. Generic variables take precedence over `OPENCODE_*`. Generic keys require their explicit URLs: `LLM_API_KEY` needs `LLM_CHAT_URL` (or `ENDPOINT_TEXT_OPENCODE`), `EMBEDDING_API_KEY` needs `EMBEDDING_URL` (or `ENDPOINT_OPENCODE`). `LLM_API_KEY` may be reused for cloud embeddings only when `EMBEDDING_URL` is explicit and shares the `LLM_CHAT_URL` origin (scheme/host/effective port); otherwise set `EMBEDDING_API_KEY`. `OPENCODE_GO_KEY` is used only with OpenCode endpoints (defaults/`ENDPOINT_*`) or generic URLs with the `opencode.ai` origin. Unsafe pairings for active cloud capabilities fail startup with a clear error naming the env vars; demo/Ollama modes ignore unused cloud keys. See [Credential and endpoint pairing](#credential-and-endpoint-pairing).
3. **Ollama (local embeddings):** bundled through the optional internal-only `compose.ollama.yaml` overlay (or a manual host Ollama reachable from the container). Embeddings call Ollama's native `/api/embed` and require no API key; demo or cloud answers are available. See [Local embeddings with Ollama](#6-local-embeddings-with-ollama).

Optional tuning: `EMBED_BATCH_SIZE` (default `32`), `CHUNK_SIZE` (default `800` characters), `CHUNK_OVERLAP` (default `120` characters).

### Switching modes and embedding dimensions

The Rust index persists the embedding dimension in `rust_index_data`, and metadata lives in `gateway_data`. Switching demo ↔ external, changing to a provider with a different embedding dimension (for example Gemini), or reusing old volumes causes `409 conflict` (`Embedding dimension mismatch`). To start over, remove both volumes and start again:

```bash
docker compose down -v
# include "-f compose.yaml -f compose.dev.yaml" if using the dev overlay
```

This deletes documents and the index. Back up first if needed (section 12). For local Ollama embeddings, provider/model switching and volume reset details are in [Local embeddings with Ollama](#6-local-embeddings-with-ollama).

## 6. Local embeddings with Ollama

Hybrid RAG Engine v2 can compute document and query embeddings locally with [Ollama](https://ollama.com) running Qwen3-Embedding, while answer generation stays demo-extractive or cloud-based. This removes the external embedding-key requirement. Local chat generation is out of scope for this version.

- `compose.ollama.yaml` is an **optional overlay** (not included by default). It adds an internal-only `ollama` service (`ollama/ollama:0.40.24`, no host `ports`), a persistent `ollama_data` volume for model weights, and a `pull`-profile `ollama-pull` one-shot service.
- `ai-python` calls Ollama's native `POST /api/embed` on `OLLAMA_BASE_URL` (default in Compose: `http://ollama:11434`); no API key or `Authorization` header is sent to Ollama.
- Model weights are never baked into the published images; the first pull downloads the model into `ollama_data`.
- `RAG_API_KEY` is never passed to Ollama or `ai-python`; the gateway is still the only published service.

### Model tiers and hardware

| `OLLAMA_EMBEDDING_MODEL` | Download size | Suggested container limits (`OLLAMA_CPUS` / `OLLAMA_MEMORY_LIMIT`) | Notes |
| --- | --- | --- | --- |
| `qwen3-embedding:0.6b` (default) | ~639 MB | `2.0` / `2g` (defaults) | Fast CPU embeddings, good default. Embedding dimension: 1024. |
| `qwen3-embedding:4b` | ~2.5 GB | at least `4.0` / `6g` | Higher retrieval quality; slower on CPU. Embedding dimension: 2560. |
| `qwen3-embedding:8b` | ~4.7 GB | at least `6.0` / `10g` | Best quality in this family; significantly slower on CPU. Embedding dimension: 4096. |

Qwen3-Embedding models support up to 32k-token context; documents are chunked (default `CHUNK_SIZE=800` characters), so context length is not a practical bottleneck. The host needs free disk space for the Ollama image (several GB) plus the chosen model, and enough RAM for the container limit.

**CPU is the default.** `compose.ollama.yaml` uses CPU-only Ollama with conservative limits (`OLLAMA_CPUS=2.0`, `OLLAMA_MEMORY_LIMIT=2g`). Raise them in `.env` for larger tiers. If Ollama is OOM-killed or embeddings time out on larger tiers, increase the limit and/or CPU allocation.

**Optional NVIDIA GPU (manual, not auto-configured):** install a recent NVIDIA driver and the [NVIDIA Container Toolkit](https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html) so Docker can reserve GPUs. Then add your own Compose override, for example `compose.gpu.yaml`:

```yaml
services:
  ollama:
    deploy:
      resources:
        reservations:
          devices:
            - driver: nvidia
              count: all
              capabilities: [gpu]
```

Include it in every Ollama Compose command (`-f compose.yaml -f compose.ollama.yaml -f compose.gpu.yaml ...`). NVIDIA GPU passthrough through Docker Desktop is limited/platform-dependent (WSL2 on Windows); Docker Desktop on macOS cannot pass NVIDIA GPUs through to containers. For GPU on those hosts, run Ollama Desktop on the host instead and use the manual host fallback below.

Manual host Ollama fallback (for GPU or if you already run Ollama): keep `EMBEDDING_PROVIDER=ollama` and set `OLLAMA_BASE_URL=http://host.docker.internal:11434` (on Linux add a `host-gateway` entry or use a reachable host address), pull the model on the host (`ollama pull qwen3-embedding:0.6b`), and do not include `compose.ollama.yaml`.

### Guided setup scripts

The setup scripts configure `.env`, preserve existing settings, pull the model explicitly, start Compose, and print the active modes and URLs. Demo mode is the first menu option and the default for a fresh setup; it never reads, creates, backs up, or modifies `.env` (it launches Compose with a temporary empty env file and process-scoped demo overrides) and reuses existing data volumes without deleting them.

- **Windows one-click:** double-click `setup.cmd` at the repository root. It launches `scripts/setup.ps1` with execution-policy bypass and keeps the window open when launched without arguments (arguments are passed through).
- **Interactive PowerShell:**
  ```powershell
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1
  # or with PowerShell 7: pwsh scripts/setup.ps1
  ```
- **Interactive Bash (Linux / macOS / Git Bash):**
  ```bash
  bash scripts/setup.sh
  ```
- The interactive menu offers:
  1. **Quick start demo (no keys, no .env changes)** - default for a fresh setup; starts the demo stack with published release images and no API keys.
  2. **Cloud** - cloud embeddings + cloud generation. Choose `OpenCode Go` or `Generic OpenAI-compatible`; API keys are prompted hidden (or reused from the environment/existing `.env`), and URL/model prompts default to `.env.example` values.
  3. **Local embeddings** - choose a tier (`0.6b` default, `4b`, `8b`) and answer generation (`demo extractive` default, or `cloud` which then prompts for the cloud provider). Local + demo needs no cloud key. If an existing `.env` already selects Ollama/local embeddings, local embeddings remain the menu default.

**Non-interactive examples** (explicit `--mode` disables prompts; cloud keys come from environment variables or the existing `.env`, never CLI arguments):

```powershell
# Quick start demo (no keys, no .env changes)
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode demo

# Local embeddings (0.6b) + demo answers using published release images
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode local -EmbeddingTier 0.6b -Generation demo

# Local embeddings + cloud answers (OpenCode preset; key from env)
$env:OPENCODE_GO_KEY = "your-key-here"
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode local -EmbeddingTier 0.6b -Generation cloud -Provider opencode

# Cloud embeddings + cloud generation
$env:OPENCODE_GO_KEY = "your-key-here"
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode cloud -Provider opencode

# Dry run: update the env file (cloud/local) and print Compose commands without running Docker
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode local -EmbeddingTier 4b -Generation demo -DryRun -EnvFile .env.test
```

```bash
# Quick start demo (no keys, no .env changes)
bash scripts/setup.sh --mode demo

# Bash: local embeddings (0.6b) + demo answers using published release images
bash scripts/setup.sh --mode local --embedding-tier 0.6b --generation demo

# Local embeddings + cloud answers (generic OpenAI-compatible provider)
LLM_API_KEY="your-key-here" bash scripts/setup.sh --mode local --embedding-tier 0.6b \
  --generation cloud --provider generic

# Cloud embeddings + cloud generation (OpenCode preset)
OPENCODE_GO_KEY="your-key-here" bash scripts/setup.sh --mode cloud --provider opencode

# Dry run: update a custom env file (cloud/local) and print commands only
bash scripts/setup.sh --mode local --embedding-tier 0.6b --generation demo --dry-run --env-file .env.test
```

**Optional local build (slower, builds from source):** add `-Dev`/`--dev` to build local images from the current checkout (Maven/Cargo/uv builds; no registry pull). For example:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1 -Mode local -EmbeddingTier 0.6b -Generation demo -Dev
```

```bash
bash scripts/setup.sh --mode local --embedding-tier 0.6b --generation demo --dev
```

PowerShell parameters: `-Mode demo|cloud|local`, `-EmbeddingTier 0.6b|4b|8b`, `-Generation demo|cloud`, `-Provider opencode|generic`, `-Dev`, `-DryRun`, `-Yes`, `-EnvFile PATH`. Bash options: `--mode demo|cloud|local`, `--embedding-tier`, `--generation`, `--provider`, `--dev`, `--dry-run`, `--yes`, `--env-file`. `--dev`/`-Dev` adds `compose.dev.yaml` to build local images; omit it to use published release images. `-Mode demo`/`--mode demo` rejects provider/tier/generation/env-file options and does not touch `.env`; in cloud/local modes, dry-run updates the env file and prints commands without running Docker. Demo mode reuses existing data volumes and prints a note that a mode-change `409` requires the documented reset or re-ingest.

**Env-file safety:** if `--env-file`/`-EnvFile` does not exist, the script copies `.env.example` and applies managed keys. If it already exists, the script first writes a timestamped backup (`.env.bak.<timestamp>`, ignored by `.env.*`) and updates only the keys setup owns (`AI_MODE`, `EMBEDDING_PROVIDER`, `LLM_PROVIDER`, `OLLAMA_BASE_URL`, `OLLAMA_EMBEDDING_MODEL`, and cloud provider keys/URLs/models when selected), preserving unrelated keys, comments, ordering, and line endings. If the embedding provider/model changed from the existing file, the script prints a warning that existing vectors are incompatible and that you must reset (`docker compose down -v`) or re-ingest; it never deletes volumes automatically. Secret values are never printed.

### Manual Compose commands

You can configure `.env` yourself. For local embeddings + demo answers:

```dotenv
AI_MODE=auto
EMBEDDING_PROVIDER=ollama
LLM_PROVIDER=demo
OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b
OLLAMA_BASE_URL=http://ollama:11434
```

Then pull the model and start the stack. The pull is **explicit** and runs in the foreground so you see download progress; plain `up` never pulls the model:

```bash
# Local build from this repository (compose.dev.yaml builds the current code):
docker compose -f compose.yaml -f compose.dev.yaml -f compose.ollama.yaml \
  --profile pull run --rm ollama-pull
docker compose -f compose.yaml -f compose.dev.yaml -f compose.ollama.yaml \
  up -d --build --wait

# After compatible release images are published, the release overlay works too:
docker compose -f compose.yaml -f compose.ollama.yaml --profile pull run --rm ollama-pull
docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait
```

- `--profile pull run --rm ollama-pull` starts the `ollama` dependency, waits for it to be healthy, downloads `OLLAMA_EMBEDDING_MODEL` into `ollama_data`, and removes the one-shot pull container. Re-running it is idempotent when the model is cached.
- `up -d --wait` waits for all long-running services (including `ollama` health and gateway `/api/health`). The `ollama-pull` service is behind the `pull` profile and is never started by a plain `up`.
- If you run plain `up` before pulling, the stack starts but embedding requests fail cleanly with a sanitized upstream error indicating the Ollama embedding model is unavailable until you run the pull command.
- Only `gateway-java` publishes a host port (`127.0.0.1:8080` by default); `ollama` is reachable only as `http://ollama:11434` on the internal Compose network. There is no host port to conflict with a host Ollama.
- For local embeddings + cloud answers, keep the Ollama settings and set `LLM_PROVIDER=cloud` plus a cloud chat provider (for example `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL` from `.env.example`, or the OpenCode variables). No embedding API key is needed.

**Release images vs local-build overlay:** the default `compose.yaml` pulls GHCR images tagged `RAGV2_VERSION` (default `0.3.1`). The published `v0.2.0+` images include provider-splitting and local Ollama embeddings; older `v0.1.0` images predate this feature. Use `compose.dev.yaml` (`--dev`/`-Dev`) only for local source builds or unpublished changes.

### Provider resolution and `AI_MODE` compatibility

`EMBEDDING_PROVIDER` (`auto|demo|cloud|ollama`, default `auto`) and `LLM_PROVIDER` (`auto|demo|cloud`, default `auto`) choose each capability independently. An explicit value wins for its capability. `auto` falls back to the legacy `AI_MODE` matrix:

| `EMBEDDING_PROVIDER` | `LLM_PROVIDER` | `AI_MODE` / keys | Effective embedding / generation |
| --- | --- | --- | --- |
| `ollama` | `demo` | any (no key needed) | `ollama` / `demo` |
| `ollama` | `cloud` | any (cloud chat key needed) | `ollama` / `cloud` |
| `demo` | `demo` | any | `demo` / `demo` |
| `cloud` | `cloud` | any (keys needed) | `cloud` / `cloud` |
| `auto` | `auto` | `AI_MODE=demo` | `demo` / `demo` |
| `auto` | `auto` | `AI_MODE=external` | `cloud` / `cloud` (missing keys return `503`, no fallback) |
| `auto` | `auto` | `AI_MODE=auto` (default) and any cloud key | `cloud` / `cloud` |
| `auto` | `auto` | `AI_MODE=auto` (default) and no cloud key | `demo` / `demo` |

Invalid provider values fail at startup. A cloud key present with `AI_MODE=auto` resolves both capabilities to `cloud` even if the other capability's key is missing; the missing capability returns `503` rather than silently falling back to demo. When embedding is `ollama` and generation is `demo`, no cloud keys are required. `LLM_API_KEY` may be reused for cloud embeddings only when `EMBEDDING_URL` (or `ENDPOINT_OPENCODE`) is explicitly configured with the same origin as `LLM_CHAT_URL`; otherwise embedding key configuration is required. `OPENCODE_GO_KEY` is never sent to a different-origin generic URL, and generic keys are never sent to default OpenCode endpoints without explicit URLs; unsafe cloud configurations fail startup instead of leaking credentials. Ollama embedding calls never send an `Authorization` header.

### Credential and endpoint pairing

Credential resolution is fail-closed and never pairs a key with an unrelated provider origin:

- `LLM_API_KEY` requires an explicit chat endpoint (`LLM_CHAT_URL` or `ENDPOINT_TEXT_OPENCODE`); `EMBEDDING_API_KEY` requires an explicit embedding endpoint (`EMBEDDING_URL` or `ENDPOINT_OPENCODE`). Missing explicit URLs for a generic key in an active cloud capability fail startup.
- `LLM_API_KEY` can be reused for embeddings only when the embedding endpoint is explicit and its normalized origin (scheme + lowercase host + effective port) matches the chat endpoint origin. Example: OpenRouter chat (`https://openrouter.ai/api/v1/chat/completions`) + OpenRouter embeddings (`https://openrouter.ai/api/v1/embeddings`) can share one key; OpenRouter chat + Gemini embeddings must use a separate `EMBEDDING_API_KEY`.
- `OPENCODE_GO_KEY` is only used with OpenCode-designated endpoints (default OpenCode URLs or `ENDPOINT_TEXT_OPENCODE`/`ENDPOINT_OPENCODE`) or a generic override whose origin matches `https://opencode.ai`; pairing it with `LLM_CHAT_URL`/`EMBEDDING_URL` on another origin fails startup. When both generic and OpenCode keys are present, generic keys take precedence for their explicit endpoints and the OpenCode key is not used there.
- Malformed/non-http(s) URLs with a configured key for an active cloud capability also fail startup. Error messages name the environment variables and never echo secret values or raw URLs.
- Setup scripts enforce the same rules: generic-provider embedding keys may be left blank only when chat and embedding URLs share an origin (setup writes an empty `EMBEDDING_API_KEY` and runtime reuses `LLM_API_KEY`), existing explicit embedding keys are preserved, and `OPENCODE_GO_KEY` with custom URLs on another origin is rejected. Demo/Ollama modes ignore unused cloud keys.

### Health fields and UI labels

`ai-python` `GET /health` (internal-only) keeps its existing fields and adds `embedding_mode` (`demo|cloud|ollama`), `generation_mode` (`demo|cloud`), `llm_api_key_configured`, and `embedding_api_key_configured` (each `true` when the corresponding key is non-empty); it still contains internal models/URLs. The gateway's sanitized `GET /api/health` exposes the mode and key booleans under `ai_python` without URLs, models, or keys:

```json
{
  "status": "ok",
  "gateway": { "status": "ok", "documents_in_db": 1 },
  "ai_python": {
    "status": "ok",
    "api_key_configured": false,
    "llm_api_key_configured": false,
    "embedding_api_key_configured": false,
    "mode": "demo",
    "embedding_mode": "ollama",
    "generation_mode": "demo"
  },
  "engine_rust": {
    "status": "ok",
    "document_count": 1,
    "chunk_count": 1,
    "embedding_dim": 1024
  }
}
```

- `mode` keeps the legacy `demo|external` value; use `embedding_mode` and `generation_mode` for the effective per-capability modes.
- `llm_api_key_configured` and `embedding_api_key_configured` report each capability independently. `api_key_configured` stays additive legacy data: `true` only when **both** the LLM key and the embedding key are non-empty (the embedding key may be reused from `LLM_API_KEY` only under the same-origin rules above). In local-embedding + demo generation all key flags are normally `false` and that is expected (no cloud key is needed).
- The web UI labels each effective mode pair and uses only the relevant key booleans for health styling:

  | Embedding / generation | UI label | Pill |
  | --- | --- | --- |
  | `demo` / `demo` | `DEMO (extractive)` | warn |
  | `ollama` / `demo` | `Local embeddings · DEMO` | ok |
  | `ollama` / `cloud` | `Local embeddings · Cloud generation` | ok when `llm_api_key_configured`, otherwise warn |
  | `cloud` / `demo` | `Cloud embeddings · Demo generation` | ok when `embedding_api_key_configured`, otherwise warn |
  | `cloud` / `cloud` | `Cloud embeddings · Cloud generation` | ok when both key flags are true, otherwise warn |
  | `demo` / `cloud` | `Demo embeddings · Cloud generation` | ok when `llm_api_key_configured`, otherwise warn |

  Unreachable or unknown modes keep the safe `offline` / legacy `mode` fallbacks (older gateways without the new key booleans fall back to `api_key_configured`).

### Switching providers, reset, and dimension 409

Changing the embedding provider or model makes existing indexed vectors incompatible. The Rust index persists only the vector dimension (`rust_index_data`), so a dimension change returns `409 conflict` (`Embedding dimension mismatch`) on ingest/query; a different model with the same dimension (or any provider/model switch) is **not** detected automatically and will produce meaningless similarity results if old vectors remain. Always reset or re-ingest when switching:

```bash
# Stop and delete all data volumes (gateway metadata, Rust index, AND the ollama_data model cache):
docker compose -f compose.yaml -f compose.ollama.yaml down -v
# Re-pull the model, then start again (include compose.dev.yaml if using the dev overlay):
docker compose -f compose.yaml -f compose.ollama.yaml --profile pull run --rm ollama-pull
docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait
```

`down -v` permanently deletes documents, index, and cached Ollama models (the next local start must re-pull the model). To reset documents while keeping downloaded models, stop the Ollama stack and remove only the gateway/rust volumes (`<project>_gateway_data`, `<project>_rust_index_data`), then start again without `-v`. Backup data first if needed (section 12). Re-ingesting all documents is an alternative to volume deletion when you switch models, but there is no automatic re-embed endpoint in this version.

### Local Ollama troubleshooting

- **Model missing / not pulled:** embedding requests fail with a sanitized error saying the Ollama embedding model is unavailable; run the `--profile pull run --rm ollama-pull` command. Check what is cached with `docker compose -f compose.yaml -f compose.ollama.yaml exec ollama ollama list` (add `compose.dev.yaml` if used).
- **Pull fails or is slow:** the pull needs network access to the Ollama registry, free disk space (~639 MB for `0.6b`, ~2.5 GB for `4b`, ~4.7 GB for `8b`, plus image layers), and time. Check `docker compose -f compose.yaml -f compose.ollama.yaml logs ollama`; re-running the pull is safe and resumes/skips cached layers.
- **Memory/CPU:** `ollama` defaults to 2 CPUs / 2 GB. Larger tiers need higher `OLLAMA_CPUS` / `OLLAMA_MEMORY_LIMIT` and host RAM; watch for OOM kills in `docker compose ... logs ollama`. There is no host port conflict because Ollama publishes no ports.
- **Logs:** `docker compose -f compose.yaml -f compose.dev.yaml -f compose.ollama.yaml logs ollama ai-python` (omit `compose.dev.yaml` if not used). `ollama` health is `ollama list` inside the container.
- **`api_key_configured: false` with local embeddings:** expected for local embeddings + demo generation; see the health notes above.
- **Release mode fails or lacks local modes:** `v0.2.0+` release images include this feature; only older tags such as `v0.1.0` predate it. Use the default `RAGV2_VERSION=0.3.1`, upgrade from `0.1.0`/`0.2.0`/`0.3.0`, or build with `--dev`/`-Dev` for source changes.

## 7. `/v1` API reference

Base URL: `http://localhost:8080`. JSON fields are `snake_case`. The static contract at `/v1/openapi.yaml` is authoritative for schemas and status codes.

Public endpoints: `GET /healthz`, `GET /readyz`, `GET /v1/health`, `GET /v1/openapi.yaml`, `GET /api/health`, and the static UI (`/`, `/app.js`, `/styles.css`). Data endpoints under `/v1/**` and `/api/**` are protected when authentication is enabled.

### Request and response conventions

- `POST /v1/ingest`, `POST /v1/ingest/jobs`, `POST /v1/query`, the OpenAI-compatible endpoints (`POST /v1/embeddings`, `POST /v1/chat/completions`, `GET /v1/models`), and document endpoints accept optional auth via `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`.
- `X-Request-Id` is accepted when it matches `[A-Za-z0-9._-]{1,64}`; otherwise the gateway generates a UUID. It is echoed in responses and included in Problem Details and logs; AiPythonClient/EngineRustClient propagate it to upstream calls when present, and ai-python/engine-rust also accept or generate and echo `X-Request-Id`. All three services emit single-line JSON logs with `request_id` and a `request completed` entry carrying `method`, `path` without query string, `status`, and `duration_ms`: gateway logs use `@timestamp`, `level`, `logger_name`, `message`, and top-level `request_id` from MDC; ai-python logs use `timestamp` (UTC), `level`, `service`, `logger`, `message`, `request_id`, and request fields; engine-rust tracing JSON nests event fields under `fields` (with `target: "request"`). Engine-rust skips the completion log for `/metrics` scrapes to avoid noise, but still returns the `X-Request-Id` response header. Gateway async streaming responses (`/v1/query` with `"stream": true` and `/v1/chat/completions` with `"stream": true`) emit their single completion log from the streaming writer finalizer with status `200`, total `duration_ms` from request start, and the captured `request_id` (covering normal completion, mid-stream error, and client disconnect); the servlet filter skips its completion entry once async processing has started, and container-level async timeouts or exceptions escaping before the writer runs may not emit a gateway completion log. Unhandled regular exceptions in ai-python return a plain-text `500` with `X-Request-Id` and log status `500`; `BaseException` cancellations before the response starts are re-raised and logged with status `499`; ai-python log records carrying exception info include only `exception_type` (no exception message or traceback), and uvicorn `color_message` attributes are omitted. Request-scoped upstream calls inherit `request_id`; background health fan-out (`RagOrchestrator.health()` virtual threads) does not propagate `request_id` (known gap), so those upstream health checks carry no `X-Request-Id`.
- API responses include `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, and `Referrer-Policy: no-referrer`. CORS is configurable and disabled by default (empty `RAG_CORS_ALLOWED_ORIGINS` sends no CORS headers); see [CORS and streaming](#cors-and-streaming).
- Errors on non-OpenAI paths use RFC 9457 `application/problem+json`:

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

Errors on OpenAI-compatible paths (`/v1/embeddings`, `/v1/chat/completions`, `/v1/models` and unknown `/v1/models/...` subpaths) use the OpenAI error envelope with `Content-Type: application/json` for every error status, including filter errors (401/403/413/429) and CORS rejections:

```json
{"error":{"message":"Validation failed.","type":"invalid_request_error","param":null,"code":"validation_error"}}
```

`type` is `rate_limit_error` for 429, `server_error` for 5xx, and `invalid_request_error` otherwise; `param` is always null and `code` is the Problem Details code. Response headers (including `X-Request-Id`, security headers and CORS when configured) are preserved.

### Endpoints

| Method and path | Purpose |
| --- | --- |
| `GET /healthz` | Liveness: `{"status":"ok"}`. |
| `GET /readyz` | Backend readiness (public): `200 {"status":"ready"}` or `503 {"status":"not_ready","reasons":[...]}` with bounded parallel upstream probes (`RAG_HEALTH_PROBE_TIMEOUT_MS`) and sanitized deterministic reasons (`ai_python_unreachable`, `engine_rust_unreachable`, `embedding_provider_config_missing`, `generation_provider_config_missing`, `provider_config_unknown`). Demo/Ollama modes are ready when reachable; cloud/external modes require the per-capability key booleans; Ollama model availability is not probed. `/healthz` remains liveness and `/v1/health` keeps its existing reachability contract; Compose healthchecks continue to use `/api/health`. |
| `GET /v1/health` | Minimal aggregate health: `{status, documents, chunks}`; `200` when healthy, `503` with `status: "degraded"` otherwise. |
| `POST /v1/ingest` | Ingest text via JSON or a file via multipart with optional flat metadata; creates (`201`) or replaces (`200`) by `doc_id`. |
| `POST /v1/ingest/jobs` | Submit the same ingest asynchronously; `202` + `Location` for a new job, `200` + `Idempotent-Replayed: true` for an idempotent replay, `409` for `Idempotency-Key` reuse with a different request, `503` when the queue is full. |
| `GET /v1/ingest/jobs/{job_id}` | Poll an async ingest job (tenant-scoped; canonical UUID only, other tenants' jobs are `404`). |
| `POST /v1/query` | Synchronous retrieval-augmented answer with cited sources; optional `"stream": true` returns SSE events instead. |
| `POST /v1/embeddings` | OpenAI-compatible embeddings (permission `query`); batched via `ai-python` with optional token usage. |
| `POST /v1/chat/completions` | OpenAI-compatible RAG-backed chat completions (permission `query`); JSON or SSE streaming via `"stream": true`. |
| `GET /v1/models` | OpenAI-compatible model list (permission `read`); always includes `ragv2`, plus best-effort health models. |
| `GET /v1/documents` | List tenant-scoped document metadata including flat `metadata` (newest first); lowercase status (`ready`, `processing`, `failed`), no `error_message`; always sets `X-Total-Count`; optional `limit`/`cursor` pagination with `Link` next header (bare JSON array body). |
| `GET /v1/documents/{doc_id}` | Get one document including `metadata` (always an object, `{}` by default); `404` when missing. |
| `DELETE /v1/documents/{doc_id}` | Delete a document and its chunks; `204` on success, `404` when missing. |
| `GET /v1/openapi.yaml` | Static OpenAPI 3.1.1 YAML contract. |

### `POST /v1/ingest`

JSON body:

```json
{
  "text": "Warranty policy: the warranty period is 12 months for all products.",
  "filename": "faq.md",
  "doc_id": "faq",
  "metadata": { "source": "faq", "policy": "warranty" }
}
```

- `text` is required, UTF-8, non-empty/non-blank, up to 20 MiB, and must not contain NUL bytes.
- `filename` is optional; defaults to `notes.md`; JSON ingest accepts `.md` or `.txt` only, up to 255 characters, with no path separators, NUL, or control characters.
- `doc_id` is optional; when supplied it must match `^[A-Za-z0-9._-]{1,64}$` and must not be `.` or `..`. When omitted, a UUID is generated.
- `metadata` is optional flat string metadata: a JSON object with at most 32 entries, keys matching `^[A-Za-z0-9._-]{1,64}$`, string values up to 256 characters without ISO control characters, and compact serialized JSON at most 4096 UTF-8 bytes. Missing or JSON `null` means `{}`. Replacing a document replaces its metadata with the new request's metadata (replacing without `metadata` clears it to `{}`). `GET /v1/documents` and `GET /v1/documents/{doc_id}` always include `metadata` as an object; legacy `GET /api/documents` includes the additive field too.
- Unknown fields, including `url` and `callback_url`, are rejected with `400 validation_error`.

Multipart body (`multipart/form-data`):

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -F "file=@README.md" \
  -F "doc_id=readme" \
  -F 'metadata={"source":"readme","team":"docs"}'
```

- `file` is required and accepts `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`; `doc_id` is optional.
- `metadata` is optional and carries the same flat metadata rules as JSON ingest, encoded as a JSON object string. The multipart field allowlist is `file`, `doc_id`, and `metadata`.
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

### Asynchronous ingest jobs (`POST /v1/ingest/jobs`, `GET /v1/ingest/jobs/{job_id}`)

The async endpoints accept exactly the same JSON and multipart bodies, validation, size limits, and file/magic checks as synchronous `POST /v1/ingest`, but validate first and then enqueue the payload in the gateway's H2 database instead of processing inline. Submission requires the `ingest` permission; polling requires `read`. Jobs are tenant-scoped, and queued payloads are cleared when a job reaches a terminal state.

```bash
curl -i -X POST http://localhost:8080/v1/ingest/jobs \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Idempotency-Key: faq-import-2026-001" \
  -H "Content-Type: application/json" \
  -d '{"text":"Warranty policy: the warranty period is 12 months for all products.","filename":"faq.md","doc_id":"faq","metadata":{"source":"faq"}}'
```

A new job returns `202 Accepted`, a `Location: /v1/ingest/jobs/{job_id}` header, and a body such as:

```json
{
  "job_id": "550e8400-e29b-41d4-a716-446655440000",
  "status": "queued",
  "stage": null,
  "doc_id": "faq",
  "filename": "faq.md",
  "created": null,
  "chunks": null,
  "error": null,
  "created_at": "2026-06-01T10:00:00Z",
  "updated_at": "2026-06-01T10:00:00Z"
}
```

Poll the `Location` URL until `status` is `succeeded` or `failed`; while `running`, `stage` is one of `parse`, `chunk`, `embed`, or `index`. On success `created` (true for a new document, false for a replace) and `chunks` are populated; on failure `error` contains only a sanitized `code`/`message` pair. A malformed (non-canonical-UUID) job id returns `400 validation_error`; an unknown job or another tenant's job returns `404 not_found`.

```bash
while true; do
  curl -s http://localhost:8080/v1/ingest/jobs/<job_id> \
    -H "Authorization: Bearer $RAG_API_KEY"
  echo
  sleep 2
done
```

Multipart submission mirrors sync ingest (`file`, optional `doc_id`, optional `metadata` JSON string), for example `curl -F "file=@README.md" -F "doc_id=readme" -F 'metadata={"source":"readme"}' http://localhost:8080/v1/ingest/jobs`.

Idempotency: send an optional `Idempotency-Key` header matching `^[A-Za-z0-9._-]{1,128}$` (invalid values return `400`). Keys are scoped per tenant. The request hash covers the requested `doc_id` (or an empty marker when omitted, so auto-generated doc ids are not part of the hash), filename, content type, metadata entries (sorted by key), and payload bytes. Repeating the same key with the same request returns `200 OK` with `Idempotent-Replayed: true`, the original `job_id`/`doc_id`, and the job's current state — including after the job succeeded or failed, until retention cleanup. Reusing the key with any different field returns `409 idempotency_conflict`. Concurrent duplicate submissions are deduplicated by the database unique constraint on `(tenant_id, idempotency_key)`. Replay submissions still consume an ingest rate-limit token because rate limiting runs before the controller. Without a key, every submission creates a new job (an omitted `doc_id` gets a fresh UUID).

Queueing, recovery, and retention:

- `RAG_ASYNC_INGEST_WORKERS` (default 1, range 1-8) worker threads process jobs FIFO (oldest `created_at`, then `job_id`). Workers share the same `RAG_MAX_CONCURRENT_INGESTS` permits as synchronous ingest: a job is only marked `running` after acquiring a permit, so sync requests keep their immediate `503` when busy while async jobs wait.
- `RAG_ASYNC_INGEST_QUEUE_CAPACITY` (default 16, range 1-1000) bounds QUEUED jobs only. When full, submission returns `503 service_unavailable` with `Retry-After: 5` and enqueues nothing.
- The queue is persisted in the gateway H2 database (single-gateway assumption). On startup, jobs left `running` are marked `failed` with code `interrupted` ("Ingest job was interrupted by a service restart; resubmit the document.") and their payloads cleared; `queued` jobs resume automatically.
- Terminal jobs are deleted (with their idempotency keys) once finished more than `RAG_JOB_RETENTION_HOURS` ago (default 168); cleanup runs every `RAG_JOB_CLEANUP_INTERVAL_MS` (default 3600000, minimum 1000).
- Worker logs carry `request_id` set to the job id; payloads and raw idempotency keys are never logged.

### `POST /v1/query`

Request:

```json
{
  "question": "What is the warranty period?",
  "top_k": 5,
  "mode": "hybrid",
  "doc_ids": ["faq"],
  "metadata_filters": { "source": "faq" },
  "vector_weight": 1.0,
  "bm25_weight": 1.0
}
```

- `question` is required, non-blank, and 1–4000 characters.
- `top_k` defaults to `5`; values outside `1..20` are clamped (never a `400`).
- `mode` is `hybrid` (default), `vector`, or `bm25`. `bm25` skips embedding generation.
- `doc_ids` is an optional retrieval filter (up to 100 ids, each ≤64 characters). It is **not** an authorization boundary.
- `metadata_filters` is an optional flat metadata filter, tenant-scoped: matches only documents whose metadata contains every supplied key/value pair (AND). It uses the same limits as ingest metadata (at most 32 entries, keys `^[A-Za-z0-9._-]{1,64}$`, string values up to 256 characters without ISO control characters, compact JSON up to 4096 UTF-8 bytes). JSON `null` or `{}` means no filter.
- `vector_weight` and `bm25_weight` are optional hybrid RRF weights. Each defaults to `1.0` (missing or JSON `null`), must be a finite JSON number in `0..100` (not a string or boolean; scientific notation is accepted), and the effective sum must be positive; invalid values return `400 validation_error`. Hybrid scores add `vector_weight / (60 + vector_rank)` and `bm25_weight / (60 + bm25_rank)` when each rank exists; defaults `1.0`/`1.0` reproduce previous scores and rankings exactly. Weights are ignored in `vector` and `bm25` modes.
- `rerank` is optional: `"none"` (default; missing or JSON `null` also means off) or `"mmr"`. `rerank=mmr` is deterministic offline MMR diversity reranking with no external model or extra model weights; it requires `mode` `vector` or `hybrid` (with `bm25` it returns `400 validation_error` with detail `rerank=mmr requires vector or hybrid mode`).
- `rerank_lambda` is an optional JSON number in `[0.0, 1.0]` (scientific notation accepted; strings/booleans rejected) valid only when `rerank=mmr`; it defaults to `0.7` for MMR, and supplying it without `rerank=mmr` returns `400 validation_error` with detail `rerank_lambda requires rerank=mmr`. MMR scores a pool of `min(50, max(k, k*4))` candidates (sorted by score descending, then `chunk_id` ascending for ties), normalizes relevance over the pool, and selects `top_k` distinct hits in selection order; `/v1` sources expose only `score` (legacy `/api` preserves `vector_score` and `bm25_score`); cosine diversity is clamped to `[0,1]`. With rerank off, existing stable score-only ordering is preserved. Legacy `/api/query` ignores valid-typed advanced fields and keeps defaults; malformed advanced field types (for example a non-number weight, non-object `metadata_filters`, or array `rerank`) fail request-body binding with `400 validation_error` detail `Malformed request body.`.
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

#### Streaming `/v1/query`

Add `"stream": true` (optional boolean, default false; JSON `null`/missing means false; non-boolean returns `400 validation_error` with detail `Field 'stream' must be a boolean.`). With `stream` false or absent, the synchronous JSON response and status are unchanged. With `stream: true`, validation, embedding, search and zero-hit detection run synchronously before the response starts, so retrieval errors remain normal HTTP status/Problem Details responses. The successful response is `200` `text/event-stream` with `X-Accel-Buffering: no` and the existing `X-Request-Id`/`Cache-Control: no-store` headers, emitting in order:

- `event: sources\ndata: {"mode":"hybrid","sources":[...]}\n\n` (`sources` uses the V1 `Source` shape and may be empty);
- `event: delta\ndata: {"text":"..."}\n\n` for each non-empty generated chunk (zero hits emit one delta containing the fixed fallback answer);
- `event: done\ndata: {"model":"...","mode":"hybrid","usage":{...}}\n\n` (nullable fields; zero-hit fallback uses `model: null` and `usage: null`).

If generation fails after the stream has started, the gateway emits `event: error\ndata: {"code":"upstream_unavailable","detail":"Upstream generation failed."}\n\n` and closes without a `done` event (upstream details are logged without secrets or bodies). A client disconnect stops silently without an error/done event. The streaming lambda restores MDC `request_id` and removes it afterwards; async streaming timeout is `RAG_STREAM_TIMEOUT_MS` (default 180000 ms). Legacy `/api/query` remains synchronous and unchanged.

```bash
curl -N http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question":"What is the warranty period?","stream":true}'
```

### OpenAI-compatible endpoints

The gateway exposes a deliberately scoped OpenAI-compatible subset for demos and integrations; requests still run through the tenant-scoped RAG pipeline and fixed gateway/auth/limit/error contracts. All error statuses (including 400 validation, 401 auth, 403 RBAC/CORS, 413 body limit, 429 rate limit, 5xx upstream) on these paths use the `application/json` error envelope described above.

#### `POST /v1/embeddings`

Permission: `query` (uses the query rate-limit bucket; JSON body limit 64 KiB). Request:

```json
{"model":"text-embedding-alias","input":["hello world"],"encoding_format":"float","user":"demo"}
```

- `input` is required: a non-empty/non-blank string or an array of 1..256 non-empty/non-blank strings. Empty/blank values, non-string items, empty arrays, and arrays over 256 items return `400 validation_error` (detail `Too many embedding inputs. Maximum is 256.` for the limit).
- `model` is optional: a non-blank string of 1..128 chars, accepted and ignored for compatibility; ai-python's resolved model is returned (falling back to the requested model when ai-python's model is blank, else `ragv2`).
- `encoding_format` is optional; only `"float"` is supported. Non-strings return `400 validation_error` (`Field 'encoding_format' must be a string.`); other strings return `400` with detail `encoding_format '<safe>' is not supported; use 'float'.` where `<safe>` strips ISO control characters and truncates to 32 characters.
- `dimensions` must be absent or JSON `null`; any non-null value returns `400 validation_error` with detail `dimensions is not supported by this embedding model.`.
- `user` is optional: a string up to 256 chars, validated and ignored.
- JSON `null` for optional fields is treated as absent; unknown fields return `400 validation_error` with safe field names.
- Response `data` preserves input order/index with `object: "embedding"`; `usage` (`prompt_tokens`/`total_tokens` summed from ai-python batches) is included only when ai-python reports non-null/non-empty usage and omitted otherwise (including demo mode and missing/malformed upstream usage). Upstream vector count/shape mismatches return sanitized `502 upstream_unavailable`.

```bash
curl -s http://localhost:8080/v1/embeddings \
  -H "Content-Type: application/json" \
  -d '{"input":["hello world"]}'
```

```json
{"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],"model":"demo-embedding-384"}
```

#### `POST /v1/chat/completions`

Permission: `query` (uses the query rate-limit bucket; JSON body limit 64 KiB). This is a compatibility subset, not a full OpenAI chat server:

- `messages` is required: an array of 1..32 objects with exactly `role` (`system`, `user`, or `assistant`) and `content` (string up to 32000 chars). At least one non-blank user message is required; the **last** user message content is the RAG question and must satisfy `RAG_MAX_QUERY_CHARS` (default 4000). Earlier messages are ignored (no chat memory, no tools/multimodal/content arrays/tool roles).
- Optional fields: `model` (non-blank string 1..128 chars), `stream` (boolean, default false), `stream_options` (JSON object accepted/ignored; non-object 400), `temperature`/`top_p`/`presence_penalty`/`frequency_penalty` (finite JSON numbers), `max_tokens`/`max_completion_tokens` (positive integers), `seed` (integral JSON number fitting signed 64-bit; negative allowed), `stop` (string up to 256 chars or non-empty array of 1..4 strings each up to 256 chars), `user` (string up to 256 chars), `n` (must be integer `1` if present; `400` detail `Field 'n' must be 1.` otherwise). JSON `null` for optional fields is treated as absent.
- Explicitly unsupported fields `tools`, `functions`, `response_format`, `logprobs`, `modalities`, and `audio` return `400 validation_error` with detail `Field '<name>' is not supported.` (even when null); other unknown fields return `Unknown field '<safe>' is not allowed.`.
- Accepted sampling/generation parameters are validated for type and bounds but **do not change generation**: the engine uses its fixed RAG prompt/settings (hybrid retrieval, `top_k` 5, no metadata/document filters, no MMR). Requests embed the last user question, search the tenant's documents, and generate an answer grounded in them; an empty knowledge base returns the existing fallback answer.
- Non-stream response (`200 application/json`): `id` is `chatcmpl-<uuid>`, `created` Unix epoch seconds, `object: "chat.completion"`, one assistant choice with `finish_reason: "stop"`, model resolved as generated model when non-blank else requested model when non-blank else `ragv2`, and `usage` included only when ai-python returns non-null/non-empty usage (omitted otherwise).

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"rag-chat","messages":[{"role":"user","content":"What is the warranty?"}]}'
```

```json
{"id":"chatcmpl-550e8400-e29b-41d4-a716-446655440000","object":"chat.completion","created":1780000000,"model":"demo-extractive","choices":[{"index":0,"message":{"role":"assistant","content":"Warranty is 12 months [1]."},"finish_reason":"stop"}]}
```

- Streaming (`"stream": true`): `200 text/event-stream` with `X-Accel-Buffering: no`. Compact `data: <json>` lines (no `event:` names) emit: an initial `chat.completion.chunk` with `choices[0].delta:{"role":"assistant"}` and `finish_reason:null`; one chunk per non-empty upstream delta with `delta:{"content":"..."}` and `finish_reason:null`; then a final chunk with `delta:{}`, `finish_reason:"stop"` and `usage` when available; then `data: [DONE]`. All chunks share the same `id`, `created`, and `model`; before the first chunk the gateway performs a bounded best-effort ai-python health probe (`RAG_HEALTH_PROBE_TIMEOUT_MS`): in demo mode all chunks and zero-hit responses use `effective_text_model` (`demo-extractive`), while cloud/external mode preserves the requested model when non-blank else `ragv2` (probe failure/timeout falls back to requested/`ragv2`). Non-streaming zero-hit responses use the same rule, while non-streaming hits prefer the actual generated model. With zero hits, one content chunk carries the fallback answer and no upstream generation is called. Upstream streaming generation must terminate with `[DONE]`; EOF without `[DONE]` is treated as a truncated stream (ai-python emits a 502 error event `Chat completion streaming API ended unexpectedly.`, which surfaces on gateway streaming endpoints as the sanitized upstream error) and never as a successful `done`; empty/missing upstream `model` metadata falls back to the configured model. On upstream error after streaming starts, the gateway writes `data: {"error":{"message":"Upstream generation failed.","type":"server_error","code":"upstream_unavailable"}}` followed by `data: [DONE]` (no finish chunk; secrets/bodies are never logged); client disconnects stop silently without error/finish/`[DONE]`. Retrieval/validation errors before streaming return normal HTTP status with the OpenAI JSON error envelope. Streaming restores MDC `request_id` and is bounded by `RAG_STREAM_TIMEOUT_MS` (default 180000 ms).

```bash
curl -N http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"rag-chat","messages":[{"role":"user","content":"What is the warranty?"}],"stream":true}'
```

#### `GET /v1/models`

Permission: `read` (`read`, `query`, `ingest`, and `admin` roles are allowed). Returns `{"object":"list","data":[...]}` with entries `{"id":"...","object":"model","created":0,"owned_by":"hybrid-rag-engine-v2"}`. Ordering is deterministic: `ragv2` first; when health is `ok`, cloud/external embedding mode adds `effective_embedding_model`, ollama embedding mode adds the Ollama `effective_embedding_model`, and cloud/external generation mode adds `effective_text_model` (distinct, non-blank, not `ragv2`); demo mode or missing/unknown mode/blank non-string effective fields add no entry beyond `ragv2`. Discovery is best-effort: if ai-python is unreachable or health fails, the endpoint still returns `200` with at least `ragv2`. Unknown subpaths such as `/v1/models/foo` return a `404` OpenAI error envelope after permission checks.

```bash
curl -s http://localhost:8080/v1/models
```

```json
{"object":"list","data":[{"id":"ragv2","object":"model","created":0,"owned_by":"hybrid-rag-engine-v2"}]}
```

#### CORS and streaming

- `RAG_CORS_ALLOWED_ORIGINS` (gateway only, default empty): comma-separated exact `http`/`https` origins (`scheme://host[:port]`). Bracketed IPv6 literals such as `http://[::1]:3000` are supported; wildcards, missing hosts, non-http(s) schemes, paths (including trailing `/`), queries, fragments, userinfo, whitespace/control characters, empty list items, and invalid ports fail startup. Stored origins are normalized lowercase and deduplicated; explicit ports are preserved. Empty/unset keeps CORS disabled (no CORS headers).
- `RAG_CORS_MAX_AGE_SECONDS` (default 600): preflight cache seconds, integer `0..86400`; `0` is valid and disables caching; out-of-range or non-numeric values fail startup (no silent fallback).
- When enabled, a gateway CORS filter runs before body-limit, local-exposure, auth and rate-limit filters. Preflight `OPTIONS` from an allowed origin is answered without auth/body-limit checks. Allowed methods: `GET, POST, DELETE, OPTIONS`; allowed request headers: `Authorization, X-API-Key, Content-Type, Idempotency-Key, X-Request-Id`; exposed response headers: `X-Request-Id, Retry-After, Idempotent-Replayed, Location, X-Total-Count, Link`; credentials are not allowed. Allowed actual responses (including 401/403/413/429 filter errors) carry CORS headers. Disallowed origins, methods, or headers return `403 forbidden_origin` detail `Origin is not allowed.` without CORS headers (RFC 9457 Problem Details on non-OpenAI paths; OpenAI JSON envelope on OpenAI paths).
- Local-exposure Origin checks also accept an `Origin` present in the configured CORS allowlist (in addition to same-origin); the `Host` allowlist is unchanged. Malformed or unlisted hosts/origins are still rejected.
- `RAG_STREAM_TIMEOUT_MS` (default 180000): async timeout for SSE streaming responses (`/v1/query` and `/v1/chat/completions`).

```bash
# Preflight from an allowed origin (RAG_CORS_ALLOWED_ORIGINS=http://localhost:3000)
curl -i -X OPTIONS http://localhost:8080/v1/query \
  -H "Origin: http://localhost:3000" \
  -H "Access-Control-Request-Method: POST" \
  -H "Access-Control-Request-Headers: Authorization,Content-Type"
```

Compatibility subset summary: no `tools`/`functions`/`response_format`/`logprobs`/`modalities`/`audio`, no multimodal/content-array messages or tool roles, no conversation memory (only the last user message is used), `n` must be 1, and embedding `dimensions`/non-`float` encodings are rejected. Accepted sampling parameters are validated but ignored by generation. Signed webhooks/callbacks are explicitly deferred and not supported.

### Document listing and cursor pagination

`GET /v1/documents` always returns a bare JSON array of the authenticated tenant's documents ordered by `created_at DESC, doc_id DESC` (the `doc_id` tie-breaker makes equal timestamps deterministic), and always includes `X-Total-Count` with the tenant-scoped total document count.

```bash
# Complete list (existing unpaginated behavior) with X-Total-Count
curl -i http://localhost:8080/v1/documents

# First page: at most 2 documents, Link header points to the next page when more exist
curl -i "http://localhost:8080/v1/documents?limit=2"
# Link: </v1/documents?limit=2&cursor=djF8MjAyNi0wNC0wMVQwMDowMDowMFp8ZDU>; rel="next"

# Follow the opaque cursor; repeat until Link is absent
curl -i "http://localhost:8080/v1/documents?limit=2&cursor=djF8MjAyNi0wNC0wMVQwMDowMDowMFp8ZDU"
```

- `limit` is optional and must be an integer from `1` to `200`; values outside that range return `400 validation_error` with detail `limit must be between 1 and 200.` (non-integer values are also `400 validation_error`). When `limit` is omitted, behavior is the complete list as before.
- `cursor` is an opaque unpadded base64url token (max 512 characters) encoding `v1|<created_at Instant>|<doc_id>` with the instant year bounded to `0000`–`9999`, and is valid only with `limit`. `cursor` without `limit` returns `400 validation_error` with detail `cursor requires limit.`; malformed or out-of-range-year cursors return `400 validation_error` with detail `Invalid pagination cursor.`.
- When `limit` is present and more rows exist, the response includes `Link: </v1/documents?limit=<limit>&cursor=<next_cursor>>; rel="next"`. The final page (or an empty page beyond the end) has no `Link`; the body remains a bare JSON array in every case.
- Pagination is tenant-scoped and keyset-based: a cursor cannot skip duplicates or omit rows across equal timestamps, and it never exposes another tenant's documents or count. The opaque cursor is not a secret and carries no authorization; tenant identity always comes from the API key. A syntactically valid cursor produced for another tenant is accepted, but the keyset query and `X-Total-Count` stay scoped to the caller's tenant and leak nothing; no document-existence lookup is performed, so a page can continue even if the last returned document is deleted.
- Legacy `GET /api/documents` remains unchanged as an unpaginated full list for the UI (it ignores `limit`/`cursor` and does not set `X-Total-Count`/`Link`).

### Error codes

| Status | `code` | Meaning |
| --- | --- | --- |
| `400` | `validation_error` | Malformed JSON, unknown field (including `url`/`callback_url`), invalid `doc_id`/filename, invalid metadata or metadata filters, invalid query options (such as `mode`, weights, or rerank settings), or invalid pagination limit/cursor. |
| `401` | `unauthorized` | Missing or invalid API key; includes `WWW-Authenticate: Bearer realm="ragv2"`. |
| `403` | `forbidden` / `forbidden_host` / `forbidden_origin` | API key lacks required permission (`forbidden`), or local-exposure `Host` allowlist/same-origin `Origin` check failed (`forbidden_host`/`forbidden_origin`). |
| `404` | `not_found` | Unknown route or document. |
| `405` | `method_not_allowed` | Unsupported method for the route; includes `Allow`. |
| `406` | `not_acceptable` | Requested response content type is not supported for this route. |
| `409` | `conflict` | Embedding dimension mismatch with the existing index. |
| `413` | `payload_too_large` | Body/file over limit, chunk cap exceeded, or multipart request over 25 MiB. |
| `415` | `unsupported_media_type` | Unsupported `Content-Type`, multipart file extension, or upstream unparseable file type on `/v1/ingest`. |
| `422` | `unprocessable_entity` | File magic bytes do not match its extension, NUL bytes, invalid UTF-8, upstream parse failure, or images in demo mode. |
| `429` | `rate_limited` | Rate limit exceeded; includes `Retry-After`. |
| `500` | `internal_error` | Unexpected error (sanitized detail only). |
| `502` | `upstream_unavailable` | An upstream service failed (sanitized). |
| `503` | `service_unavailable` | Ingest concurrency busy or upstream temporarily unavailable; includes `Retry-After`. |

`POST /v1/embeddings`, `POST /v1/chat/completions`, and `GET /v1/models` (including unknown `/v1/models/...` subpaths) return the same codes inside the `application/json` OpenAI error envelope (`{"error":{"message","type","param","code"}}`) rather than RFC 9457 Problem Details, including for filter errors and CORS rejections.

## 8. Legacy `/api` and UI compatibility

The legacy `/api` contract and the built-in web UI are preserved for compatibility; the UI continues to use `/api`. Prefer `/v1` for new integrations.

| Area | Endpoints | Notes |
| --- | --- | --- |
| `/v1` (public contract) | `GET /v1/health`, `POST /v1/ingest`, `POST /v1/ingest/jobs`, `GET /v1/ingest/jobs/{job_id}`, `POST /v1/query`, `GET /v1/documents`, `GET/DELETE /v1/documents/{doc_id}`, `GET /v1/openapi.yaml` | `snake_case`, strict validation, RFC 9457 errors, `X-Request-Id`, security headers, lean responses. |
| `/api` (legacy/UI) | `GET /api/health`, `GET /api/documents` (unpaginated full list with additive `metadata`), `POST /api/documents` (multipart), `DELETE /api/documents/{docId}` (always `204`), `POST /api/query` (valid-typed advanced search fields are ignored/default; malformed advanced field types return `400 validation_error` `Malformed request body.`) | Uppercase statuses, exposes `error_message`, preserves upstream `detail`/`service` fields and legacy status mapping. |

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

`/api/health` returns sanitized fields only: `status`, `gateway {status, documents_in_db}`, `ai_python {status, api_key_configured, llm_api_key_configured, embedding_api_key_configured, mode, embedding_mode, generation_mode}`, and `engine_rust {status, document_count, chunk_count, embedding_dim}` (no URLs, models, or raw errors). It returns `200` only when both upstreams are `ok`, otherwise `503` with `status: "degraded"`. See [Health fields and UI labels](#health-fields-and-ui-labels) for mode values and UI labels.

Legacy `/api` error responses preserve the legacy `detail` and `service` fields additively while still using Problem Details JSON.

## 9. Authentication and exposure

By default the gateway binds to loopback: `GATEWAY_BIND=127.0.0.1` (Compose maps it to `RAG_EXPOSURE`). Local loopback without a key works for demos; while metrics are enabled (default), loopback exposure may also omit `RAG_METRICS_TOKEN`.

To expose the gateway on another interface, use a valid API key (32–256 characters, no whitespace or control characters) and a metrics token (16–256 characters, 32+ recommended) — or explicitly disable metrics with `RAG_METRICS_ENABLED=false`:

```bash
RAG_API_KEY=$(openssl rand -hex 32)
RAG_METRICS_TOKEN=$(openssl rand -hex 32)
GATEWAY_BIND=0.0.0.0 RAG_API_KEY="$RAG_API_KEY" RAG_METRICS_TOKEN="$RAG_METRICS_TOKEN" docker compose up -d --wait
```

If metrics are unwanted on the public deployment, replace `RAG_METRICS_TOKEN=...` with `RAG_METRICS_ENABLED=false` (gateway `/metrics` then returns `404`). With metrics enabled and non-loopback exposure, startup **fails closed** when `RAG_METRICS_TOKEN` is missing. Loopback exposure may omit the token while metrics remain enabled.

In PowerShell, set `$env:GATEWAY_BIND="0.0.0.0"`, `$env:RAG_API_KEY="..."`, and `$env:RAG_METRICS_TOKEN="..."` (or `$env:RAG_METRICS_ENABLED="false"`) before starting, or put them in `.env` (never commit `.env`). To generate random values in Windows PowerShell 5.1 or PowerShell 7:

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

| `RAG_AUTH_MODE` | Behavior |
| --- | --- |
| `auto` (default) | Loopback with no key: auth not required. Any configured key: auth required. Non-loopback exposure (`RAG_EXPOSURE` not loopback) without a valid key: **startup fails closed**. |
| `api_key` | Always require a valid key, even on loopback; missing key fails at startup. |
| `off` | Explicitly disables auth; logs a warning. Use only in trusted local development. |

Non-loopback exposure also requires a metrics token alongside the API key while metrics are enabled, or `RAG_METRICS_ENABLED=false`; see [section 11](#11-configuration-reference).

Key handling and rotation:

- `RAG_API_KEY` and optional `RAG_API_KEY_PREVIOUS` must be 32–256 characters with no whitespace/control characters; keys are compared by SHA-256 in constant time.
- During rotation, set the new key in `RAG_API_KEY` and the old one in `RAG_API_KEY_PREVIOUS`; both work until clients migrate, then remove `RAG_API_KEY_PREVIOUS`.
- Send `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`. If both are sent, Bearer wins. Keys in query strings are ignored/rejected.
- `RAG_API_KEY`, `RAG_API_KEY_PREVIOUS`, `RAG_API_KEYS`, and `RAG_API_KEYS_FILE` are injected only into `gateway-java`; they are never passed to `ai-python` or `engine-rust`.

### Multiple keys, tenants, and roles

Beyond the single legacy key, the gateway accepts a static multi-key registry (gateway-only; never sent upstream):

- `RAG_API_KEYS`: JSON array (1–256 entries) of objects with exactly `name`, `key`, `tenant`, and `roles`. Example (single-quoted, never commit real keys):

  ```bash
  RAG_API_KEYS='[{"name":"alpha","key":"replace-with-a-random-key-at-least-32-chars","tenant":"tenant-a","roles":["admin"]},{"name":"reader","key":"replace-with-another-random-key-32plus","tenant":"tenant-a","roles":["read"]}]'
  ```

- `RAG_API_KEYS_FILE`: path to a UTF-8 JSON file with the same shape, as an alternative to the env var. Setting both is a startup error. The file contains secrets: it must use mode `600`/restricted permissions and must never be committed.
- `name` and `tenant` must match `^[a-z0-9][a-z0-9._-]{0,31}$`; names and keys must be unique across all entries and the legacy keys. Keys use the same rules as legacy keys (32–256 characters, no whitespace/control characters). `roles` is a non-empty list of lowercase `admin`, `ingest`, `query`, `read`. Invalid configuration fails startup without printing key material; only SHA-256 hashes of keys are retained.
- Legacy mappings: `RAG_API_KEY` becomes identity `legacy` (tenant `default`, role `admin`) and `RAG_API_KEY_PREVIOUS` becomes `legacy-previous` (tenant `default`, role `admin`), so single-key deployments are unchanged. A multi-key-only configuration also satisfies the public-exposure and `api_key` startup requirements. In `auto` mode with local exposure, configuring any key (legacy or multi-key) switches loopback from open-local to requiring a key.
- Each key belongs to exactly one tenant, which is the isolation boundary for all document operations (ingest, list, get, delete, query — including legacy `/api/*`): the same `doc_id` may exist independently in different tenants and is never visible across tenants. Health document/chunk counts (`/v1/health`, `/api/health`) stay deployment-wide aggregates across all tenants and expose no tenant or document data.
- Permissions by role: `admin` grants all (`read`, `ingest`, `query`, `delete`); `ingest` grants `ingest` + `read`; `query` grants `query` + `read`; `read` grants `read`. Endpoint mapping: ingest endpoints require `ingest`, query endpoints require `query`, document reads require `read`, deletes require `delete` (admin only), and any other protected `/api`/`/v1` path requires `admin`. A valid key without the required permission returns `403 forbidden` ("API key lacks required permission '<permission>'.") and does not count as an auth failure; an invalid or missing key returns `401 unauthorized`. Public paths (`/healthz`, `/readyz`, `/api/health`, `/v1/health`, `/v1/openapi.yaml`) and UI/static paths stay public for any key or none.
- Rate limits: authenticated query/ingest requests are bucketed per key name (`key:<name>`), unauthenticated requests per client IP, and failed auth attempts per client IP (see section 10).
- Path classification for authentication, authorization, rate limits, JSON body limits, the OpenAI error envelope, and `/metrics` token checks uses the canonical in-application path (percent-decoded, matrix/`;` parameters removed, context path stripped — the same normalization Spring MVC routing applies). Encoded or matrix-parameter spellings such as `/%76%31/documents`, `/v1;/documents`, or `/metrics%3bfoo=1` therefore receive exactly the same protection as their plain forms; only the genuinely public paths above stay public under any spelling.

Additional guards and hardening:

- In local exposure, `Host` must match `RAG_ALLOWED_HOSTS` (default `localhost,127.0.0.1,[::1],gateway-java,host.docker.internal`); otherwise `403 forbidden_host`. If an `Origin` header is present, it must equal the request's same `scheme://Host` or appear in the configured `RAG_CORS_ALLOWED_ORIGINS` allowlist; otherwise `403 forbidden_origin`. CORS is disabled by default and emits no CORS headers until origins are configured (see [CORS and streaming](#cors-and-streaming)).
- Public exposure should sit behind a TLS reverse proxy that forwards the API key or terminates TLS and restricts access. The gateway itself does not terminate TLS.
- `/api/health`, `/healthz`, and `/readyz` are public for health checks and are sanitized. `/readyz` is the backend readiness endpoint; `/healthz` is liveness and `/v1/health` keeps its existing upstream-reachability contract.
- Error bodies and health responses never include stack traces, SQL, internal URLs/hosts, class names, models, or provider billing messages on `/v1`.

## 10. Limits, rate limits, and validation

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
| Document page size (`limit`) | 1–200 (omitted = full list); cursor max 512 chars | Query parameters on `GET /v1/documents` |
| Concurrent ingests | 1 (busy → `503` + `Retry-After: 1`) | `RAG_MAX_CONCURRENT_INGESTS` |
| Async ingest workers | 1 (range 1–8) | `RAG_ASYNC_INGEST_WORKERS` |
| Async ingest queue (QUEUED only) | 16 (range 1–1000; full → `503` + `Retry-After: 5`) | `RAG_ASYNC_INGEST_QUEUE_CAPACITY` |
| Async job retention | 168 hours (minimum 1) | `RAG_JOB_RETENTION_HOURS` |
| Async job cleanup interval | 3600000 ms (minimum 1000) | `RAG_JOB_CLEANUP_INTERVAL_MS` |
| Query rate limit | 60/min per client (`0` = unlimited) | `RAG_RATE_LIMIT_QUERY_PER_MINUTE` |
| Ingest rate limit | 10/min per client (`0` = unlimited) | `RAG_RATE_LIMIT_INGEST_PER_MINUTE` |
| Failed auth limit | 30/min per client (must be >= 1; `0` fails startup) | `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE` |
| CORS preflight max-age | 600 seconds (`0..86400`; empty origins = disabled) | `RAG_CORS_MAX_AGE_SECONDS`, `RAG_CORS_ALLOWED_ORIGINS` |
| Streaming async timeout | 180000 ms | `RAG_STREAM_TIMEOUT_MS` |
| Embedding inputs | 1..256 non-empty items (string or array); encoding_format `float` only | `POST /v1/embeddings` |
| Chat messages/content | 1..32 messages; 32000 chars per message; last user message ≤ query max | `POST /v1/chat/completions`, `RAG_MAX_QUERY_CHARS` |

Rate limits use in-memory token buckets; they reset when the gateway restarts. Authenticated query/ingest requests are keyed by API key name (`key:<name>`), so different keys have independent buckets; unauthenticated requests and failed-auth attempts are keyed by client address. Exceeding a limit returns `429 rate_limited` with `Retry-After`. Categories include `POST /v1/ingest/jobs` (ingest; idempotent replays consume tokens too, since limiting runs before the controller) and `POST /v1/query`, `POST /v1/embeddings`, and `POST /v1/chat/completions` (query; streaming requests consume the same query bucket). Load, benchmark, and soak runs against a running gateway need raised limits for the test stack only (`RAG_RATE_LIMIT_QUERY_PER_MINUTE`, `RAG_RATE_LIMIT_INGEST_PER_MINUTE`, `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE`). Ingest-enabled soak runs at concurrency N also need `RAG_MAX_CONCURRENT_INGESTS` >= N (default 1 returns `503 service_unavailable` when busy), or use `--no-ingest`; see [BENCHMARKS.md](BENCHMARKS.md) and [OPERATIONS.md §4](OPERATIONS.md#4-soak-tests).

**Validation and upgrade note:** numeric limits no longer silently fall back to defaults when non-positive or out of range. Query and ingest rate limits accept `0` = unlimited/disabled; failed-auth rate limiting must be at least 1 (`0` or negative fails startup); `RAG_MAX_CONCURRENT_INGESTS` and the other positive limits reject non-positive values; job settings (`RAG_ASYNC_INGEST_WORKERS` 1-8, `RAG_ASYNC_INGEST_QUEUE_CAPACITY` 1-1000, `RAG_JOB_RETENTION_HOURS` >=1, `RAG_JOB_CLEANUP_INTERVAL_MS` >=1000) fail startup when out of range; `EMBED_BATCH_SIZE` must be an integer `1..256` (default 32). Existing configurations that used `0` expecting the old default must remove the variable or set an explicit positive value. [ENV_REFERENCE.md](ENV_REFERENCE.md) includes a commented **backend tuning profile** starting point (for example query 600/min, ingest 120/min, concurrency 4, workers 2, queue 64); it is guidance, not a default, and rate-limit buckets are in-memory per key and reset on restart.

Validation highlights:

- `doc_id`: `^[A-Za-z0-9._-]{1,64}$`; `.` and `..` rejected.
- JSON ingest filename: `.md`/`.txt` only, default `notes.md`, ≤255 characters, no path separators/NUL/control characters.
- Multipart filenames: `/v1` rejects path separators with `400 validation_error` (no path stripping/sanitization); only legacy `/api` sanitizes path components (strips directories). Extension allowlist `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`; magic bytes verified for PDF/PNG/JPEG/WebP; text validated as UTF-8 without NUL.
- Query `top_k` is clamped to `1..20` (not an error); invalid `mode` is `400`.
- Unknown JSON fields (including `url`, `callback_url`, and similar) are rejected with `400 validation_error`. URL ingestion and webhooks/signed callbacks remain deferred/unsupported; configurable CORS is available (disabled by default) as documented above.
- `POST /v1/embeddings` accepts `model`, `input` (non-empty string or 1..256 non-empty strings), `encoding_format` (`float` only), `dimensions` (must be absent/null) and `user`; unknown fields and invalid values return `400 validation_error` in the OpenAI error envelope. `POST /v1/chat/completions` accepts `messages` (1..32 strict role/content objects; last non-blank user message is the RAG question), optional `model`, `stream`, `stream_options`, `temperature`, `top_p`, `max_tokens`, `max_completion_tokens`, `presence_penalty`, `frequency_penalty`, `seed` (signed 64-bit integral), `stop` (string or 1..4 strings, each ≤256), `user`, and `n` (must be 1); unsupported `tools`/`functions`/`response_format`/`logprobs`/`modalities`/`audio` return `400` with `Field '<name>' is not supported.` and other unknown fields return `Unknown field '<safe>' is not allowed.`. Accepted generation parameters are validated but ignored by the fixed RAG generation settings, history is ignored except the last user message, and empty knowledge bases return the existing fallback answer.
- CORS: `RAG_CORS_ALLOWED_ORIGINS` accepts comma-separated exact `http`/`https` origins with bracketed IPv6 support, no wildcard/path/query/fragment/userinfo/control characters/empty items; `RAG_CORS_MAX_AGE_SECONDS` must be `0..86400` (default 600). Invalid values fail gateway startup. Empty origins disable CORS and emit no CORS headers; when enabled, rejected origins/methods/headers return `403 forbidden_origin` detail `Origin is not allowed.` without CORS headers, and preflight handling runs before auth/body limits. `RAG_STREAM_TIMEOUT_MS` defaults to 180000 ms for SSE streaming.
- Document metadata is optional flat string key/value data: at most 32 entries, keys `^[A-Za-z0-9._-]{1,64}$`, values strings up to 256 characters without ISO control characters, and compact serialized JSON at most 4096 UTF-8 bytes. Omitted or JSON `null` metadata means `{}`. Metadata is tenant-scoped and never visible to other tenants; replacing a document replaces its metadata.
- Query `metadata_filters` uses the same count/key/value/serialized-size limits; every key/value pair must match (AND). JSON `null` or `{}` means no filter, and a missing key in a document's metadata excludes it. Filters only narrow results within the authenticated tenant.
- Query `vector_weight`/`bm25_weight` default to `1.0` each, accept finite JSON numbers in `0..100` with a positive effective sum, and are ignored in `vector`/`bm25` modes. Strings, booleans, negative values, values above `100`, non-finite results (for example `1e999`), or a zero sum return `400 validation_error`.
- Query `rerank` accepts `"none"` (default) or `"mmr"`; JSON `null` is treated as absent/none. `rerank_lambda` accepts a finite JSON number in `[0,1]`, defaults to `0.7` only with `rerank=mmr`, and returns `400` with `rerank_lambda requires rerank=mmr` when supplied without MMR. MMR with `mode=bm25` returns `400` with `rerank=mmr requires vector or hybrid mode`. MMR is deterministic, offline, needs no extra model weights, returns `top_k` distinct hits, and preserves original score fields. Legacy `/api/query` ignores valid-typed advanced search fields and keeps base-field defaults; malformed advanced field types fail binding with `400 validation_error` `Malformed request body.`.
- Document listing pagination: `limit` must be an integer `1..200` (otherwise `400` with `limit must be between 1 and 200.`); `cursor` is valid only with `limit` (`cursor requires limit.`) and malformed/out-of-range-year cursors return `400` with `Invalid pagination cursor.`. Cursors are opaque unpadded base64url strings (max 512 characters; instant year `0000`–`9999`) and never bypass tenant scoping; foreign-tenant cursors are accepted syntactically but return only the caller's tenant-scoped page/count.
- Tenant isolation comes from the authenticated key's tenant (section 9): `doc_ids` is only a retrieval filter within that tenant, not an authorization boundary. With only the legacy key or open-local mode, everything belongs to the `default` tenant, as before.

## 11. Configuration reference

All variables are optional unless noted. `.env` is read by Docker Compose at the repository root; never commit `.env`. [`.env.example`](../.env.example) is the minimal starter with commented provider blocks; [ENV_REFERENCE.md](ENV_REFERENCE.md) contains the complete annotated reference for every variable.

### AI mode and providers (`ai-python`)

- `AI_MODE=auto|demo|external` (default `auto`) — legacy global mode; still used as the fallback when the per-capability providers are `auto`.
- `EMBEDDING_PROVIDER=auto|demo|cloud|ollama` (default `auto`) — embedding capability override.
- `LLM_PROVIDER=auto|demo|cloud` (default `auto`) — answer-generation capability override.
- `OLLAMA_BASE_URL=http://localhost:11434` (default in `ai-python`; Compose sets `http://ollama:11434`) — Ollama base URL used when `embedding_mode=ollama`.
- `OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b` — Ollama embedding model (`qwen3-embedding:0.6b|4b|8b` tiers; see section 6).
- OpenCode Go: `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL` (OpenCode key only with OpenCode-designated/same-origin endpoints).
- Generic: `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL` (explicit URLs required; same-origin embedding reuse only with explicit `EMBEDDING_URL`; unsafe pairings fail startup).
- Ollama: use with the `compose.ollama.yaml` overlay or a reachable host Ollama; see [Local embeddings with Ollama](#6-local-embeddings-with-ollama). No embedding API key is required for the native Ollama path.
- Batching/chunking: `EMBED_BATCH_SIZE=32`, `CHUNK_SIZE=800`, `CHUNK_OVERLAP=120`.

### Gateway binding, auth, limits

- `GATEWAY_BIND=127.0.0.1`, `GATEWAY_PORT=8080`; Compose maps `GATEWAY_BIND` to `RAG_EXPOSURE`.
- `RAG_AUTH_MODE=auto`, `RAG_API_KEY`, `RAG_API_KEY_PREVIOUS`, `RAG_ALLOWED_HOSTS`.
- `RAG_CORS_ALLOWED_ORIGINS` (comma-separated exact http/https origins; default empty = CORS disabled, no CORS headers; invalid values fail startup), `RAG_CORS_MAX_AGE_SECONDS` (`0..86400`, default 600; invalid values fail startup), `RAG_STREAM_TIMEOUT_MS` (SSE async timeout ms, default 180000).
- Timeouts: `AI_PYTHON_TIMEOUT_MS` (gateway read timeout per ai-python request, default 120000; covers all sequential embedding batches for `/embed`), `ENGINE_RUST_TIMEOUT_MS` (gateway read timeout per engine-rust request, default 60000), `RAG_HEALTH_PROBE_TIMEOUT_MS` (per-upstream readiness/model-probe budget, default 2000), `LLM_TIMEOUT_SECONDS` (ai-python per LLM call/image-description/stream read-gap timeout, default 60), and `EMBEDDING_TIMEOUT_SECONDS` (ai-python per embedding batch/Ollama call timeout, default 60). Invalid/non-positive values fail startup. Size `AI_PYTHON_TIMEOUT_MS` to cover expected total embed batch time (`ceil(chunks / EMBED_BATCH_SIZE) * expected batch latency`), keep `LLM_TIMEOUT_SECONDS * 1000 < AI_PYTHON_TIMEOUT_MS`, and keep `RAG_STREAM_TIMEOUT_MS` above the expected total stream time (gateway warns at startup if it is below `AI_PYTHON_TIMEOUT_MS`; `rag.timeouts.stream-timeout-ms` is validation/warning-only while `spring.mvc.async.request-timeout` remains the runtime async timeout).
- `RAG_METRICS_ENABLED` (`true`|`false`, default `true`; gateway-only) and `RAG_METRICS_TOKEN` (16–256 characters, no whitespace/control characters, 32+ recommended; default empty; gateway-only). When metrics are enabled, `/metrics` requires `Authorization: Bearer <token>` if a token is configured; `RAG_METRICS_ENABLED=false` disables `/metrics` (`404`) and removes the token requirement. With metrics enabled and non-loopback exposure, startup fails closed unless `RAG_METRICS_TOKEN` is set; loopback exposure may omit it. Invalid tokens fail startup, and the token is never sent to `ai-python`/Ollama.
- `RAG_API_KEYS` (JSON array, gateway only), `RAG_API_KEYS_FILE` (UTF-8 JSON file path, mode `600`/restricted permissions; mutually exclusive with `RAG_API_KEYS`) — see section 9.
- `RAG_MAX_FILE_BYTES`, `RAG_MAX_CHUNKS_PER_DOC`, `RAG_MAX_QUERY_CHARS`, `RAG_MAX_JSON_BYTES`, `RAG_MAX_INGEST_JSON_BYTES`, `RAG_MAX_DOC_IDS`, `RAG_MAX_CONCURRENT_INGESTS` (non-positive values fail startup; note the fixed Spring multipart caps of 20MB per file / 25MB per request still bound multipart uploads even if `RAG_MAX_FILE_BYTES` is raised).
- `RAG_RATE_LIMIT_QUERY_PER_MINUTE`, `RAG_RATE_LIMIT_INGEST_PER_MINUTE` (`0` = unlimited), `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE` (>=1; `0` fails startup).
- `EMBED_BATCH_SIZE` (ai-python, integer 1..256, default 32; invalid values fail startup).
- Asynchronous ingest jobs (gateway only): `RAG_ASYNC_INGEST_WORKERS` (1–8, default 1), `RAG_ASYNC_INGEST_QUEUE_CAPACITY` (1–1000 QUEUED jobs, default 16), `RAG_JOB_RETENTION_HOURS` (≥1, default 168), `RAG_JOB_CLEANUP_INTERVAL_MS` (≥1000, default 3600000). Out-of-range values fail gateway startup.

### Images and resources

- `RAGV2_IMAGE_PREFIX` (default `ghcr.io/fareloj`; override for a fork/custom registry), `RAGV2_VERSION` (default `0.3.1`), `RAGV2_SOURCE_URL`.
- `AI_PYTHON_CPUS`, `AI_PYTHON_MEMORY_LIMIT`, `ENGINE_RUST_CPUS`, `ENGINE_RUST_MEMORY_LIMIT`, `GATEWAY_JAVA_CPUS`, `GATEWAY_JAVA_MEMORY_LIMIT`.
- `OLLAMA_CPUS` (default `2.0`), `OLLAMA_MEMORY_LIMIT` (default `2g`) — resource limits for the optional `compose.ollama.yaml` Ollama service; raise for the 4b/8b tiers (section 6). The overlay sets `OLLAMA_HOST=0.0.0.0:11434` internally.

## 12. Persistence, backup, and restore

Two named volumes hold all state and must be backed up and restored **together**:

Schema migrations: the gateway H2 schema is managed by Flyway (`db/migration/`). `V1__baseline.sql` recreates the pre-existing (≤0.2.0) `documents` table, `V2__tenancy.sql` converts it to a composite `(tenant_id, doc_id)` primary key, copying existing rows into the `default` tenant (existing databases are baselined at version 1, so no documents are lost), and `V3__document_metadata.sql` adds the `metadata_json` column with default `'{}'` so existing rows start with empty metadata, and `V4__ingest_jobs.sql` creates the asynchronous ingest job table: job rows keyed by UUID with tenant, optional idempotency key (unique per tenant together with `tenant_id`), request hash, document/filename/content-type/size, metadata JSON, the payload stored as a BLOB while queued/running (cleared on terminal states), status/stage/chunk/error fields, and created/updated/started/finished timestamps. Terminal jobs are removed by retention cleanup (see Asynchronous ingest jobs), which also releases their idempotency keys. The Rust index snapshot likewise gained a per-chunk `tenant_id` and `metadata` map; snapshots written before these changes load as tenant `default` with empty metadata. Back up the two volumes together (below) so gateway metadata and the engine index stay consistent across the migration.

- `gateway_data` → `/data` in `gateway-java` (H2 metadata)
- `rust_index_data` → `/data` in `engine-rust` (`index.json`)

Compose prefixes logical volume names with the project name (by default the repository folder name). For a folder named `ragv2`, the usual names are `ragv2_gateway_data` and `ragv2_rust_index_data`. Confirm actual names with:

```bash
docker volume ls --filter name=ragv2
```

If your project name differs (for example due to the folder name or `-p` / `COMPOSE_PROJECT_NAME`), substitute the names in the commands below. `docker compose config --volumes` lists only logical names, without the prefix.

### Validated backup/restore scripts (recommended)

- Container discovery uses `docker compose ps --all -q`, so stopped/exited stack containers are still found for partially stopped stacks (a running container is preferred if multiple IDs exist for a service). Only services that were running are stopped and restarted. The cross-platform scripts automate the manual procedure below with checksum/manifest validation, stop/restart of only the previously running stateful services, and `10001:10001` ownership restoration. They never archive `.env` by default and never run `docker compose down -v`:

```bash
# Bash (Linux/macOS/Git Bash; requires Python 3 for manifest JSON)
bash scripts/backup.sh --output ./backups --yes
bash scripts/backup.sh --output ./backups --yes --project myproject --include-ollama
bash scripts/restore.sh --from ./backups/ragv2-backup-<timestamp> --yes
bash scripts/backup.sh --dry-run   # validate/discover and print the plan only
```

```powershell
# PowerShell 5.1+ / pwsh (native JSON; no Python needed)
pwsh -File scripts/backup.ps1 -Output .\backups -Yes
pwsh -File scripts/restore.ps1 -From .\backups\ragv2-backup-<timestamp> -Yes
```

Notes:

- Backup creates `ragv2-backup-<UTC timestamp>/` with `gateway-data.tar.gz`, `rust-index-data.tar.gz` (plus `ollama-data.tar.gz` only with `--include-ollama`/`-IncludeOllama`) and `manifest.json` (`format_version: 1`, volumes, per-file `bytes`/`sha256`, `include_ollama`, `services_running`). Default output is `./backups`.
- `--project NAME`/`-Project NAME` (or a non-empty `COMPOSE_PROJECT_NAME`) selects a non-default Compose project. Without `--yes`/`-Yes` the scripts prompt interactively; non-interactive runs without `--yes` fail instead of hanging.
- Restore validates the manifest format, byte sizes and SHA-256 checksums, tar integrity, and that manifest volume names equal the currently discovered volumes **before** stopping anything; any mismatch aborts with a clear error. `--dry-run`/`-DryRun` performs the same validation and prints the plan without stopping or extracting.
- Bash streams tar archives through the gateway image (no bind-mounted output paths); PowerShell bind-mounts the backup directory with forward-slash host paths (`<host>:/backup`). Bash on Ubuntu + Docker is the reference E2E path (CI smoke job); PowerShell real-mount behavior is **not** validated outside the stub suites (`scripts/test_backup_restore.ps1`) — no real-mount E2E is claimed for the PowerShell scripts — see [OPERATIONS.md](OPERATIONS.md).
- Config (`.env`) is intentionally excluded: back it up separately through your secret store, never commit or print it.
- Stub tests: `bash scripts/test_backup_restore.sh` and `pwsh -NoProfile -File scripts/test_backup_restore.ps1` (also Windows PowerShell 5.1). CI runs them on Ubuntu Bash, Ubuntu/Windows `pwsh`, and Windows PowerShell 5.1; PowerShell real-mount behavior remains stub-validated only (the real Docker backup/restore E2E uses Bash on Ubuntu in the smoke job).

Manual fallback (kept for reference; prefer the scripts above):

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

### Hardened containers and volume ownership (upgrades from ≤0.2.0)

The runtime images run as non-root uid/gid `10001` (`ragv2`). Compose mounts their root filesystems read-only, provides a `tmpfs` at `/tmp`, drops all Linux capabilities, and keeps `no-new-privileges`. The Ollama overlay is hardened the same way, with models staying in `ollama_data`. Fresh named volumes are initialized with uid/gid `10001` ownership automatically.

Named volumes created by images `<= 0.2.0` are root-owned, so a hardened container may fail with permission errors under `/data` (gateway H2 database or Rust `index.json`). Before the first start of hardened images (or once after upgrading an existing deployment), fix ownership in place with the helper containers; no volume deletion or data reset is needed:

```bash
docker compose run --rm --no-deps --user 0 --cap-add CHOWN --entrypoint sh gateway-java -c 'chown -R 10001:10001 /data'
docker compose run --rm --no-deps --user 0 --cap-add CHOWN --entrypoint sh engine-rust -c 'chown -R 10001:10001 /data'
```

Because the hardened services set `cap_drop: ALL`, the one-time helper must explicitly add back only `CAP_CHOWN` with `--cap-add CHOWN`. Add the same Compose overlay flags you normally use (for example include `-f compose.ollama.yaml` only if using the Ollama overlay, and `-f compose.dev.yaml` when using the local-build overlay). Do **not** run `docker compose down -v` for this migration; the ownership fix preserves all documents, the index, and cached Ollama models. After the ownership fix, start or restart the stack normally.

## 13. Development and testing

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
sh ./mvn-retry.sh test    # Linux/macOS/Git Bash; retries transient Maven failures
mvn -B test               # direct invocation when Maven is available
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

Soak-test the running stack (public `/v1` path, standard library only; see [OPERATIONS.md §4](OPERATIONS.md#4-soak-tests) for options, report schema, and the nightly workflow):

```bash
# Harness tests
python -m unittest discover -s scripts -p "test_soak.py" -v

# Raise the gateway rate limits and ingest concurrency (>= workers) for the test stack,
# then run the soak harness. Use --no-ingest for health/query-only runs without raising concurrency.
RAG_RATE_LIMIT_QUERY_PER_MINUTE=10000 \
RAG_RATE_LIMIT_INGEST_PER_MINUTE=10000 \
RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE=10000 \
RAG_MAX_CONCURRENT_INGESTS=4 \
docker compose -f compose.yaml -f compose.dev.yaml up -d --build --wait
python scripts/soak_test.py --base-url http://localhost:8080 \
  --duration 30 --concurrency 4 --json-report soak-report.json
```

The soak harness cycles `/v1/health` and BM25 no-match `/v1/query` requests, periodically ingests/reads/deletes unique `soak-*` documents (disabled by `--no-ingest`), and exits nonzero when the error-rate or p95-latency thresholds are exceeded. Periodic ingest cycles share `RAG_MAX_CONCURRENT_INGESTS` with other ingests, so an ingest-enabled soak at `--concurrency 4` needs `RAG_MAX_CONCURRENT_INGESTS` >= 4 (default 1 returns `503 service_unavailable` busy errors) or `--no-ingest`. Deadline checks are cooperative: an in-flight cycle finishes before its worker exits (bounded by the 10-second per-request timeout), so runs may end slightly after `--duration`. Percentiles use nearest-rank (same as `benchmark.py`); an empty sample is `0.0`. Report-write failures print an error and exit `1`; requests use direct connections ignoring `http_proxy`/`https_proxy`/system proxy settings. On `SIGINT` workers stop, queued failed-delete cleanup is attempted, a partial summary is printed, and the process exits `130` without writing a JSON report or traceback. It never prints or writes the API key: pass `--api-key` or explicitly export `RAG_API_KEY` in the shell (`export RAG_API_KEY="<gateway-api-key>"`; `soak_test.py` does not read `.env`), sent only as `Authorization: Bearer`, never in the URL.

### Testing matrix

CI (`.github/workflows/ci.yml`) runs the same assertions on Ubuntu and Windows with per-job `timeout-minutes`; the PR concurrency group cancels obsolete runs:

| Platform | Unit, harness, and script tests | Docker E2E |
| --- | --- | --- |
| Ubuntu Linux (CI) | Python, Java, and Rust unit suites; benchmark, soak, and monitoring harness tests; Bash script tests (`test_mvn_retry.sh`, `test_setup.sh`, `test_backup_restore.sh`); PowerShell setup/backup-restore stub tests under `pwsh`; UI status labels | Compose config validation (no `.env`), demo Docker smoke (non-root/read-only checks) with backup/restore E2E, and Ollama smoke |
| Windows (CI) | Python, Java, and Rust unit suites; benchmark, soak, and monitoring harness tests; PowerShell setup/backup-restore stub tests under both `pwsh` and Windows PowerShell 5.1 (mandatory); Java runs `sh ./mvn-retry.sh test` via Git Bash (`shell: bash`) | None — Compose validation, Docker smoke, backup/restore E2E, and Ollama smoke are Ubuntu-only |
| Windows (local) | Same unit/harness and PowerShell script tests (PowerShell 5.1 and `pwsh` if installed); Bash script tests and Java retry wrapper via Git Bash | Manual Docker Desktop checks only; CI Docker E2E remains Ubuntu-only |

`*.sh` files are pinned to LF in `.gitattributes` so `mvn-retry.sh` works under Git Bash on Windows; on a pre-existing Windows worktree run `git add --renormalize .` (or re-checkout) once, while fresh checkouts/CI get LF. PowerShell scripts stay Windows PowerShell 5.1-compatible. The Python/Java/Rust matrix uses `ubuntu-latest` and `windows-latest`; the scripts job matrix runs Bash tests on Ubuntu and PowerShell tests on Ubuntu `pwsh`, Windows `pwsh`, and Windows PowerShell 5.1.

CI and release:

- `.github/workflows/ci.yml` runs the Linux/Windows unit matrix above (Python, Java, Rust, harness tests, and script tests), validates `compose.yaml`/`compose.dev.yaml`/`compose.benchmark.yaml`/`compose.ollama.yaml` without `.env` and UI status labels in an Ubuntu-only job, executes a demo-mode Docker smoke test with the local-build overlay that asserts non-root/read-only containers and backup/restore E2E, and runs an `ollama-smoke` job that builds the dev+Ollama overlays, validates hardened `ollama-pull`, pulls `qwen3-embedding:0.6b`, asserts `embedding_mode=ollama`/`generation_mode=demo` and read-only Ollama, and runs the end-to-end smoke test.
- `.github/workflows/nightly.yml` runs daily (03:00 UTC) and on `workflow_dispatch`: it starts the dev demo stack with raised `RAG_RATE_LIMIT_*` overrides and `RAG_MAX_CONCURRENT_INGESTS=4` matching the soak worker concurrency, runs `scripts/soak_test.py` for 15 seconds at concurrency 4, uploads `soak-report.json` whenever it exists, prints stack logs on failure, and removes the disposable stack with `down -v --remove-orphans`.
- `.github/workflows/security.yml` and `.github/workflows/codeql.yml` run scheduled Trivy, CodeQL, and SBOM checks; see [Supply chain checks, attestations, and dependency updates](#supply-chain-checks-attestations-and-dependency-updates). `.github/workflows/release.yml` runs on tags `v*` and publishes the three multi-arch images to GHCR with `<version>` and `sha-<7>` tags plus SBOM/provenance attestations.

Local Docker usage without `.env`: always pass `-f compose.yaml -f compose.dev.yaml` when building locally; `docker compose config` works without a `.env` file.

## 14. Troubleshooting

- **Gateway not ready:** check `docker compose ps` and `docker compose logs gateway-java ai-python engine-rust`; wait for health checks (gateway `start_period` is 30s).
- **`401 unauthorized`:** set `RAG_API_KEY` as `Authorization: Bearer <key>` or `X-API-Key: <key>`; never append it to the URL. In the UI, enter it in the API key field.
- **`403 forbidden_host` / `forbidden_origin`:** you are using a custom hostname or origin in local mode; add a hostname to `RAG_ALLOWED_HOSTS`, add an allowed cross-origin frontend to `RAG_CORS_ALLOWED_ORIGINS` (exact `scheme://host[:port]`; empty keeps CORS disabled), or use `GATEWAY_BIND=0.0.0.0` with a valid key and `RAG_METRICS_TOKEN` (or `RAG_METRICS_ENABLED=false`) for non-loopback access. Invalid `RAG_CORS_MAX_AGE_SECONDS`/origins fail startup with a configuration error.
- **`RAG_METRICS_TOKEN is required when metrics are enabled and RAG_EXPOSURE is not local.`:** non-loopback exposure (`GATEWAY_BIND` not loopback) with metrics enabled (default) fails closed without `RAG_METRICS_TOKEN`; set both `RAG_API_KEY` and `RAG_METRICS_TOKEN` for public exposure, or explicitly set `RAG_METRICS_ENABLED=false`. Loopback exposure may omit the token.
- **`409 conflict` / `Embedding dimension mismatch`:** you switched demo ↔ external, changed providers with a different embedding dimension, or changed Ollama embedding tier on existing volumes. Back up if needed, run `docker compose down -v` (with all overlays used, including `compose.ollama.yaml` and `compose.dev.yaml`), and start again. Remember `-v` also deletes the `ollama_data` model cache, so re-pull the model locally; see [Switching providers, reset, and dimension 409](#switching-providers-reset-and-dimension-409).
- **Images fail in demo mode:** image parsing requires an external vision-capable provider; demo returns `501` from `ai-python` and `/v1/ingest` maps it to `422 unprocessable_entity` (legacy `/api` preserves `501`).
- **`502 upstream_unavailable` / `503 service_unavailable`:** check service logs and provider credentials/URLs; `/v1` intentionally hides provider details. For `503` with `Retry-After: 1`, an ingest is already running (default concurrency is 1) or an upstream is rate limited/unavailable.
- **`413 payload_too_large`:** check file/text size (20 MiB), ingest JSON size (21 MiB), multipart request (25 MiB), or chunk count (`RAG_MAX_CHUNKS_PER_DOC`, default 1000).
- **`422 unprocessable_entity`:** file bytes do not match its extension/magic bytes, text contains NUL, or text is not valid UTF-8.
- **Windows `curl` looks wrong:** PowerShell 5.1 aliases `curl` to `Invoke-WebRequest`; use `curl.exe` or `Invoke-RestMethod`.
- **GHCR pull fails:** make sure the `v*` tag was published, use the correct `RAGV2_IMAGE_PREFIX` (default `ghcr.io/fareloj`), and make packages public or run `docker login ghcr.io`. Otherwise use the local-build overlay.
- **Port already in use:** set `GATEWAY_PORT` (for example `8081`) and restart.
- **Local Ollama issues (model missing, pull failures, memory, GPU, logs, `api_key_configured`):** see [Local Ollama troubleshooting](#local-ollama-troubleshooting) in section 6. The container healthcheck is `ollama list`; Ollama has no host port by design, so only `gateway-java` can conflict on `GATEWAY_PORT`.
- **Local embeddings fail in release mode:** `v0.2.0+` release images include this feature; if pinned to older `RAGV2_VERSION=0.1.0`, upgrade to `0.3.1` (default) or build with the dev overlay (`-f compose.dev.yaml` or setup `--dev`/`-Dev`).

## 15. License

Hybrid RAG Engine v2 is distributed under the **MIT License**. See [LICENSE](../LICENSE).
