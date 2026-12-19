# Hybrid RAG Engine v2 — Operations Guide

This guide covers running Hybrid RAG Engine v2 observably and operably:
Prometheus metrics, structured logs with `X-Request-Id` correlation, alert
rules, validated backup/restore, soak tests, and the CI matrix. For API and
deployment details see [USAGE.md](USAGE.md).

## 1. Metrics (`/metrics`)

Every service exposes Prometheus text exposition at `/metrics` on its
existing internal port. No new host-published ports are added; scrape the
services over the Compose network (see `ops/monitoring/prometheus.yml`).

| Service | Endpoint | Content-Type | Notes |
| --- | --- | --- | --- |
| `gateway-java` | `gateway-java:8080/metrics` | `text/plain; version=0.0.4; charset=utf-8` | Actuator/Micrometer; optional bearer token (below). |
| `ai-python` | `ai-python:8001/metrics` | `text/plain; version=1.0.0; charset=utf-8` | `prometheus-client` `CONTENT_TYPE_LATEST` (the locked 0.27.x series emits format 1.0.0, unlike the 0.0.4 gateway/Rust exposition). |
| `engine-rust` | `engine-rust:8002/metrics` | `text/plain; version=0.0.4; charset=utf-8` | Hand-rolled registry; no extra metrics crates. |

Series (label values are route templates or fixed enums — never document
ids, query strings, or other high-cardinality/file identifiers):

- **gateway-java:** `http_server_requests_seconds_*` (labels `status`,
  `uri`, `le`); `rag_ingest_requests_total{outcome}`,
  `rag_ingest_stage_seconds{stage}`, `rag_query_stage_seconds{stage}`,
  `rag_upstream_failures_total{service}`,
  `rag_rate_limit_rejections_total{category}`, `rag_ingest_jobs_total{outcome}`,
  gauges `rag_ingest_jobs_queued` / `rag_ingest_jobs_running`.
  Background health fan-out failures are not counted as upstream failures
  (health polls return an `unreachable` map by design and would flood the
  alert); only operation-call error paths increment `rag_upstream_failures_total`.
- **ai-python:** `rag_http_requests_total{method,route,status}`,
  `rag_http_request_duration_seconds{method,route}`,
  `rag_upstream_requests_total{operation,outcome}`,
  `rag_upstream_request_duration_seconds{operation}`,
  `rag_ollama_model_missing_total`, `rag_stream_requests_total`.
  Route is a fixed template (`/parse`, `/embed`, `/generate`,
  `/generate/stream`, `/health`, `/metrics`, else `other`); `/metrics`
  itself is excluded from the HTTP metrics.
- **engine-rust:** `rag_http_requests_total{method,route,status}`,
  `rag_http_request_duration_seconds_bucket{method,route,le}` (plus `_sum`/`_count`),
  `rag_search_requests_total{status}`, `rag_index_changes_total{operation}`,
  `rag_chunk_requests_total`, gauges `rag_documents`, `rag_chunks`,
  `rag_embedding_dim`. `/metrics` is excluded from HTTP metrics.

### Gateway metrics security

- `RAG_METRICS_ENABLED=false` makes gateway `/metrics` return `404` (Actuator
  endpoint disabled); it is the only supported way to turn metrics off.
- `RAG_METRICS_TOKEN` (16–256 chars, no whitespace/control characters; 32+
  recommended) makes `/metrics` require `Authorization: Bearer <token>`
  (constant-time comparison, `401` with `WWW-Authenticate` on failure).
- Fail-closed: with metrics enabled and non-local `RAG_EXPOSURE`, startup
  fails unless a token is set. Local loopback exposure may leave it empty.
- The token is gateway-only: it is never passed to `ai-python` or Ollama and
  never logged. In `ops/monitoring/prometheus.yml`, supply it via
  Prometheus `authorization.credentials_file` (commented example) — never
  inline a token/secret in the scrape config.

### Scraping and alerts

`ops/monitoring/prometheus.yml` defines 15s scrape jobs for all three
services. `ops/monitoring/alerts.yml` defines rule group `ragv2`:

| Alert | Condition | Duration | Severity |
| --- | --- | --- | --- |
| `RagServiceDown` | `up == 0` | 2m | critical |
| `RagGatewayHigh5xxRate` | 5xx ratio `> 0.05` (`http_server_requests_seconds_count{status=~"5.."}`) | 5m | warning |
| `RagGatewayHighLatencyP95` | p95 `> 2s` (`http_server_requests_seconds_bucket`, excluding `/metrics`) | 10m | warning |
| `RagIngestQueueBacklog` | `rag_ingest_jobs_queued > 10` | 10m | warning |
| `RagIngestJobFailures` | `increase(rag_ingest_jobs_total{outcome="failed"}[15m]) > 3` | 0m | warning |
| `RagUpstreamFailures` | `increase(rag_upstream_failures_total[5m]) > 5` | 0m | warning |

Alert expressions reference only metrics/labels the services actually
export (asserted against the live gateway exposition in
`MetricsExposureTest`). `python scripts/test_monitoring.py` (stdlib only)
validates the scrape jobs, alert names/expressions, the exported-metric
whitelist, label names (`status`, `uri`, `le`, `outcome`), and that no
inline secrets appear in the ops assets.

## 2. Structured logs and request correlation

All services log single-line JSON to stdout. Clients may send
`X-Request-Id` matching `^[A-Za-z0-9._-]{1,64}$`; otherwise each service
generates a UUID. The id is echoed on responses and propagated
gateway → `ai-python`/`engine-rust` on upstream calls (including
streaming). Async ingest workers use the job id as `request_id`. Background
health fan-out (`RagOrchestrator.health()` virtual threads) does not
propagate `request_id` — a known, documented gap.

Common completion event: `request completed` with `method`, `path`
(without query string), `status`, and `duration_ms`.

- **gateway-java** (Spring Boot `logstash` format): `@timestamp`, `level`,
  `logger_name`, `message`, plus top-level `request_id` from MDC (the
  request fields are inside `message`). Async streaming responses emit
  their single completion log from the streaming writer finalizer with
  status `200` and total duration.
- **ai-python:** `timestamp` (UTC), `level`, `service: "ai-python"`,
  `logger`, `message`, `request_id`, and request fields as top-level keys.
  Unhandled exceptions before a response starts return a correlated
  plain-text `500` with `X-Request-Id`; cancellations log status `499`.
  Exception info contributes only `exception_type` (never message or
  traceback); uvicorn `color_message` is omitted. Runtime uses
  `--no-access-log` so no plain access lines appear.
- **engine-rust** (`tracing-subscriber` JSON): fields nest under `fields`
  with `target: "request"`
  (`fields.message`, `fields.request_id`, `fields.method`, `fields.path`,
  `fields.status`, `fields.duration_ms`). `/metrics` scrapes still return
  `X-Request-Id` but skip the completion log to avoid scrape noise.

No service logs API keys, `Authorization` headers, request bodies, or
document text.

## 3. Backup and restore

Validated scripts stop only the stateful services (`gateway-java`,
`engine-rust`, plus `ollama` only with `--include-ollama`), archive the
named volumes with the gateway image as a root helper, checksum the
archives (SHA-256) and write `manifest.json`, then restart exactly the
services that were previously running (waiting for health). Restore
validates the manifest format, byte sizes, checksums, and tar integrity —
and that manifest volume names equal the currently discovered volumes —
**before** stopping anything, then clears each volume, extracts, and
restores `10001:10001` ownership for gateway/Rust data (Ollama data stays
root-owned). Neither script archives `.env` by default nor ever invokes
`docker compose down -v`.

```bash
bash scripts/backup.sh --output ./backups --yes
bash scripts/restore.sh --from ./backups/ragv2-backup-<timestamp> --yes
```

```powershell
pwsh -File scripts/backup.ps1 -Output .\backups -Yes
pwsh -File scripts/restore.ps1 -From .\backups\ragv2-backup-<timestamp> -Yes
```

Use `--project NAME` (or `COMPOSE_PROJECT_NAME`) for non-default Compose
projects. `--dry-run` validates and prints the plan without stopping or
writing anything. Health waits accept `healthy`, or `running` when a
container defines no healthcheck (the inspect format falls back to the
state status). Bash uses streaming stdin/stdout tar helpers and
requires Python >= 3.6 (`python3`, falling back to `python`) for manifest JSON;
PowerShell uses a forward-slash bind-mounted backup directory
(`<host>:/backup`, read-only for tar validation),
native `ConvertTo-Json`/`ConvertFrom-Json`, and JSON `docker inspect`
output (avoiding PowerShell 5.1 native-argument quoting pitfalls with Go
templates). PowerShell discovery reads only the image, project label,
mounts, and state fields from that JSON — never `Config.Env` — and error
messages never dump the inspect object. The PowerShell scripts are
PowerShell 5.1-compatible (no PS7-only operators). Bash on Ubuntu + Docker
is the reference path for real Docker E2E (the CI smoke job, section 5).
PowerShell real-mount behavior is **not** validated outside the stub
suites: no real-mount E2E is claimed for the PowerShell scripts (they are
stub-tested only). Stub suites (run locally; wiring into the CI matrix
lands with the remaining Front 4 tasks):
`scripts/test_backup_restore.sh` and `scripts/test_backup_restore.ps1`.
Keep manual volume commands in [USAGE.md §12](USAGE.md#12-persistence-backup-and-restore)
as a fallback reference.

## 4. Soak tests

The soak harness (`scripts/soak_test.py`, stdlib only, added with the
remaining Front 4 tasks) exercises the published gateway:
periodic health/query cycles plus ingest/read/delete cycles, reporting
request counts, error rate, and p50/p95/p99 latencies, and failing on the
configured error-rate/p95 thresholds. Raise the gateway rate limits
(`RAG_RATE_LIMIT_*`) for load runs and never print the API key. A nightly
workflow will run it against the demo stack and upload the JSON report;
see `scripts/test_soak.py` for the harness tests once added.

## 5. CI matrix and Docker smoke

GitHub Actions (`.github/workflows/ci.yml`) runs the Python, Java, and
Rust unit suites, benchmark-harness tests, setup-script tests, Compose
config validation (with no `.env`), and — on Ubuntu — Docker smoke jobs.
The monitoring/backup-restore stub suites are run locally for now; wiring
them (and the full Linux/Windows matrix) into CI lands with the remaining
Front 4 tasks (Task 12). The smoke job additionally exercises real
backup/restore on the dev stack: ingest `backup-doc` (containing a unique
token; asserted readable before backup), run
`bash scripts/backup.sh --output "$RUNNER_TEMP/rag-backups" --yes`, ingest
`after-backup-doc` (containing its own unique token), restore with
`bash scripts/restore.sh --from "$backup_dir" --yes`, then verify
`/healthz` and `/api/health` are ok, `backup-doc` is present,
`after-backup-doc` returns 404, a BM25 `POST /v1/query` for the first token
returns `backup-doc` in `sources` (proving the Rust index was restored,
not just gateway metadata), and a BM25 query for the after-backup token
returns no sources at all (proving the post-backup document is absent from
the restored index, not just from metadata). On failure the job prints the
backup directory listing and a manifest summary (volume names/sizes/checksum
prefixes only — no secrets). Heavy Docker/Ollama
validation is CI-only; locally, prefer the stub suites and Compose config
checks with an empty temp env file.
