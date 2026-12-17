r"""
Load test for RAGv2 (Java Gateway + Python Parser + Rust Hybrid Engine)
WITHOUT calling any LLM or external embedding API.

Run via:
    cd C:\RAGv2\ai-python
    uv run python ..\scripts\load_test.py
"""

from __future__ import annotations

import asyncio
import math
import random
import statistics
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Awaitable, Callable

import httpx

GATEWAY_URL = "http://localhost:8080"
PYTHON_URL = "http://localhost:8001"
RUST_URL = "http://localhost:8002"

SAMPLE_DIR = Path(__file__).resolve().parent.parent / "sample_docs"


@dataclass
class BenchResult:
    name: str
    total_requests: int
    concurrency: int
    errors: int
    elapsed_s: float
    latencies_ms: list[float]

    @property
    def rps(self) -> float:
        return self.total_requests / self.elapsed_s if self.elapsed_s > 0 else 0.0

    def percentile(self, p: float) -> float:
        if not self.latencies_ms:
            return 0.0
        ordered = sorted(self.latencies_ms)
        idx = min(len(ordered) - 1, max(0, math.ceil((p / 100.0) * len(ordered)) - 1))
        return ordered[idx]

    def summary_line(self) -> str:
        avg = statistics.mean(self.latencies_ms) if self.latencies_ms else 0.0
        return (
            f"{self.name:<46} | req={self.total_requests:>4} c={self.concurrency:>2} | "
            f"err={self.errors:>2} | {self.rps:>7.1f} req/s | "
            f"avg={avg:>6.2f}ms p50={self.percentile(50):>6.2f}ms "
            f"p95={self.percentile(95):>6.2f}ms p99={self.percentile(99):>6.2f}ms"
        )


async def run_load(
    name: str,
    total_requests: int,
    concurrency: int,
    request_fn: Callable[[int], Awaitable[int]],
) -> BenchResult:
    sem = asyncio.Semaphore(concurrency)
    latencies: list[float] = []
    errors = 0

    async def worker(i: int) -> None:
        nonlocal errors
        async with sem:
            t0 = time.perf_counter()
            try:
                status = await request_fn(i)
                if status >= 400:
                    errors += 1
            except Exception:
                errors += 1
            finally:
                latencies.append((time.perf_counter() - t0) * 1000.0)

    start = time.perf_counter()
    await asyncio.gather(*(worker(i) for i in range(total_requests)))
    elapsed = time.perf_counter() - start
    return BenchResult(name, total_requests, concurrency, errors, elapsed, latencies)


def random_unit_vector(dim: int, rng: random.Random) -> list[float]:
    raw = [rng.gauss(0.0, 1.0) for _ in range(dim)]
    norm = math.sqrt(sum(x * x for x in raw)) or 1.0
    return [x / norm for x in raw]


async def main() -> None:
    rng = random.Random(42)
    dom_bytes = (SAMPLE_DIR / "dom_casmurro_falas.txt").read_bytes()
    dom_text = dom_bytes.decode("utf-8")

    limits = httpx.Limits(max_connections=100, max_keepalive_connections=50)
    async with httpx.AsyncClient(timeout=30.0, limits=limits) as client:
        # Inspect current Rust index dimension so synthetic query vector matches live index
        health = (await client.get(f"{RUST_URL}/health")).json()
        dim = health.get("embedding_dim") or 3072
        live_chunks = health.get("chunk_count", 0)
        print(f"Live Rust Index before test: docs={health.get('document_count')} chunks={live_chunks} dim={dim}")
        print("=" * 126)

        query_vec = random_unit_vector(dim, rng)
        queries = [
            "olhos de ressaca Capitu Dom Casmurro",
            "Ipiranga margens placidas Hino Nacional",
            "POST pet addPet GET petId 404 Swagger Petstore",
            "Greensleeves seculo XVI cancao folclorica",
        ]

        results: list[BenchResult] = []

        # 1. Rust hybrid search (Cosine 3072-dim + BM25 + RRF) over live 65 chunks
        for conc in (1, 10, 40):
            r = await run_load(
                f"Rust /search hybrid ({live_chunks} chunks, {dim}d)",
                total_requests=300,
                concurrency=conc,
                request_fn=lambda i: _post_status(
                    client,
                    f"{RUST_URL}/search",
                    {
                        "query_text": queries[i % len(queries)],
                        "query_vector": query_vec,
                        "top_k": 5,
                        "mode": "hybrid",
                    },
                ),
            )
            results.append(r)
            print(r.summary_line())

        # 2. Rust BM25-only search over live index
        r = await run_load(
            f"Rust /search bm25 ({live_chunks} chunks)",
            total_requests=400,
            concurrency=40,
            request_fn=lambda i: _post_status(
                client,
                f"{RUST_URL}/search",
                {
                    "query_text": queries[i % len(queries)],
                    "top_k": 5,
                    "mode": "bm25",
                },
            ),
        )
        results.append(r)
        print(r.summary_line())

        # 3. Rust Unicode chunking on 26 KB Portuguese book text
        r = await run_load(
            "Rust /chunk (26 KB Dom Casmurro)",
            total_requests=200,
            concurrency=20,
            request_fn=lambda i: _post_status(
                client,
                f"{RUST_URL}/chunk",
                {
                    "doc_id": f"bench-{i}",
                    "text": dom_text,
                    "chunk_size": 800,
                    "chunk_overlap": 120,
                },
            ),
        )
        results.append(r)
        print(r.summary_line())

        # 4. Python FastAPI /parse multipart throughput (no LLM)
        r = await run_load(
            "Python /parse (26 KB Dom Casmurro)",
            total_requests=150,
            concurrency=15,
            request_fn=lambda i: _post_file_status(
                client, f"{PYTHON_URL}/parse", "dom_casmurro_falas.txt", dom_bytes
            ),
        )
        results.append(r)
        print(r.summary_line())

        # 5. Java Gateway GET /api/documents (H2 DB reads)
        r = await run_load(
            "Java GET /api/documents (H2 DB)",
            total_requests=300,
            concurrency=30,
            request_fn=lambda i: _get_status(client, f"{GATEWAY_URL}/api/documents"),
        )
        results.append(r)
        print(r.summary_line())

        # 6. Full Java -> Rust -> Java round-trip via /api/query (bm25 no-hit -> 0 LLM calls)
        r = await run_load(
            "Java->Rust /api/query (bm25, 0 LLM calls)",
            total_requests=300,
            concurrency=30,
            request_fn=lambda i: _post_status(
                client,
                f"{GATEWAY_URL}/api/query",
                {"question": "zzznomatchloadtesttoken999", "top_k": 5, "mode": "bm25"},
            ),
        )
        results.append(r)
        print(r.summary_line())

        # 7. Scale stress test: temporarily index synthetic 3072-dim chunks into Rust
        # Note: Axum's default JSON body limit is 2 MB, so a 25-chunk 3072-dim doc (~1.1 MB)
        # stays safely under the default limit; larger docs require raising DefaultBodyLimit.
        print("-" * 126)
        synth_docs = 8
        chunks_per_doc = 25
        synth_total = synth_docs * chunks_per_doc
        print(f"Indexing {synth_total} synthetic {dim}-dim chunks ({synth_docs} docs x {chunks_per_doc}) into Rust...")
        t_idx = time.perf_counter()
        basis = [random_unit_vector(dim, rng) for _ in range(20)]
        created_doc_ids: list[str] = []
        try:
            for d_i in range(synth_docs):
                did = f"load-synth-temp-{d_i}"
                synth_chunks = [
                    {
                        "chunk_id": f"{did}#chunk-{i}",
                        "index": i,
                        "text": f"Synthetic chunk {d_i}-{i}: Rust hybrid vector cosine search and Okapi BM25 ranking benchmark petstore {i % 37}.",
                        "vector": basis[(d_i * chunks_per_doc + i) % len(basis)],
                    }
                    for i in range(chunks_per_doc)
                ]
                idx_resp = await client.post(
                    f"{RUST_URL}/index",
                    json={
                        "doc_id": did,
                        "filename": f"synthetic_{d_i}.txt",
                        "dim": dim,
                        "chunks": synth_chunks,
                    },
                    timeout=30.0,
                )
                if idx_resp.status_code != 200:
                    raise RuntimeError(f"Index failed for {did}: HTTP {idx_resp.status_code} {idx_resp.text}")
                created_doc_ids.append(did)
            idx_ms = (time.perf_counter() - t_idx) * 1000.0
            print(f"Indexed {synth_total} chunks ({dim}d) across {synth_docs} docs in {idx_ms:.1f}ms")

            total_after = live_chunks + synth_total
            for conc in (1, 10, 30):
                r = await run_load(
                    f"Rust /search hybrid ({total_after} chunks, {dim}d)",
                    total_requests=200,
                    concurrency=conc,
                    request_fn=lambda i: _post_status(
                        client,
                        f"{RUST_URL}/search",
                        {
                            "query_text": queries[i % len(queries)],
                            "query_vector": query_vec,
                            "top_k": 5,
                            "mode": "hybrid",
                        },
                    ),
                )
                results.append(r)
                print(r.summary_line())
        finally:
            removed_total = 0
            for did in created_doc_ids:
                del_resp = await client.delete(f"{RUST_URL}/documents/{did}")
                if del_resp.status_code == 200:
                    removed_total += del_resp.json().get("removed_chunks", 0)
            print(f"Cleanup removed {removed_total} synthetic chunks across {len(created_doc_ids)} temp docs")

        print("=" * 126)
        total_err = sum(r.errors for r in results)
        total_req = sum(r.total_requests for r in results)
        print(f"DONE: {total_req} total requests executed across {len(results)} scenarios | total errors: {total_err}")


async def _get_status(client: httpx.AsyncClient, url: str) -> int:
    resp = await client.get(url)
    return resp.status_code


async def _post_status(client: httpx.AsyncClient, url: str, payload: dict) -> int:
    resp = await client.post(url, json=payload)
    return resp.status_code


async def _post_file_status(client: httpx.AsyncClient, url: str, filename: str, data: bytes) -> int:
    resp = await client.post(url, files={"file": (filename, data, "text/plain")})
    return resp.status_code


if __name__ == "__main__":
    asyncio.run(main())
