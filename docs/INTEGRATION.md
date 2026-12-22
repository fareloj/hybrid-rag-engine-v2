# Backend Integration Guide

This guide shows how a backend can call the Hybrid RAG Engine v2 `/v1` API. It uses only `curl`, Python 3 standard-library modules, and Node 18+ built-in `fetch`; no extra client libraries are required.

Windows PowerShell users: copy-pasteable `Invoke-RestMethod` ingest/query examples are in the [README Quick start](../README.md#4-ingest-and-query-via-the-api); the `curl` commands below target Bash/Git Bash, while the Python snippets run on any OS.

For full endpoint/schema details see the static OpenAPI contract at `http://localhost:8080/v1/openapi.yaml` or `gateway-java/src/main/resources/static/v1/openapi.yaml`. For deployment, authentication, and limits reference see [USAGE.md](USAGE.md).

## 1. Start the gateway and configure authentication

Set a strong key (32+ characters) and require auth even on loopback:

```bash
export RAG_API_KEY="replace-with-a-random-key-at-least-32-chars"
export RAG_AUTH_MODE=api_key
docker compose up -d --wait
curl -s http://localhost:8080/healthz
curl -s http://localhost:8080/v1/health
```

```powershell
$env:RAG_API_KEY = "replace-with-a-random-key-at-least-32-chars"
$env:RAG_AUTH_MODE = "api_key"
docker compose up -d --wait
curl.exe -s http://localhost:8080/healthz
```

All protected endpoints accept `Authorization: Bearer <key>` (primary) or `X-API-Key: <key>`; query-string keys are never accepted. Use `X-API-Key` only when a client cannot set an Authorization header. The default local exposure binds to `127.0.0.1:8080`; see the deployment checklist below before exposing it.

For local development, the examples below use `http://localhost:8080` and the environment variable `RAG_API_KEY`:

```bash
export BASE_URL="http://localhost:8080"
export RAG_API_KEY="replace-with-a-random-key-at-least-32-chars"
```

## 2. Synchronous ingest

`POST /v1/ingest` waits for parse, chunk, embed, and index before returning. Use a deterministic `doc_id` so retries safely replace the same document.

```bash
curl -sS -X POST "$BASE_URL/v1/ingest" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "text": "Warranty policy: the warranty period is 12 months for all products.",
    "filename": "faq.md",
    "doc_id": "faq",
    "metadata": {"source": "faq"}
  }'
```

Response (`201` new, `200` replace):

```json
{"doc_id":"faq","filename":"faq.md","status":"ready","chunks":1,"created":true}
```

Multipart upload uses the same endpoint with `-F "file=@document.pdf" -F "doc_id=manual"`; supported formats are `.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, and `.webp`.

### Python 3 standard-library example

Save this snippet as `ingest.py` and run it with `python3 ingest.py` (or `python ingest.py` on Windows).

```python
import json
import os
import urllib.request

BASE_URL = os.environ.get("BASE_URL", "http://localhost:8080")
API_KEY = os.environ["RAG_API_KEY"]

def post_json(path, payload, extra_headers=None):
    headers = {
        "Authorization": f"Bearer {API_KEY}",
        "Content-Type": "application/json",
        "X-Request-Id": "backend-ingest-faq",
    }
    if extra_headers:
        headers.update(extra_headers)
    request = urllib.request.Request(
        BASE_URL + path,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=120) as response:
        return response.status, dict(response.headers), json.load(response)

status, headers, body = post_json(
    "/v1/ingest",
    {
        "text": "Warranty policy: the warranty period is 12 months for all products.",
        "filename": "faq.md",
        "doc_id": "faq",
        "metadata": {"source": "faq"},
    },
)
print(status, body)
```

## 3. Asynchronous ingest, idempotency, and polling

For larger documents or batch imports, enqueue with `POST /v1/ingest/jobs`. Send an `Idempotency-Key` to make retries safe.

```bash
curl -sS -i -X POST "$BASE_URL/v1/ingest/jobs" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Idempotency-Key: faq-import-2026-001" \
  -H "Content-Type: application/json" \
  -d '{
    "text": "Warranty policy: the warranty period is 12 months for all products.",
    "filename": "faq.md",
    "doc_id": "faq",
    "metadata": {"source": "faq"}
  }'
```

The gateway returns `202 Accepted` with a `Location` header and a job body:

```json
{
  "job_id": "550e8400-e29b-41d4-a716-446655440000",
  "status": "queued",
  "stage": null,
  "doc_id": "faq",
  "filename": "faq.md",
  "created": null,
  "chunks": null,
  "error": null
}
```

Poll `GET /v1/ingest/jobs/{job_id}` until `status` is `succeeded` or `failed`; `stage` progresses through `parse`, `chunk`, `embed`, and `index`.

```bash
curl -sS "$BASE_URL/v1/ingest/jobs/550e8400-e29b-41d4-a716-446655440000" \
  -H "Authorization: Bearer $RAG_API_KEY"
```

- Replaying the same `Idempotency-Key` with the same canonical request returns `200` with `Idempotent-Replayed: true`.
- Reusing a key with a different body returns `409 idempotency_conflict` (non-retryable).
- A full queue returns `503 service_unavailable` with `Retry-After: 5`.
- Terminal jobs and idempotency keys expire after `RAG_JOB_RETENTION_HOURS` (default 168); handle `404` after retention.

### Node 18+ fetch example (enqueue + poll)

Save this snippet as `enqueue.mjs` (top-level `await` requires ESM, not a CommonJS `.js` file) and run it with `node enqueue.mjs`.

```javascript
const baseUrl = process.env.BASE_URL ?? "http://localhost:8080";
const apiKey = process.env.RAG_API_KEY;
const headers = {
  Authorization: `Bearer ${apiKey}`,
  "Content-Type": "application/json",
  "Idempotency-Key": "faq-import-2026-001",
  "X-Request-Id": "backend-ingest-faq",
};

const enqueue = await fetch(`${baseUrl}/v1/ingest/jobs`, {
  method: "POST",
  headers,
  body: JSON.stringify({
    text: "Warranty policy: the warranty period is 12 months for all products.",
    filename: "faq.md",
    doc_id: "faq",
    metadata: { source: "faq" },
  }),
});
if (!enqueue.ok) throw new Error(`enqueue failed: ${enqueue.status} ${await enqueue.text()}`);
const job = await enqueue.json();
console.log("job_id:", job.job_id, "location:", enqueue.headers.get("location"));

let status = job.status;
while (status === "queued" || status === "running") {
  await new Promise((resolve) => setTimeout(resolve, 1000));
  const poll = await fetch(`${baseUrl}/v1/ingest/jobs/${job.job_id}`, {
    headers: { Authorization: `Bearer ${apiKey}` },
  });
  if (!poll.ok) throw new Error(`poll failed: ${poll.status} ${await poll.text()}`);
  const current = await poll.json();
  status = current.status;
  console.log("status:", status, "stage:", current.stage);
  if (status === "failed") throw new Error(JSON.stringify(current.error));
}
```

## 4. Query and streaming

```bash
curl -sS -X POST "$BASE_URL/v1/query" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{
    "question": "What is the warranty period?",
    "top_k": 5,
    "mode": "hybrid",
    "doc_ids": ["faq"],
    "metadata_filters": {"source": "faq"},
    "vector_weight": 1.0,
    "bm25_weight": 1.0,
    "rerank": "mmr",
    "rerank_lambda": 0.7
  }'
```

The response contains `answer`, `model`, `mode`, and `sources` (each with `citation_id`, `doc_id`, `filename`, `chunk_index`, `snippet`, and `score`). Zero hits return `200` with the fallback answer, `model: null`, and `sources: []`.

`rerank` is optional (`"none"` default or `"mmr"`); `rerank_lambda` (`0.0`-`1.0`, default `0.7`) is valid only with `"rerank": "mmr"`. MMR requires `mode` `vector` or `hybrid` (`mode: "bm25"` with MMR returns `400 validation_error`) and is deterministic/offline with no extra model weights. `/v1` sources expose only `score`.

Set `"stream": true` to receive SSE events:

```bash
curl -N -sS -X POST "$BASE_URL/v1/query" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{"question":"What is the warranty period?","stream":true}'
```

```text
event: sources
data: {"mode":"hybrid","sources":[...]}

event: delta
data: {"text":"..."}

event: done
data: {"model":"...","mode":"hybrid","usage":{...}}
```

Retrieval/validation errors happen before SSE starts and use normal HTTP errors; a mid-stream failure emits `event: error` with a sanitized error object and closes without `done`. The stream lifetime is bounded by `RAG_STREAM_TIMEOUT_MS` (default 180000 ms).

### Python 3 SSE parser example

Save this snippet as `stream.py` and run it with `python3 stream.py` (or `python stream.py` on Windows).

```python
import json
import os
import urllib.request

BASE_URL = os.environ.get("BASE_URL", "http://localhost:8080")
API_KEY = os.environ["RAG_API_KEY"]
request = urllib.request.Request(
    BASE_URL + "/v1/query",
    data=json.dumps({"question": "What is the warranty period?", "stream": True}).encode("utf-8"),
    headers={
        "Authorization": f"Bearer {API_KEY}",
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
    },
    method="POST",
)
with urllib.request.urlopen(request, timeout=180) as response:
    event = None
    for raw in response:
        line = raw.decode("utf-8").rstrip("\r\n")
        if line.startswith("event: "):
            event = line[7:]
        elif line.startswith("data: ") and event:
            payload = json.loads(line[6:])
            print(event, payload)
```

## 5. OpenAI-compatible subset

```bash
curl -sS "$BASE_URL/v1/models" -H "Authorization: Bearer $RAG_API_KEY"

curl -sS -X POST "$BASE_URL/v1/embeddings" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{"input":["hello world"],"encoding_format":"float"}'

curl -sS -X POST "$BASE_URL/v1/chat/completions" \
  -H "Authorization: Bearer $RAG_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{"model":"ragv2","messages":[{"role":"user","content":"What is the warranty?"}]}'
```

Add `"stream": true` to `/v1/chat/completions` for SSE chunks ending with `data: [DONE]`.

This is a deliberate subset: tools/functions, `response_format`, `logprobs`, multimodal content, and `n != 1` are rejected with `400`; accepted generation parameters are validated but ignored by the fixed RAG settings; history is ignored except for the last user message; model aliases are ignored. `/v1/models` always includes `ragv2` and only advertises models appropriate for the active mode.

## 6. Errors, retries, and request IDs

Non-OpenAI `/v1` paths return RFC 9457 `application/problem+json` bodies with `type`, `title`, `status`, `detail`, `code`, `request_id`, and `instance`. OpenAI paths return `{"error":{"message","type","param","code"}}`.

| Status | Retry? | Meaning |
| --- | --- | --- |
| `400` | No | Malformed JSON or validation error (unknown fields, invalid options). |
| `401`/`403` | No | Missing/invalid key, RBAC permission, host/origin check, or CORS rejection. |
| `404` | No | Unknown route/document/job (including expired jobs). |
| `409` | No | Embedding-dimension conflict or `idempotency_conflict`. |
| `413` | No | Payload/file/chunk cap exceeded. |
| `415` | No | Unsupported media type/file extension. |
| `422` | No | File content could not be parsed/processed (including images in demo mode). |
| `429` | Yes | Rate limit; honor `Retry-After`. |
| `502` | No | Upstream transport/5xx/timeout (reserved for upstream failures). |
| `503` | Yes | Ingest concurrency busy, queue full, or upstream temporarily unavailable; honor `Retry-After`. |

Send your own `X-Request-Id` matching `[A-Za-z0-9._-]{1,64}` and log it with responses; the gateway echoes it and includes it in structured logs. Retry only `429` and `503` (honoring `Retry-After`); never retry `409`, request validation errors, or `502` (reserved for upstream transport/5xx/timeout failures).

## 7. Effective ingest limits

- Request/file caps: 20 MiB file/text, 25 MiB multipart request, 21 MiB ingest JSON body.
- Default chunk cap: `1000` chunks per document (`RAG_MAX_CHUNKS_PER_DOC`) with `CHUNK_SIZE=800` and `CHUNK_OVERLAP=120`. That caps effective text around 0.6-0.8 MB regardless of the 20 MiB file limit; split large documents or raise `RAG_MAX_CHUNKS_PER_DOC`/`CHUNK_SIZE` deliberately.
- Supported formats: `.pdf`, `.md`, `.txt` plus images (`.png`, `.jpg`, `.jpeg`, `.webp`) when a vision-capable provider is configured. There is no OCR, `.docx`, HTML, CSV, or URL ingestion.
- Default rate limits: query 60/min, ingest 10/min, auth failures 30/min; ingest concurrency 1; async workers 1; queue capacity 16. See [ENV_REFERENCE.md](ENV_REFERENCE.md) for a documented backend tuning profile starting point (not defaults).

## 8. Deployment and security checklist

- Always set `RAG_API_KEY` (32-256 chars) and `RAG_AUTH_MODE=api_key` for backend use; never rely on open-local mode outside trusted development.
- Static keys/tenants are loaded at boot (max 256); use one gateway per security boundary or pre-provision bounded tenants via `RAG_API_KEYS`/`RAG_API_KEYS_FILE` (mode 600). `doc_ids`/`metadata_filters` are not authorization boundaries.
- Add backend/proxy hostnames to `RAG_ALLOWED_HOSTS`; configure `RAG_CORS_ALLOWED_ORIGINS` only for browser clients.
- Set a metrics token (or disable metrics) for non-loopback exposure; put public deployments behind TLS.
- Deploy a single gateway instance with its paired metadata/index volumes; H2 metadata and the Rust index are not an HA cluster. Back up both volumes together and never use `down -v` casually.
- Keep provider credentials paired with matching endpoints; `OPENCODE_GO_KEY` is only for OpenCode-designated/same-origin endpoints, generic keys require explicit URLs, and `LLM_API_KEY` may be reused for embeddings only when `EMBEDDING_URL` is explicit and same-origin with `LLM_CHAT_URL`; otherwise configure `EMBEDDING_API_KEY` explicitly (see [`.env.example`](../.env.example), [ENV_REFERENCE.md](ENV_REFERENCE.md), and [USAGE.md](USAGE.md)).
- Call `/readyz` for backend readiness (bounded upstream/provider checks); `/healthz` is liveness and `/v1/health` reports upstream reachability.
