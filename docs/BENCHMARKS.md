# Benchmarks

End-to-end benchmark results for **Hybrid RAG Engine v2 v0.1.0** running the released multi-arch GHCR images in demo mode.

- Harness: [`scripts/benchmark.py`](../scripts/benchmark.py) (Python standard library only)
- Unit/integration tests: [`scripts/test_benchmark.py`](../scripts/test_benchmark.py)
- Raw results: [`benchmarks/v0.1.0-demo-run1.json`](benchmarks/v0.1.0-demo-run1.json) and [`benchmarks/v0.1.0-demo-run2.json`](benchmarks/v0.1.0-demo-run2.json)

These numbers measure the public `/v1` API (gateway → Python AI → Rust engine) in offline demo mode; they do not measure an external LLM provider.

## Environment

| Item | Value |
| --- | --- |
| Date (UTC) | 2026-12-19 |
| Host OS | Windows 11 Pro 10.0.26300 (64-bit) |
| Host CPU | AMD Ryzen 5 5500, 6 cores / 12 logical processors |
| Host RAM | 16 GB (15.9 GB reported) |
| Docker engine | Docker Desktop 29.10.1 (Linux containers) |
| Docker VM resources | 12 CPUs, 8,269,877,248 bytes RAM (~7.7 GiB) |
| Benchmark client | Python 3.12.10 on host, stdlib `http.client` with one persistent connection per worker |
| Stack images | `ghcr.io/fareloj/hybrid-rag-engine-v2-*:0.1.0` (multi-arch `linux/amd64` + `linux/arm64`) |
| `gateway-java` image | `sha256:0dfcf8592ea3ad446a862cb931c3bc677468de853ceffc9ac56c704bb8d6cb3c` (344,631,769 bytes) |
| `ai-python` image | `sha256:a31d3726358c04410561a0ad1a21e5a3ea0fdd5af0a56dd0e63950b7d5101195` (292,237,975 bytes) |
| `engine-rust` image | `sha256:2cc0d1a3ef87afe455dc698589bc7eb97be94d2c7684df912b372aab4839b3b4` (139,324,436 bytes) |
| Compose CPU/memory limits | defaults: gateway 1.0 CPU / 768m, ai-python 1.0 CPU / 512m, engine-rust 1.0 CPU / 512m |
| Stack mode | `AI_MODE=demo` (deterministic 384-d embeddings + extractive answers, no network calls) |

## Methodology

- **Release path:** images pulled from GHCR using the release `compose.yaml` (`docker compose up -d --wait`), in an isolated Compose project with fresh volumes and no provider keys (empty env file; no `.env` read).
- **Benchmark-only overrides:** the gateway rate limits were raised in the shell for the run (`RAG_RATE_LIMIT_QUERY_PER_MINUTE=1000000`, `RAG_RATE_LIMIT_INGEST_PER_MINUTE=1000000`, `RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE=1000000`) because the default 60 queries/min and 10 ingests/min would return `429` before these request volumes. Authentication was not enabled on loopback. No other configuration was changed.
- **Corpus:** `scripts/benchmark.py` generates 24 deterministic synthetic English policy documents across 8 topics (warranty, shipping, returns, account, payments, support, installation, security). Each document produced 3 chunks, for 72 indexed chunks. Documents use a unique `bench-*` prefix and are deleted at the end of the run.
- **Ingest:** 24 sequential `POST /v1/ingest` JSON requests (the default ingest concurrency guard allows only one ingest at a time). Latency is measured end-to-end per document (parse → chunk → embed → index → metadata); chunk count is taken from the API response.
- **Query:** 200 requests per `(mode, concurrency)` scenario for `bm25`, `vector`, and `hybrid` at concurrency `1`, `8`, and `32` (1,800 measured requests per run). Eight questions rotate round-robin, `top_k=5`, no `doc_ids` filter.
- **Warmup:** 5 queries per mode (15 total) are executed and discarded before the timed query scenarios. Query concurrency uses one persistent HTTP connection per worker.
- **Validation:** every response must be HTTP 200, have the expected `mode`, a non-empty `answer`, and non-empty `sources`; ingest must return HTTP 201, `status: "ready"`, `created: true`, and `chunks >= 1`. Any HTTP or validation failure is counted and the harness exits non-zero; both recorded runs had zero failures.
- **Timing:** client-side wall-clock latency around each HTTP request using `time.perf_counter()`. Percentiles use nearest-rank (`p95` over 200 samples is the 190th ordered value). Throughput is `requests / wall_time` per scenario; ingest throughput is `successful docs / wall_time`.
- **Runs:** Run 1 was started immediately after `docker compose up -d --wait` on a freshly created project/volumes. Run 2 was an immediate repeat against the same stack and images (warm JVM/OS caches), without restarting or changing code/images. Both runs are reported in full.
- **Cleanup:** all 24 benchmark documents were deleted after each run; `/v1/health` reported `documents: 0, chunks: 0` before and after both runs.

## Results

### Ingest (sequential `POST /v1/ingest`, 24 docs → 72 chunks)

| Run | Docs OK | Chunks | Elapsed (s) | Docs/s | Chunks/s | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 (fresh stack) | 24/24 | 72 | 1.6235 | 14.78 | 44.35 | 66.487 | 123.338 | 314.373 | 0 |
| 2 (repeat) | 24/24 | 72 | 0.4733 | 50.71 | 152.14 | 12.643 | 53.994 | 64.128 | 0 |

### Query — Run 1 (fresh stack)

| Mode | Concurrency | Requests | OK | RPS | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| bm25 | 1 | 200 | 200 | 66.67 | 8.524 | 57.55 | 67.716 | 0 |
| bm25 | 8 | 200 | 200 | 82.82 | 98.575 | 183.779 | 196.944 | 0 |
| bm25 | 32 | 200 | 200 | 87.58 | 302.994 | 506.55 | 590.824 | 0 |
| vector | 1 | 200 | 200 | 48.28 | 10.98 | 64.353 | 70.559 | 0 |
| vector | 8 | 200 | 200 | 84.43 | 97.907 | 107.053 | 178.627 | 0 |
| vector | 32 | 200 | 200 | 73.84 | 399.205 | 711.377 | 895.029 | 0 |
| hybrid | 1 | 200 | 200 | 68.63 | 9.615 | 55.452 | 57.404 | 0 |
| hybrid | 8 | 200 | 200 | 77.97 | 98.444 | 172.961 | 194.518 | 0 |
| hybrid | 32 | 200 | 200 | 79.97 | 391.14 | 593.495 | 685.07 | 0 |

### Query — Run 2 (immediate repeat, warm caches)

| Mode | Concurrency | Requests | OK | RPS | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| bm25 | 1 | 200 | 200 | 111.16 | 5.687 | 37.131 | 52.772 | 0 |
| bm25 | 8 | 200 | 200 | 125.3 | 89.589 | 98.233 | 100.464 | 0 |
| bm25 | 32 | 200 | 200 | 111.31 | 280.595 | 397.452 | 479.75 | 0 |
| vector | 1 | 200 | 200 | 61.88 | 9.568 | 56.698 | 59.669 | 0 |
| vector | 8 | 200 | 200 | 84.24 | 96.214 | 112.802 | 196.339 | 0 |
| vector | 32 | 200 | 200 | 95.14 | 301.394 | 489.975 | 564.338 | 0 |
| hybrid | 1 | 200 | 200 | 73.45 | 8.871 | 53.257 | 57.825 | 0 |
| hybrid | 8 | 200 | 200 | 88.01 | 96.351 | 106.598 | 187.219 | 0 |
| hybrid | 32 | 200 | 200 | 100.19 | 298.475 | 410.203 | 497.697 | 0 |

## Observations

- **Zero errors:** 1,800/1,800 queries and 24/24 ingests succeeded and passed response validation in each run; cleanup removed 24/24 documents both times.
- **First-run warmup matters:** the fresh-stack ingest was 14.78 docs/s (p50 66.5 ms, p99 314.4 ms) versus 50.71 docs/s (p50 12.6 ms, p95 54.0 ms) on the immediate repeat — roughly a 3.4x throughput increase and a much smaller tail once JVM/OS caches were warm. Treat Run 1 as a cold-start baseline and Run 2 as a warmed steady-state sample.
- **Query throughput plateaus under concurrency:** at concurrency 8 and 32, throughput stayed in roughly 74–125 RPS while p50 latency grew from ~6–11 ms (concurrency 1) to ~90–99 ms (concurrency 8) and ~280–399 ms (concurrency 32). That pattern is consistent with queueing behind a saturated service rather than additional useful parallelism. In this stack, `ai-python` runs a single Uvicorn worker with a 1.0 CPU Compose limit, and even `bm25` queries call Python for answer generation; the gateway and Rust engine also have 1.0 CPU limits.
- **Retrieval-mode differences are small/noisy here:** `bm25` skips query embedding, but the demo embedding step is cheap relative to HTTP/Python/generation overhead. Across two runs and a shared Windows/Docker Desktop environment, the `bm25`/`vector`/`hybrid` end-to-end differences are within run-to-run variance; these numbers should not be read as a pure retrieval-microbenchmark comparison.
- **Tail latency is variable on this host:** even at concurrency 1, p95 (37–64 ms) is much higher than p50 (6–11 ms), and Run 1 had a few hundred-millisecond outliers. Windows + Docker Desktop port forwarding, Python GC/scheduling, and JVM warmup are plausible contributors; these were not profiled separately.

## Limitations

- Synthetic 24-document / 72-chunk corpus in demo mode; no external provider/LLM network latency or token cost is measured.
- One host (Windows 11 + Docker Desktop) and two runs; results are not portable performance guarantees across hardware, Linux, or CI runners.
- Client and server share the host CPU/RAM; loopback HTTP still passes through Docker Desktop networking.
- Per-service timing (`gateway` vs `ai-python` vs `engine-rust`) and CPU/memory utilization were not profiled; bottleneck attribution is inferred from architecture/Compose limits and latency scaling.
- Benchmark-only rate-limit overrides were used; default limits (60 queries/min, 10 ingests/min) are intentionally lower and will return `429` under this load.
- Ingest is sequential by design (`RAG_MAX_CONCURRENT_INGESTS=1`); concurrent ingest pressure/backpressure (`503` with `Retry-After`) was not part of this benchmark.
- The legacy [`scripts/load_test.py`](../scripts/load_test.py) utility targets internal service ports and local `sample_docs/`; use `scripts/benchmark.py` for reproducible public `/v1` release benchmarks.

## Reproduce

From the repository root with Docker running. The commands below force demo mode and isolate the stack from any local `.env`; on PowerShell set the variables with `$env:NAME = 'value'` first.

```bash
# Ensure demo mode and high benchmark rate limits are used for this stack.
AI_MODE=demo \
GATEWAY_BIND=127.0.0.1 GATEWAY_PORT=8080 \
RAG_RATE_LIMIT_QUERY_PER_MINUTE=1000000 \
RAG_RATE_LIMIT_INGEST_PER_MINUTE=1000000 \
RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE=1000000 \
docker compose --env-file /dev/null -p hybrid-rag-bench -f compose.yaml up -d --wait

# Run tests of the harness (stdlib only, no server required).
python -m unittest discover -s scripts -p "test_benchmark.py" -v

# Run the benchmark (writes raw JSON).
python scripts/benchmark.py \
  --base-url http://127.0.0.1:8080 \
  --docs 24 --requests 200 --concurrency 1,8,32 \
  --modes bm25,vector,hybrid --warmup 5 --timeout 30 \
  --json-out docs/benchmarks/v0.1.0-demo-run1.json

docker compose --env-file /dev/null -p hybrid-rag-bench -f compose.yaml down -v --remove-orphans
```

Notes:

- `--env-file /dev/null` works on Linux/macOS and Git Bash (including Git Bash on Windows); PowerShell/cmd.exe need an empty file path instead. Shell environment variables still provide the benchmark overrides.
- `scripts/benchmark.py` creates its own uniquely prefixed documents and deletes them in a `finally` block; it refuses to report success if any HTTP/validation error occurs or cleanup fails.
- The second run used the same command with `--json-out docs/benchmarks/v0.1.0-demo-run2.json` immediately after Run 1 without restarting the stack.
