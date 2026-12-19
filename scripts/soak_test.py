#!/usr/bin/env python3
"""Public-gateway soak harness for Hybrid RAG Engine v2 (standard library only).

Exercises a running gateway without calling an LLM: health checks, BM25
no-match queries, and periodic ingest/read/delete cycles. Prints a summary and
optionally writes a JSON report atomically. Never prints the API key, headers,
or request bodies.

Example (after raising gateway RAG_RATE_LIMIT_* overrides and
RAG_MAX_CONCURRENT_INGESTS >= --concurrency for ingest-enabled runs, or
passing --no-ingest):
    python scripts/soak_test.py --base-url http://localhost:8080 \
        --duration 15 --concurrency 4 --json-report soak-report.json
"""

from __future__ import annotations

import argparse
import datetime
import http.client
import json
import math
import os
import signal
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Dict, List, NamedTuple, Optional, Sequence, Tuple

HTTP_TIMEOUT_SECONDS = 10.0

ENDPOINT_HEALTH = "GET /v1/health"
ENDPOINT_QUERY = "POST /v1/query"
ENDPOINT_INGEST = "POST /v1/ingest"
ENDPOINT_GET_DOC = "GET /v1/documents/{id}"
ENDPOINT_DELETE_DOC = "DELETE /v1/documents/{id}"
NETWORK_ERROR_STATUS = "network_error"

QUERY_PAYLOAD: Dict[str, Any] = {
    "question": "soak-no-match-zzz",
    "mode": "bm25",
    "top_k": 5,
}


class HttpOutcome(NamedTuple):
    status: Optional[int]
    body: bytes
    latency_ms: float


class RequestRecord(NamedTuple):
    endpoint: str
    ok: bool
    status: Optional[int]
    latency_ms: float


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="soak_test.py",
        description=(
            "Stdlib-only soak harness for the published Hybrid RAG Engine v2 "
            "gateway (/v1/health, /v1/query bm25 no-match, and periodic unique "
            "ingest/read/delete cycles). Raise RAG_RATE_LIMIT_* for load runs and "
            "RAG_MAX_CONCURRENT_INGESTS >= --concurrency for ingest-enabled soak "
            "runs (or pass --no-ingest)."
        ),
    )
    parser.add_argument(
        "--base-url",
        default="http://localhost:8080",
        help="Gateway base URL (default: http://localhost:8080).",
    )
    parser.add_argument(
        "--api-key",
        default=None,
        help="API key for Authorization: Bearer (or set RAG_API_KEY; never printed).",
    )
    parser.add_argument(
        "--duration",
        type=float,
        default=30.0,
        help="Run duration in seconds, > 0 (default: 30).",
    )
    parser.add_argument(
        "--concurrency",
        type=int,
        default=4,
        help="Number of concurrent workers, > 0 (default: 4).",
    )
    parser.add_argument(
        "--interval",
        type=float,
        default=0.2,
        help="Pause between worker cycles in seconds, >= 0 (default: 0.2).",
    )
    parser.add_argument(
        "--ingest-every",
        type=int,
        default=5,
        help="Run an ingest/read/delete cycle every N cycles, >= 1 (default: 5).",
    )
    parser.add_argument(
        "--max-error-rate",
        type=float,
        default=0.01,
        help="Maximum allowed error rate in 0..1 (default: 0.01).",
    )
    parser.add_argument(
        "--max-p95-ms",
        type=float,
        default=2000.0,
        help="Maximum allowed p95 latency in milliseconds, > 0 (default: 2000).",
    )
    parser.add_argument(
        "--json-report",
        metavar="PATH",
        default=None,
        help="Write the JSON results report atomically to PATH.",
    )
    parser.add_argument(
        "--no-ingest",
        action="store_true",
        help="Only exercise health and query endpoints (no ingest/read/delete).",
    )
    return parser


def parse_args(
    argv: Optional[Sequence[str]] = None,
    environ: Optional[Dict[str, str]] = None,
) -> argparse.Namespace:
    parser = build_parser()
    args = parser.parse_args(argv)
    _validate_args(parser, args)
    env = os.environ if environ is None else environ
    if args.api_key is None:
        args.api_key = env.get("RAG_API_KEY") or None
    return args


def _validate_args(parser: argparse.ArgumentParser, args: argparse.Namespace) -> None:
    raw_base_url = (args.base_url or "").strip()
    if not raw_base_url:
        parser.error("--base-url must be an http:// or https:// URL")
    if "?" in raw_base_url or "#" in raw_base_url:
        parser.error("--base-url must not include a query string or fragment")
    candidate = raw_base_url.rstrip("/")
    try:
        parsed_url = urllib.parse.urlsplit(candidate)
        username = parsed_url.username
        password = parsed_url.password
        hostname = parsed_url.hostname
        port = parsed_url.port
    except ValueError:
        parser.error("--base-url is not a valid http:// or https:// URL")
    if parsed_url.scheme.lower() not in ("http", "https"):
        parser.error("--base-url must be an http:// or https:// URL")
    if username is not None or password is not None or "@" in parsed_url.netloc:
        parser.error("--base-url must not include credentials")
    if parsed_url.path:
        parser.error("--base-url must not include a path")
    if parsed_url.query or parsed_url.fragment:
        parser.error("--base-url must not include a query string or fragment")
    if not parsed_url.netloc or not hostname:
        parser.error("--base-url must be an http:// or https:// URL with a host")
    if port is not None and not (0 < port < 65536):
        parser.error("--base-url has an invalid port")
    args.base_url = f"{parsed_url.scheme.lower()}://{parsed_url.netloc}"
    if not math.isfinite(args.duration) or args.duration <= 0:
        parser.error("--duration must be a finite number greater than 0")
    if args.concurrency <= 0:
        parser.error("--concurrency must be an integer greater than 0")
    if not math.isfinite(args.interval) or args.interval < 0:
        parser.error("--interval must be a finite number greater than or equal to 0")
    if args.ingest_every < 1:
        parser.error("--ingest-every must be an integer greater than or equal to 1")
    if (
        not math.isfinite(args.max_error_rate)
        or args.max_error_rate < 0
        or args.max_error_rate > 1
    ):
        parser.error("--max-error-rate must be a finite number between 0 and 1")
    if not math.isfinite(args.max_p95_ms) or args.max_p95_ms <= 0:
        parser.error("--max-p95-ms must be a finite number greater than 0")
    if args.json_report is not None and not args.json_report.strip():
        parser.error("--json-report must be a non-empty file path")


_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def http_request(
    method: str,
    url: str,
    payload: Optional[Dict[str, Any]] = None,
    api_key: Optional[str] = None,
    timeout: float = HTTP_TIMEOUT_SECONDS,
) -> HttpOutcome:
    """Perform one direct HTTP request with a fixed timeout; never logs headers or keys."""
    headers: Dict[str, str] = {"Accept": "application/json"}
    data: Optional[bytes] = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    start = time.perf_counter()
    try:
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
    except ValueError:
        return HttpOutcome(None, b"", (time.perf_counter() - start) * 1000.0)
    try:
        with _OPENER.open(request, timeout=timeout) as response:
            body = response.read()
            status = int(response.getcode())
        return HttpOutcome(status, body, (time.perf_counter() - start) * 1000.0)
    except urllib.error.HTTPError as exc:
        status = int(exc.code)
        try:
            body = exc.read() or b""
        except Exception:
            body = b""
        finally:
            try:
                exc.close()
            except Exception:
                pass
        return HttpOutcome(status, body, (time.perf_counter() - start) * 1000.0)
    except (
        ValueError,
        urllib.error.URLError,
        TimeoutError,
        OSError,
        http.client.HTTPException,
    ):
        return HttpOutcome(None, b"", (time.perf_counter() - start) * 1000.0)


def percentile(values: Sequence[float], pct: float) -> float:
    """Nearest-rank percentile; returns 0.0 for an empty sample."""
    if not values:
        return 0.0
    ordered = sorted(values)
    rank = max(0, min(len(ordered) - 1, math.ceil((pct / 100.0) * len(ordered)) - 1))
    return float(ordered[rank])


def evaluate_thresholds(
    total_requests: int,
    error_rate: float,
    p95_ms: float,
    max_error_rate: float,
    max_p95_ms: float,
) -> bool:
    return (
        total_requests > 0
        and error_rate <= max_error_rate
        and p95_ms <= max_p95_ms
    )


def build_report(
    config: Dict[str, Any],
    records: Sequence[RequestRecord],
    cycles: int,
    elapsed_seconds: float,
    generated_at: Optional[str] = None,
) -> Dict[str, Any]:
    safe_config = {key: value for key, value in config.items() if key != "api_key"}
    total_requests = len(records)
    errors = sum(1 for record in records if not record.ok)
    error_rate = errors / total_requests if total_requests else 0.0
    rps = total_requests / elapsed_seconds if elapsed_seconds > 0 else 0.0
    latencies = [record.latency_ms for record in records]
    status_counts: Dict[str, int] = {}
    for record in records:
        key = str(record.status) if record.status is not None else NETWORK_ERROR_STATUS
        status_counts[key] = status_counts.get(key, 0) + 1
    by_endpoint: Dict[str, Dict[str, Any]] = {}
    for endpoint in sorted({record.endpoint for record in records}):
        endpoint_records = [r for r in records if r.endpoint == endpoint]
        endpoint_latencies = [r.latency_ms for r in endpoint_records]
        by_endpoint[endpoint] = {
            "requests": len(endpoint_records),
            "errors": sum(1 for r in endpoint_records if not r.ok),
            "p50_ms": percentile(endpoint_latencies, 50),
            "p95_ms": percentile(endpoint_latencies, 95),
            "p99_ms": percentile(endpoint_latencies, 99),
        }
    if generated_at is None:
        generated_at = (
            datetime.datetime.now(datetime.timezone.utc)
            .isoformat()
            .replace("+00:00", "Z")
        )
    return {
        "config": safe_config,
        "generated_at": generated_at,
        "summary": {
            "total_requests": total_requests,
            "cycles": cycles,
            "errors": errors,
            "error_rate": error_rate,
            "rps": rps,
            "p50_ms": percentile(latencies, 50),
            "p95_ms": percentile(latencies, 95),
            "p99_ms": percentile(latencies, 99),
            "status_counts": dict(sorted(status_counts.items())),
        },
        "by_endpoint": by_endpoint,
    }


def write_report_atomic(path: str, report: Dict[str, Any]) -> None:
    target = os.path.abspath(path)
    parent = os.path.dirname(target) or "."
    os.makedirs(parent, exist_ok=True)
    fd, temp_path = tempfile.mkstemp(
        prefix=".soak-report-",
        suffix=".tmp",
        dir=parent,
    )
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            json.dump(report, handle, indent=2, sort_keys=True)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, target)
    except BaseException:
        try:
            if os.path.exists(temp_path):
                os.unlink(temp_path)
        except OSError:
            pass
        raise


def _health_body_ok(body: bytes) -> bool:
    try:
        parsed = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return False
    return isinstance(parsed, dict) and parsed.get("status") == "ok"


class StatsCollector:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._records: List[RequestRecord] = []
        self._cycles = 0

    def record(
        self,
        endpoint: str,
        ok: bool,
        status: Optional[int],
        latency_ms: float,
    ) -> None:
        with self._lock:
            self._records.append(RequestRecord(endpoint, ok, status, latency_ms))

    def add_cycle(self) -> None:
        with self._lock:
            self._cycles += 1

    def snapshot(self) -> Tuple[List[RequestRecord], int]:
        with self._lock:
            return list(self._records), self._cycles


def _worker_loop(
    worker_index: int,
    args: argparse.Namespace,
    run_id: str,
    stats: StatsCollector,
    stop_event: threading.Event,
    deadline: float,
    failed_deletes: List[str],
    failed_deletes_lock: threading.Lock,
) -> None:
    cycle = 0
    ingest_count = 0
    base_url = args.base_url
    api_key = args.api_key
    while not stop_event.is_set() and time.monotonic() < deadline:
        cycle += 1

        outcome = http_request("GET", f"{base_url}/v1/health", api_key=api_key)
        health_ok = outcome.status == 200 and _health_body_ok(outcome.body)
        stats.record(ENDPOINT_HEALTH, health_ok, outcome.status, outcome.latency_ms)

        outcome = http_request(
            "POST",
            f"{base_url}/v1/query",
            payload=QUERY_PAYLOAD,
            api_key=api_key,
        )
        stats.record(
            ENDPOINT_QUERY,
            outcome.status == 200,
            outcome.status,
            outcome.latency_ms,
        )

        if not args.no_ingest and cycle % args.ingest_every == 0:
            ingest_count += 1
            doc_id = f"soak-{run_id}-{worker_index}-{ingest_count}"
            ingest_payload = {
                "text": f"soak document {doc_id} unique token {doc_id}",
                "filename": f"soak-{doc_id}.md",
                "doc_id": doc_id,
            }
            outcome = http_request(
                "POST",
                f"{base_url}/v1/ingest",
                payload=ingest_payload,
                api_key=api_key,
            )
            ingest_ok = outcome.status in (200, 201)
            stats.record(
                ENDPOINT_INGEST,
                ingest_ok,
                outcome.status,
                outcome.latency_ms,
            )
            if ingest_ok:
                outcome = http_request(
                    "GET",
                    f"{base_url}/v1/documents/{doc_id}",
                    api_key=api_key,
                )
                stats.record(
                    ENDPOINT_GET_DOC,
                    outcome.status == 200,
                    outcome.status,
                    outcome.latency_ms,
                )
                outcome = http_request(
                    "DELETE",
                    f"{base_url}/v1/documents/{doc_id}",
                    api_key=api_key,
                )
                delete_ok = outcome.status == 204
                stats.record(
                    ENDPOINT_DELETE_DOC,
                    delete_ok,
                    outcome.status,
                    outcome.latency_ms,
                )
                if not delete_ok:
                    with failed_deletes_lock:
                        failed_deletes.append(doc_id)

        stats.add_cycle()

        if args.interval > 0 and not stop_event.is_set():
            remaining = deadline - time.monotonic()
            if remaining > 0:
                stop_event.wait(min(args.interval, remaining))


def cleanup_failed_deletes(
    base_url: str,
    api_key: Optional[str],
    doc_ids: Sequence[str],
) -> int:
    attempted = 0
    for doc_id in doc_ids:
        try:
            http_request(
                "DELETE",
                f"{base_url}/v1/documents/{doc_id}",
                api_key=api_key,
            )
        except Exception:
            pass
        attempted += 1
    return attempted


def interruptible_wait(stop_event: threading.Event, seconds: float) -> bool:
    if seconds <= 0:
        return stop_event.is_set()
    return stop_event.wait(seconds)


def make_sigint_handler(
    stop_event: threading.Event,
    interrupted_event: threading.Event,
):
    def handle_sigint(signum: int, frame: Any) -> None:
        interrupted_event.set()
        stop_event.set()

    return handle_sigint


def _report_config(args: argparse.Namespace) -> Dict[str, Any]:
    return {
        "base_url": args.base_url,
        "duration": args.duration,
        "concurrency": args.concurrency,
        "interval": args.interval,
        "ingest_every": args.ingest_every,
        "max_error_rate": args.max_error_rate,
        "max_p95_ms": args.max_p95_ms,
        "no_ingest": bool(args.no_ingest),
    }


def print_summary(report: Dict[str, Any]) -> None:
    summary = report["summary"]
    print(
        "Soak summary: "
        f"requests={summary['total_requests']} cycles={summary['cycles']} "
        f"errors={summary['errors']} error_rate={summary['error_rate']:.4f} "
        f"rps={summary['rps']:.2f} p50_ms={summary['p50_ms']:.2f} "
        f"p95_ms={summary['p95_ms']:.2f} p99_ms={summary['p99_ms']:.2f}"
    )
    counts = ", ".join(
        f"{key}={value}" for key, value in sorted(summary["status_counts"].items())
    )
    print(f"Status counts: {counts or 'none'}")
    for endpoint, entry in sorted(report["by_endpoint"].items()):
        print(
            f"  {endpoint}: requests={entry['requests']} errors={entry['errors']} "
            f"p50_ms={entry['p50_ms']:.2f} p95_ms={entry['p95_ms']:.2f} "
            f"p99_ms={entry['p99_ms']:.2f}"
        )


def run_soak(args: argparse.Namespace) -> int:
    stop_event = threading.Event()
    interrupted_event = threading.Event()
    handler = make_sigint_handler(stop_event, interrupted_event)
    previous_handler = None
    installed = False
    try:
        try:
            previous_handler = signal.getsignal(signal.SIGINT)
            signal.signal(signal.SIGINT, handler)
            installed = True
        except (ValueError, OSError):
            installed = False

        stats = StatsCollector()
        failed_deletes: List[str] = []
        failed_deletes_lock = threading.Lock()
        run_id = uuid.uuid4().hex[:8]
        start = time.monotonic()
        deadline = start + args.duration
        workers = [
            threading.Thread(
                target=_worker_loop,
                args=(
                    index,
                    args,
                    run_id,
                    stats,
                    stop_event,
                    deadline,
                    failed_deletes,
                    failed_deletes_lock,
                ),
                name=f"soak-worker-{index}",
                daemon=True,
            )
            for index in range(args.concurrency)
        ]
        try:
            for worker in workers:
                worker.start()
            while not stop_event.is_set():
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    stop_event.set()
                    break
                stop_event.wait(min(remaining, 0.1))
            stop_event.set()
            for worker in workers:
                worker.join()
        except KeyboardInterrupt:
            interrupted_event.set()
            stop_event.set()
            for worker in workers:
                worker.join()

        elapsed = time.monotonic() - start
        records, cycles = stats.snapshot()
        generated_at = (
            datetime.datetime.now(datetime.timezone.utc)
            .isoformat()
            .replace("+00:00", "Z")
        )
        report = build_report(
            _report_config(args),
            records,
            cycles,
            elapsed,
            generated_at=generated_at,
        )
        summary = report["summary"]

        # Best-effort cleanup runs for both normal completion and interrupts.
        if failed_deletes:
            attempted = cleanup_failed_deletes(args.base_url, args.api_key, failed_deletes)
            if attempted:
                print(f"Best-effort cleanup attempted for {attempted} document(s).")

        if interrupted_event.is_set():
            print_summary(report)
            print("Soak interrupted; partial summary printed and no JSON report written.")
            return 130

        write_error: Optional[str] = None
        if args.json_report:
            try:
                write_report_atomic(args.json_report, report)
            except OSError as exc:
                write_error = str(exc)
                print(
                    f"Failed to write JSON report to {args.json_report}: {exc}",
                    file=sys.stderr,
                )

        print_summary(report)
        passed = evaluate_thresholds(
            summary["total_requests"],
            summary["error_rate"],
            summary["p95_ms"],
            args.max_error_rate,
            args.max_p95_ms,
        )
        if write_error is not None:
            passed = False
        if passed:
            print("Soak result: PASS")
            return 0

        reasons: List[str] = []
        if summary["total_requests"] <= 0:
            reasons.append("no requests completed")
        if summary["error_rate"] > args.max_error_rate:
            reasons.append(
                f"error rate {summary['error_rate']:.4f} > {args.max_error_rate}"
            )
        if summary["p95_ms"] > args.max_p95_ms:
            reasons.append(
                f"p95 latency {summary['p95_ms']:.2f}ms > {args.max_p95_ms}ms"
            )
        if write_error is not None:
            reasons.append("JSON report write failed")
        print("Soak result: FAIL (" + "; ".join(reasons) + ")")
        return 1
    finally:
        stop_event.set()
        if installed:
            try:
                signal.signal(signal.SIGINT, previous_handler)
            except (ValueError, OSError):
                pass


def main(argv: Optional[Sequence[str]] = None) -> int:
    try:
        args = parse_args(sys.argv[1:] if argv is None else argv)
        return run_soak(args)
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
