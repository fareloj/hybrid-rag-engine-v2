#!/usr/bin/env python3
"""Reproducible end-to-end benchmark harness for the public /v1 API.

Runs against a live Hybrid RAG Engine v2 gateway (demo mode by default) using
only the Python standard library. It ingests a deterministic synthetic corpus,
warms up the query path, runs query load scenarios, validates responses, cleans
up its documents, and can write raw results as JSON.

Example:
    python scripts/benchmark.py --base-url http://localhost:8080 \
        --docs 24 --requests 200 --concurrency 1,8,32 \
        --json-out docs/benchmarks/v0.1.0-demo-local.json
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime as dt
import http.client
import json
import math
import os
import platform
import sys
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

DEFAULT_BASE_URL = "http://localhost:8080"
MODES = ("bm25", "vector", "hybrid")

QUESTION_POOL = (
    "What is the warranty period?",
    "How long does shipping take?",
    "What is the return window for a refund?",
    "How do I reset my account password?",
    "What payment methods are accepted?",
    "How do I contact customer support?",
    "What are the installation system requirements?",
    "How is customer data protected?",
)

_TOPICS = (
    (
        "warranty",
        "Warranty policy",
        "The standard warranty period is 12 months from the purchase date. Warranty coverage includes "
        "manufacturing defects, replacement parts, and technical support. Customers must keep proof of "
        "purchase to request warranty service. Extended warranty plans are available for an additional fee.",
    ),
    (
        "shipping",
        "Shipping policy",
        "Standard shipping takes 3 to 5 business days. Express shipping delivers within 1 to 2 business "
        "days. Shipping is free for orders above 100 dollars. Tracking information is sent by email as soon "
        "as the order leaves the warehouse.",
    ),
    (
        "returns",
        "Return and refund policy",
        "Customers may request a return within 30 days of delivery. Returned items must be unused and include "
        "original packaging. Refunds are processed to the original payment method within 7 business days "
        "after inspection.",
    ),
    (
        "account",
        "Account and password guide",
        "To reset your account password, open the security settings page and select reset password. A "
        "verification code is sent to the registered email address. Passwords must contain at least 12 "
        "characters and should never be shared.",
    ),
    (
        "payments",
        "Accepted payment methods",
        "We accept credit cards, debit cards, bank transfers, and approved digital wallets. Payments are "
        "processed by a PCI-compliant provider. Invoices are available in the billing area after each "
        "successful payment.",
    ),
    (
        "support",
        "Customer support channels",
        "Customer support is available Monday through Friday from 9:00 to 18:00. Contact support by email or "
        "through the help center chat. Priority support responds within one business day for business customers.",
    ),
    (
        "installation",
        "Installation and system requirements",
        "The application requires Java 21, Python 3.12, and Rust 1.85 or newer. Docker Compose is recommended "
        "for installation. Minimum memory is 2 GB and at least 2 CPU cores are recommended for local development.",
    ),
    (
        "security",
        "Data protection and privacy",
        "Customer data is encrypted in transit and at rest. Access requires a single API key that is validated "
        "in constant time. Logs and error responses are sanitized to avoid exposing secrets or internal addresses.",
    ),
)

_GENERIC_SENTENCE = (
    "For additional details, consult the official documentation or contact the support team. "
)


def percentile(values: Sequence[float], pct: float) -> float:
    """Return the nearest-rank percentile (pct in (0, 100]) of values."""
    if not 0 < pct <= 100:
        raise ValueError("pct must be in (0, 100]")
    if not values:
        return 0.0
    ordered = sorted(float(value) for value in values)
    index = max(0, min(len(ordered) - 1, math.ceil((pct / 100.0) * len(ordered)) - 1))
    return ordered[index]


def summarize_latencies(values: Sequence[float]) -> dict[str, float | int]:
    ordered = sorted(float(value) for value in values)
    if not ordered:
        return {
            "count": 0,
            "min_ms": 0.0,
            "mean_ms": 0.0,
            "p50_ms": 0.0,
            "p95_ms": 0.0,
            "p99_ms": 0.0,
            "max_ms": 0.0,
        }
    return {
        "count": len(ordered),
        "min_ms": round(ordered[0], 3),
        "mean_ms": round(sum(ordered) / len(ordered), 3),
        "p50_ms": round(percentile(ordered, 50), 3),
        "p95_ms": round(percentile(ordered, 95), 3),
        "p99_ms": round(percentile(ordered, 99), 3),
        "max_ms": round(ordered[-1], 3),
    }


def parse_concurrency_list(raw: str) -> list[int]:
    parts = [part.strip() for part in raw.split(",")]
    if not raw.strip() or any(not part for part in parts):
        raise ValueError("concurrency must be a comma-separated list of positive integers")
    values: list[int] = []
    for part in parts:
        try:
            value = int(part)
        except ValueError as exc:
            raise ValueError(f"invalid concurrency value: {part!r}") from exc
        if value <= 0:
            raise ValueError(f"concurrency values must be positive: {part!r}")
        values.append(value)
    return values


def make_corpus(doc_count: int, doc_prefix: str = "bench") -> list[dict[str, str]]:
    """Create a deterministic synthetic corpus that exercises hybrid retrieval."""
    if doc_count <= 0:
        raise ValueError("doc_count must be positive")
    docs: list[dict[str, str]] = []
    for index in range(doc_count):
        label, title, body = _TOPICS[index % len(_TOPICS)]
        text = "\n".join(
            [
                f"Document {index:02d}: {title}",
                "",
                body,
                "",
                f"Reference code: {label.upper()}-{index:03d}. This section applies to product batch "
                f"{index + 1} and is reviewed quarterly for accuracy.",
                "",
                "General information: " + (_GENERIC_SENTENCE * 8).strip(),
            ]
        )
        doc_id = f"{doc_prefix}-{index:02d}"
        docs.append(
            {
                "doc_id": doc_id,
                "filename": f"{doc_prefix}-{index:02d}.md",
                "text": text,
            }
        )
    return docs


def validate_query_response(mode: str, status: int, payload: Any) -> str | None:
    if status != 200:
        code = payload.get("code") if isinstance(payload, dict) else None
        suffix = f" code={code}" if code else ""
        return f"HTTP {status}{suffix}"
    if not isinstance(payload, dict):
        return "response body is not a JSON object"
    if payload.get("mode") != mode:
        return f"response mode mismatch: expected {mode!r}, got {payload.get('mode')!r}"
    answer = payload.get("answer")
    if not isinstance(answer, str) or not answer.strip():
        return "answer is missing or blank"
    sources = payload.get("sources")
    if not isinstance(sources, list) or not sources:
        return "sources must be a non-empty list"
    for index, source in enumerate(sources):
        if not isinstance(source, dict) or not source.get("doc_id"):
            return f"source {index} is missing doc_id"
    return None


class JsonHttpClient:
    """Small keep-alive JSON client that bypasses proxy environment variables."""

    def __init__(self, base_url: str, timeout: float = 30.0, api_key: str | None = None) -> None:
        parsed = urllib.parse.urlsplit(base_url.rstrip("/"))
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"invalid base URL: {base_url!r}")
        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = parsed.port
        self.base_path = parsed.path.rstrip("/")
        self.timeout = timeout
        self.api_key = api_key
        self._conn: http.client.HTTPConnection | None = None

    def _connect(self) -> http.client.HTTPConnection:
        if self.scheme == "https":
            return http.client.HTTPSConnection(self.host, self.port, timeout=self.timeout)
        return http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)

    def close(self) -> None:
        if self._conn is not None:
            try:
                self._conn.close()
            finally:
                self._conn = None

    def request_json(
        self, method: str, path: str, payload: Any | None = None
    ) -> tuple[int, Any]:
        if self._conn is None:
            self._conn = self._connect()
        headers = {"Accept": "application/json", "Connection": "keep-alive"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        body: bytes | None = None
        if payload is not None:
            body = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
            headers["Content-Length"] = str(len(body))
        try:
            self._conn.request(method, self.base_path + path, body=body, headers=headers)
            response = self._conn.getresponse()
            raw = response.read()
            status = response.status
            will_close = response.will_close
        except Exception:
            self.close()
            raise
        if will_close:
            self.close()
        data: Any = None
        if raw:
            try:
                data = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                data = None
        return status, data


def _sample(kind: str, method: str, path: str, status: int | None = None, detail: str = "") -> dict[str, Any]:
    item: dict[str, Any] = {"kind": kind, "method": method, "path": path}
    if status is not None:
        item["status"] = status
    if detail:
        item["detail"] = detail[:200]
    return item


def _split_requests(total_requests: int, concurrency: int) -> list[int]:
    workers = min(max(1, concurrency), total_requests)
    base, remainder = divmod(total_requests, workers)
    return [base + (1 if index < remainder else 0) for index in range(workers)]


def run_query_scenario(
    base_url: str,
    mode: str,
    concurrency: int,
    total_requests: int,
    questions: Sequence[str] | None = None,
    api_key: str | None = None,
    timeout: float = 30.0,
    top_k: int = 5,
) -> dict[str, Any]:
    if mode not in MODES:
        raise ValueError(f"unsupported mode: {mode!r}")
    if total_requests <= 0:
        raise ValueError("total_requests must be positive")
    question_pool = tuple(questions or QUESTION_POOL)
    if not question_pool:
        raise ValueError("questions must not be empty")
    worker_counts = _split_requests(total_requests, concurrency)

    def worker(start_index: int, count: int) -> tuple[list[float], int, int, int, list[dict[str, Any]]]:
        client = JsonHttpClient(base_url, timeout=timeout, api_key=api_key)
        latencies: list[float] = []
        http_errors = 0
        validation_errors = 0
        success = 0
        samples: list[dict[str, Any]] = []
        try:
            for offset in range(count):
                question = question_pool[(start_index + offset) % len(question_pool)]
                payload = {"question": question, "top_k": top_k, "mode": mode}
                started = time.perf_counter()
                try:
                    status, data = client.request_json("POST", "/v1/query", payload)
                except Exception as exc:  # noqa: BLE001 - benchmark records transport failures
                    latencies.append((time.perf_counter() - started) * 1000.0)
                    http_errors += 1
                    if len(samples) < 5:
                        samples.append(
                            _sample("http", "POST", "/v1/query", detail=f"{type(exc).__name__}: {exc}")
                        )
                    continue
                latencies.append((time.perf_counter() - started) * 1000.0)
                validation_error = validate_query_response(mode, status, data)
                if validation_error is None:
                    success += 1
                elif status == 200:
                    validation_errors += 1
                    if len(samples) < 5:
                        samples.append(_sample("validation", "POST", "/v1/query", status, validation_error))
                else:
                    http_errors += 1
                    if len(samples) < 5:
                        samples.append(_sample("http", "POST", "/v1/query", status, validation_error))
        finally:
            client.close()
        return latencies, http_errors, validation_errors, success, samples

    futures: list[concurrent.futures.Future[tuple[list[float], int, int, int, list[dict[str, Any]]]]] = []
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(worker_counts)) as pool:
        cursor = 0
        for count in worker_counts:
            futures.append(pool.submit(worker, cursor, count))
            cursor += count
        results = [future.result() for future in futures]
    elapsed_s = time.perf_counter() - started

    latencies: list[float] = []
    http_errors = 0
    validation_errors = 0
    success = 0
    error_samples: list[dict[str, Any]] = []
    for worker_latencies, worker_http, worker_validation, worker_success, worker_samples in results:
        latencies.extend(worker_latencies)
        http_errors += worker_http
        validation_errors += worker_validation
        success += worker_success
        error_samples.extend(worker_samples)
    return {
        "kind": "query",
        "mode": mode,
        "concurrency": concurrency,
        "workers": len(worker_counts),
        "requests": total_requests,
        "success": success,
        "http_errors": http_errors,
        "validation_errors": validation_errors,
        "elapsed_s": round(elapsed_s, 4),
        "rps": round(total_requests / elapsed_s, 2) if elapsed_s > 0 else 0.0,
        "latency_ms": summarize_latencies(latencies),
        "error_samples": error_samples[:5],
    }


def run_ingest_scenario(
    base_url: str,
    docs: Sequence[Mapping[str, str]],
    api_key: str | None = None,
    timeout: float = 60.0,
) -> dict[str, Any]:
    client = JsonHttpClient(base_url, timeout=timeout, api_key=api_key)
    latencies: list[float] = []
    http_errors = 0
    validation_errors = 0
    success = 0
    chunks_ingested = 0
    error_samples: list[dict[str, Any]] = []
    ingested_doc_ids: list[str] = []
    started = time.perf_counter()
    try:
        for doc in docs:
            payload = {
                "text": doc["text"],
                "filename": doc["filename"],
                "doc_id": doc["doc_id"],
            }
            request_started = time.perf_counter()
            try:
                status, data = client.request_json("POST", "/v1/ingest", payload)
            except Exception as exc:  # noqa: BLE001
                latencies.append((time.perf_counter() - request_started) * 1000.0)
                http_errors += 1
                if len(error_samples) < 5:
                    error_samples.append(
                        _sample("http", "POST", "/v1/ingest", detail=f"{type(exc).__name__}: {exc}")
                    )
                continue
            latencies.append((time.perf_counter() - request_started) * 1000.0)
            validation_error = None
            if status != 201:
                code = data.get("code") if isinstance(data, dict) else None
                validation_error = f"HTTP {status}" + (f" code={code}" if code else "")
            elif not isinstance(data, dict):
                validation_error = "response body is not a JSON object"
            elif data.get("doc_id") != doc["doc_id"]:
                validation_error = "response doc_id mismatch"
            elif data.get("status") != "ready":
                validation_error = f"unexpected status: {data.get('status')!r}"
            elif not isinstance(data.get("chunks"), int) or data["chunks"] < 1:
                validation_error = "chunks must be a positive integer"
            elif data.get("created") is not True:
                validation_error = "created must be true for a new document"
            if validation_error is None:
                success += 1
                chunks_ingested += int(data["chunks"])
                ingested_doc_ids.append(doc["doc_id"])
            elif status == 201:
                validation_errors += 1
                if len(error_samples) < 5:
                    error_samples.append(_sample("validation", "POST", "/v1/ingest", status, validation_error))
            else:
                http_errors += 1
                if len(error_samples) < 5:
                    error_samples.append(_sample("http", "POST", "/v1/ingest", status, validation_error))
    finally:
        client.close()
    elapsed_s = time.perf_counter() - started
    return {
        "kind": "ingest",
        "documents": len(docs),
        "success": success,
        "http_errors": http_errors,
        "validation_errors": validation_errors,
        "chunks_ingested": chunks_ingested,
        "elapsed_s": round(elapsed_s, 4),
        "docs_per_sec": round(success / elapsed_s, 2) if elapsed_s > 0 else 0.0,
        "chunks_per_sec": round(chunks_ingested / elapsed_s, 2) if elapsed_s > 0 else 0.0,
        "latency_ms": summarize_latencies(latencies),
        "error_samples": error_samples[:5],
        "ingested_doc_ids": ingested_doc_ids,
    }


def delete_documents(
    base_url: str,
    doc_ids: Sequence[str],
    api_key: str | None = None,
    timeout: float = 30.0,
) -> dict[str, Any]:
    client = JsonHttpClient(base_url, timeout=timeout, api_key=api_key)
    deleted = 0
    failed = 0
    error_samples: list[dict[str, Any]] = []
    try:
        for doc_id in doc_ids:
            path = f"/v1/documents/{urllib.parse.quote(doc_id, safe='')}"
            try:
                status, data = client.request_json("DELETE", path)
            except Exception as exc:  # noqa: BLE001
                failed += 1
                if len(error_samples) < 5:
                    error_samples.append(
                        _sample("http", "DELETE", path, detail=f"{type(exc).__name__}: {exc}")
                    )
                continue
            if status == 204:
                deleted += 1
            else:
                failed += 1
                if len(error_samples) < 5:
                    code = data.get("code") if isinstance(data, dict) else None
                    error_samples.append(
                        _sample("http", "DELETE", path, status, f"code={code}" if code else "")
                    )
    finally:
        client.close()
    return {"deleted": deleted, "failed": failed, "error_samples": error_samples[:5]}


def wait_for_health(base_url: str, timeout_s: float = 60.0, api_key: str | None = None) -> None:
    deadline = time.monotonic() + timeout_s
    client = JsonHttpClient(base_url, timeout=5.0, api_key=api_key)
    last_error = "no response"
    try:
        while True:
            try:
                status, data = client.request_json("GET", "/healthz")
                if status == 200 and isinstance(data, dict) and data.get("status") == "ok":
                    return
                last_error = f"HTTP {status}"
            except Exception as exc:  # noqa: BLE001
                last_error = f"{type(exc).__name__}: {exc}"
            if time.monotonic() >= deadline:
                raise RuntimeError(f"gateway not ready at {base_url}/healthz ({last_error})")
            time.sleep(1.0)
    finally:
        client.close()


def fetch_health(base_url: str, path: str, api_key: str | None = None, timeout: float = 20.0) -> dict[str, Any]:
    client = JsonHttpClient(base_url, timeout=timeout, api_key=api_key)
    try:
        status, data = client.request_json("GET", path)
    finally:
        client.close()
    if status not in (200, 503) or not isinstance(data, dict):
        raise RuntimeError(f"GET {path} returned unexpected HTTP {status}")
    return data


def warmup_queries(
    base_url: str,
    modes: Sequence[str],
    questions: Sequence[str],
    count: int,
    api_key: str | None = None,
    timeout: float = 30.0,
) -> int:
    if count <= 0:
        return 0
    client = JsonHttpClient(base_url, timeout=timeout, api_key=api_key)
    completed = 0
    try:
        for mode in modes:
            for index in range(count):
                question = questions[index % len(questions)]
                status, data = client.request_json(
                    "POST", "/v1/query", {"question": question, "top_k": 5, "mode": mode}
                )
                error = validate_query_response(mode, status, data)
                if error is not None:
                    raise RuntimeError(f"warmup query failed for mode={mode}: {error}")
                completed += 1
    finally:
        client.close()
    return completed


def render_summary(results: Mapping[str, Any]) -> str:
    lines = [
        "Hybrid RAG Engine v2 benchmark",
        f"Base URL: {results['meta']['base_url']}",
        f"Stack mode: {results['meta']['stack_mode']}",
        "",
    ]
    ingest = results.get("ingest")
    if ingest:
        lines.append(
            "Ingest (JSON, sequential): "
            f"{ingest['success']}/{ingest['documents']} docs, {ingest['chunks_ingested']} chunks, "
            f"{ingest['docs_per_sec']} docs/s, p50={ingest['latency_ms']['p50_ms']} ms, "
            f"p95={ingest['latency_ms']['p95_ms']} ms, "
            f"errors={ingest['http_errors'] + ingest['validation_errors']}"
        )
    lines.append("")
    lines.append("Query (POST /v1/query):")
    lines.append("  mode    conc  req  ok   rps    p50_ms  p95_ms  p99_ms  errors")
    for scenario in results.get("query", []):
        latency = scenario["latency_ms"]
        errors = scenario["http_errors"] + scenario["validation_errors"]
        lines.append(
            f"  {scenario['mode']:<7} {scenario['concurrency']:<5} {scenario['requests']:<4} "
            f"{scenario['success']:<4} {scenario['rps']:<6} {latency['p50_ms']:<7} "
            f"{latency['p95_ms']:<7} {latency['p99_ms']:<7} {errors}"
        )
    cleanup = results.get("cleanup", {})
    lines.append("")
    lines.append(f"Cleanup: deleted={cleanup.get('deleted', 0)} failed={cleanup.get('failed', 0)}")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Benchmark the Hybrid RAG Engine v2 /v1 API.")
    parser.add_argument(
        "--base-url",
        default=os.environ.get("RAG_BASE_URL", DEFAULT_BASE_URL),
        help="Gateway base URL (default: RAG_BASE_URL or http://localhost:8080)",
    )
    parser.add_argument(
        "--api-key",
        default=os.environ.get("RAG_API_KEY"),
        help="Optional API key sent as Authorization: Bearer (default: RAG_API_KEY)",
    )
    parser.add_argument("--docs", type=int, default=24, help="Number of corpus documents to ingest (default: 24)")
    parser.add_argument("--requests", type=int, default=200, help="Requests per query scenario (default: 200)")
    parser.add_argument(
        "--concurrency",
        default="1,8,32",
        help="Comma-separated query concurrency levels (default: 1,8,32)",
    )
    parser.add_argument(
        "--modes",
        default="bm25,vector,hybrid",
        help="Comma-separated retrieval modes (default: bm25,vector,hybrid)",
    )
    parser.add_argument("--warmup", type=int, default=5, help="Warmup queries per mode (default: 5)")
    parser.add_argument("--timeout", type=float, default=30.0, help="HTTP timeout seconds (default: 30)")
    parser.add_argument("--json-out", help="Optional path to write raw results as JSON")
    parser.add_argument("--doc-prefix", help="Optional doc_id/filename prefix (default: unique run prefix)")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.docs <= 0:
            raise ValueError("--docs must be positive")
        if args.requests <= 0:
            raise ValueError("--requests must be positive")
        if args.warmup < 0:
            raise ValueError("--warmup must be non-negative")
        concurrency_levels = parse_concurrency_list(args.concurrency)
        modes = [mode.strip() for mode in args.modes.split(",") if mode.strip()]
        if not modes or any(mode not in MODES for mode in modes):
            raise ValueError(f"--modes must be a comma-separated subset of {', '.join(MODES)}")
        doc_prefix = args.doc_prefix or f"bench-{int(time.time())}-{uuid.uuid4().hex[:8]}"
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    try:
        wait_for_health(args.base_url, timeout_s=args.timeout, api_key=args.api_key)
        health_before = fetch_health(args.base_url, "/v1/health", api_key=args.api_key)
        stack_health = fetch_health(args.base_url, "/api/health", api_key=args.api_key)
        stack_mode = (stack_health.get("ai_python") or {}).get("mode")
        docs = make_corpus(args.docs, doc_prefix)
        results: dict[str, Any] = {
            "meta": {
                "schema_version": 1,
                "generated_at_utc": dt.datetime.now(dt.timezone.utc)
                .isoformat(timespec="seconds")
                .replace("+00:00", "Z"),
                "base_url": args.base_url.rstrip("/"),
                "python_version": platform.python_version(),
                "platform": platform.platform(),
                "stack_mode": stack_mode,
                "health_before": health_before,
                "params": {
                    "docs": args.docs,
                    "requests_per_scenario": args.requests,
                    "concurrency": concurrency_levels,
                    "modes": modes,
                    "warmup_per_mode": args.warmup,
                    "timeout_s": args.timeout,
                    "top_k": 5,
                },
            },
            "ingest": None,
            "warmup_queries": 0,
            "query": [],
            "cleanup": {"deleted": 0, "failed": 0, "error_samples": []},
        }
        try:
            ingest = run_ingest_scenario(args.base_url, docs, api_key=args.api_key, timeout=args.timeout)
            results["ingest"] = ingest
            if ingest["http_errors"] == 0 and ingest["validation_errors"] == 0:
                results["warmup_queries"] = warmup_queries(
                    args.base_url,
                    modes,
                    QUESTION_POOL,
                    args.warmup,
                    api_key=args.api_key,
                    timeout=args.timeout,
                )
                for mode in modes:
                    for concurrency in concurrency_levels:
                        results["query"].append(
                            run_query_scenario(
                                args.base_url,
                                mode=mode,
                                concurrency=concurrency,
                                total_requests=args.requests,
                                questions=QUESTION_POOL,
                                api_key=args.api_key,
                                timeout=args.timeout,
                            )
                        )
        finally:
            results["cleanup"] = delete_documents(
                args.base_url,
                [doc["doc_id"] for doc in docs],
                api_key=args.api_key,
                timeout=args.timeout,
            )
        results["meta"]["health_after"] = fetch_health(args.base_url, "/v1/health", api_key=args.api_key)
    except Exception as exc:  # noqa: BLE001 - report benchmark setup/runtime failure cleanly
        print(f"benchmark failed: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")

    print(render_summary(results))
    ingest_ok = (
        results["ingest"] is not None
        and results["ingest"]["success"] == args.docs
        and results["ingest"]["http_errors"] == 0
        and results["ingest"]["validation_errors"] == 0
    )
    queries_ok = all(
        scenario["success"] == scenario["requests"]
        and scenario["http_errors"] == 0
        and scenario["validation_errors"] == 0
        for scenario in results["query"]
    )
    cleanup_ok = results["cleanup"]["failed"] == 0
    return 0 if ingest_ok and queries_ok and cleanup_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
