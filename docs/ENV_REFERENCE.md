# Environment Reference

Complete annotated reference for every optional Hybrid RAG Engine v2 setting. The minimal provider starter is [.env.example](../.env.example); copy any needed lines into .env and never commit .env.

```text
# =============================================================================
# Hybrid RAG Engine v2 - Full Environment Reference
# =============================================================================
# Minimal starter: copy `.env.example` to `.env`, uncomment one provider block,
# and set a key. This file is the complete annotated reference for all optional
# gateway, security, metrics, limits, timeout, job, provider, image, and
# resource settings; copy any needed lines into `.env`. Never commit `.env`.
# With no `.env` (or `.env.example` copied as-is) the stack runs in demo mode:
# deterministic 384-d embeddings + extractive answers, with no external calls.
# Docker Compose at the repository root reads `.env` automatically if present.

# --- AI mode ---
# auto    : demo when no provider key is set, external when any key is present (default)
# demo    : force offline deterministic demo mode (no network calls; images unsupported)
# external: require a provider key (returns 503 if no key is configured)
AI_MODE=auto

# --- Gateway bind/exposure & authentication ---
# The gateway is published on 127.0.0.1 only by default. Set to 0.0.0.0 to expose it;
# compose maps GATEWAY_BIND into RAG_EXPOSURE. Non-loopback exposure requires a valid
# RAG_API_KEY and, while metrics are enabled (default), a RAG_METRICS_TOKEN (or set
# RAG_METRICS_ENABLED=false); otherwise the gateway fails at startup. Loopback exposure
# may omit the metrics token.
GATEWAY_BIND=127.0.0.1
GATEWAY_PORT=8080
# auto (default): no key needed on loopback; any key enables Bearer/X-API-Key auth;
# non-loopback exposure requires a key. api_key: always require a key. off: disabled (dev only).
RAG_AUTH_MODE=auto
# 32..256 characters, no whitespace/control characters. Never commit a real key.
# RAG_API_KEY=replace-with-a-random-key-at-least-32-chars
# Optional previous key accepted during rotation (both keys work until removed):
# RAG_API_KEY_PREVIOUS=replace-with-the-previous-key-at-least-32-chars
# Optional multi-key tenants (gateway only; never sent to ai-python/Ollama).
# JSON array (1-256 entries) of objects with exactly name, key, tenant and roles.
# name and tenant must match ^[a-z0-9][a-z0-9._-]{0,31}$; name is unique across
# entries and the legacy names, key (32-256 chars, no whitespace/control
# characters) is unique across all legacy/configured keys, and tenant only
# needs to match the pattern (multiple keys may share one tenant, as below).
# roles is a non-empty
# list from admin|ingest|query|read (lowercase only). Setting both RAG_API_KEYS
# and RAG_API_KEYS_FILE is a startup error. Legacy mappings: RAG_API_KEY is the
# identity "legacy" (tenant "default", role admin) and RAG_API_KEY_PREVIOUS is
# "legacy-previous" (tenant "default", role admin). Example (single-quoted):
# RAG_API_KEYS='[{"name":"alpha","key":"replace-with-a-random-key-at-least-32-chars","tenant":"tenant-a","roles":["admin"]},{"name":"reader","key":"replace-with-another-random-key-32plus","tenant":"tenant-a","roles":["read"]}]'
# Alternative: RAG_API_KEYS_FILE=/run/secrets/rag-api-keys.json — a UTF-8 JSON
# file with the same shape. It contains secrets: require mode 600/restricted
# permissions and never commit it. Health document/chunk counts remain
# deployment-wide aggregate counts across all tenants.
# Host allowlist used by the local-exposure Host/Origin guard:
# RAG_ALLOWED_HOSTS=localhost,127.0.0.1,[::1],gateway-java,host.docker.internal

# --- CORS and streaming (gateway only) ---
# Comma-separated exact http/https origins (scheme://host[:port]); bracketed IPv6
# literals supported; no wildcards, paths, queries, fragments or userinfo.
# Empty/unset keeps CORS disabled (no CORS headers). Invalid values fail startup.
# RAG_CORS_ALLOWED_ORIGINS=http://localhost:3000,https://app.example
# Preflight max-age seconds 0..86400 (default 600; 0 disables preflight caching).
RAG_CORS_MAX_AGE_SECONDS=600
# Async timeout for SSE streaming (/v1/query stream and /v1/chat/completions stream) in ms.
RAG_STREAM_TIMEOUT_MS=180000
# Gateway read timeouts (ms) for upstream calls and bounded health/readiness probes.
AI_PYTHON_TIMEOUT_MS=120000
ENGINE_RUST_TIMEOUT_MS=60000
RAG_HEALTH_PROBE_TIMEOUT_MS=2000
# Provider HTTP timeouts (ai-python, seconds): per LLM call (including image description
# and streaming read gap) and per embedding batch (including Ollama embeddings).
LLM_TIMEOUT_SECONDS=60
EMBEDDING_TIMEOUT_SECONDS=60

# --- Prometheus metrics (gateway only; never sent to ai-python/Ollama) ---
# GET /metrics is enabled by default. Set false to disable it (returns 404) and skip
# the non-loopback token requirement.
RAG_METRICS_ENABLED=true
# Optional bearer token for /metrics on loopback; REQUIRED at startup when metrics are
# enabled and exposure is non-loopback (RAG_EXPOSURE not local), alongside RAG_API_KEY.
# 16-256 chars, no whitespace/control; >=32 recommended. For public exposure generate
# it with RAG_METRICS_TOKEN=$(openssl rand -hex 32) (never commit the token).
# RAG_METRICS_TOKEN=replace-with-a-random-metrics-token-at-least-32-chars

# --- Limits and rate limiting (gateway) ---
RAG_MAX_FILE_BYTES=20971520
RAG_MAX_CHUNKS_PER_DOC=1000
RAG_MAX_QUERY_CHARS=4000
RAG_MAX_JSON_BYTES=65536
RAG_MAX_INGEST_JSON_BYTES=22020096
RAG_MAX_DOC_IDS=100
RAG_MAX_CONCURRENT_INGESTS=1
# Query/ingest rate limits accept 0 = disabled/unlimited; failed-auth limit must be >= 1
# (0 or negative fails gateway startup; 0 no longer silently means "use the default").
RAG_RATE_LIMIT_QUERY_PER_MINUTE=60
RAG_RATE_LIMIT_INGEST_PER_MINUTE=10
RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE=30
# Backend tuning profile starting point (NOT defaults; single-tenant backends):
# RAG_RATE_LIMIT_QUERY_PER_MINUTE=600
# RAG_RATE_LIMIT_INGEST_PER_MINUTE=120
# RAG_MAX_CONCURRENT_INGESTS=4
# RAG_ASYNC_INGEST_WORKERS=2
# RAG_ASYNC_INGEST_QUEUE_CAPACITY=64

# --- Asynchronous ingest jobs (gateway only) ---
# Worker threads 1..8 (default 1); QUEUED job capacity 1..1000 (default 16).
RAG_ASYNC_INGEST_WORKERS=1
RAG_ASYNC_INGEST_QUEUE_CAPACITY=16
# Terminal jobs (and their idempotency keys) are kept this many hours (default 168).
RAG_JOB_RETENTION_HOURS=168
# Expired-job cleanup interval in milliseconds (default 3600000, minimum 1000).
RAG_JOB_CLEANUP_INTERVAL_MS=3600000

# --- Chunking / embedding batching ---
CHUNK_SIZE=800
CHUNK_OVERLAP=120
EMBED_BATCH_SIZE=32

# --- Provider selection (optional per-capability overrides) ---
# Leave unset (auto) to resolve both capabilities from AI_MODE above.
# Allowed values: EMBEDDING_PROVIDER=auto|demo|cloud|ollama
#                 LLM_PROVIDER=auto|demo|cloud
# EMBEDDING_PROVIDER=auto
# LLM_PROVIDER=auto
# Ollama settings (used when EMBEDDING_PROVIDER=ollama; requires compose.ollama.yaml):
# OLLAMA_BASE_URL=http://ollama:11434
# OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b

# --- Release image pinning (optional; defaults live in compose.yaml) ---
# RAGV2_IMAGE_PREFIX=ghcr.io/fareloj
# RAGV2_VERSION=0.3.0
# RAGV2_SOURCE_URL=https://github.com/fareloj/hybrid-rag-engine-v2

# --- Container resource limits (optional; defaults live in compose.yaml) ---
# AI_PYTHON_CPUS=1.0
# AI_PYTHON_MEMORY_LIMIT=512m
# ENGINE_RUST_CPUS=1.0
# ENGINE_RUST_MEMORY_LIMIT=512m
# GATEWAY_JAVA_CPUS=1.0
# GATEWAY_JAVA_MEMORY_LIMIT=768m
# OLLAMA_CPUS=2.0
# OLLAMA_MEMORY_LIMIT=2g

# =============================================================================
# AI Providers — uncomment ONE block and configure a key to leave demo mode
# =============================================================================

# --- Option 1: OpenCode Go Inference API ---
# OPENCODE_GO_KEY is only used with OpenCode endpoints (defaults or ENDPOINT_*); do not pair
# it with LLM_CHAT_URL/EMBEDDING_URL on a different origin.
# OPENCODE_GO_KEY=your-opencode-api-key-here
# ENDPOINT_OPENCODE=https://opencode.ai/inference/go/openai/v1/embeddings
# ENDPOINT_TEXT_OPENCODE=https://opencode.ai/inference/go/openai/v1/chat/completions
# EMBEDDING=gemini-embedding-2
# TEXT_MODEL=deepseek-v4.1-flash

# --- Option 2: Generic OpenAI-compatible provider (OpenAI / Gemini / OpenRouter / Groq) ---
# Generic variables take precedence over OPENCODE_* ones. LLM_API_KEY requires LLM_CHAT_URL;
# EMBEDDING_API_KEY requires EMBEDDING_URL. LLM_API_KEY may be reused for embeddings only when
# EMBEDDING_URL is explicitly set and has the same-origin as LLM_CHAT_URL (otherwise set
# EMBEDDING_API_KEY explicitly).
# LLM_API_KEY=your-key-here
# LLM_CHAT_URL=https://generativelanguage.googleapis.com/v1beta/openai/chat/completions
# LLM_MODEL=gemini-2.5-flash
# EMBEDDING_API_KEY=your-embedding-key-here
# EMBEDDING_URL=https://generativelanguage.googleapis.com/v1beta/openai/embeddings
# EMBEDDING_MODEL=gemini-embedding-001

# --- Option 3: Ollama local embeddings (optional compose.ollama.yaml overlay) ---
# Not included by default. Ollama runs internal-only (no host port) with models in
# the ollama_data volume. Pull the model explicitly first (idempotent when cached),
# then start the stack (plain `up` does not pull the model):
#   docker compose -f compose.yaml -f compose.ollama.yaml --profile pull run --rm ollama-pull
#   docker compose -f compose.yaml -f compose.ollama.yaml up -d --wait
# Add `-f compose.dev.yaml` to both commands for a local build instead of GHCR images.
# Model tiers (first pull downloads the model; host needs matching disk/RAM):
#   qwen3-embedding:0.6b  ~639 MB (default)
#   qwen3-embedding:4b    ~2.5 GB (raise OLLAMA_CPUS / OLLAMA_MEMORY_LIMIT)
#   qwen3-embedding:8b    ~4.7 GB (raise OLLAMA_CPUS / OLLAMA_MEMORY_LIMIT)
# GPU is not auto-configured; CPU is the default.
#
# Local embeddings + demo extractive answers (no cloud key):
# EMBEDDING_PROVIDER=ollama
# LLM_PROVIDER=demo
# OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b
# OLLAMA_BASE_URL=http://ollama:11434
#
# Local embeddings + cloud answers: keep the embedding settings above and add
# LLM_PROVIDER=cloud plus one cloud chat provider from Option 1 or Option 2
# (only the LLM/chat key, URL, and model are needed; no embedding API key is used).
#
# Manual host Ollama fallback (without the overlay), if already reachable from
# the container: keep EMBEDDING_PROVIDER=ollama and set
# OLLAMA_BASE_URL=http://host.docker.internal:11434
#
# WARNING: switching embedding provider or model makes existing indexed vectors
# incompatible. Reset with `docker compose down -v` (deletes data volumes) or
# re-ingest all documents before querying.

# --- OpenAI-compatible gateway endpoints (examples assume demo mode) ---
# Model alias and capabilities:
# curl -s http://localhost:8080/v1/models
# Embeddings (model is an accepted alias; usage omitted in demo mode):
# curl -s http://localhost:8080/v1/embeddings \
#   -H "Content-Type: application/json" \
#   -d '{"model":"text-embedding-alias","input":["hello world"]}'
# RAG-backed chat completion (conversation history ignored except last user message):
# curl -s http://localhost:8080/v1/chat/completions \
#   -H "Content-Type: application/json" \
#   -d '{"model":"rag-chat","messages":[{"role":"user","content":"What is the warranty?"}]}'
# Streaming chat (SSE chat.completion.chunk lines ending with data: [DONE]):
# curl -N http://localhost:8080/v1/chat/completions \
#   -H "Content-Type: application/json" \
#   -d '{"model":"rag-chat","stream":true,"messages":[{"role":"user","content":"What is the warranty?"}]}'
# Streaming /v1/query (SSE sources/delta/done events; non-stream JSON unchanged):
# curl -N http://localhost:8080/v1/query \
#   -H "Content-Type: application/json" \
#   -d '{"question":"What is the warranty?","stream":true}'
# When a gateway key is configured, add -H "Authorization: Bearer $RAG_API_KEY".
# Compatibility subset: no tools/functions, multimodal/content arrays, tool roles or n>1;
# accepted sampling parameters are validated but generation uses fixed RAG settings;
# signed webhooks/callbacks are not supported.
```
