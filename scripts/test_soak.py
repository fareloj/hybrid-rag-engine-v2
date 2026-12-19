#!/usr/bin/env python3
"""Tests for scripts/soak_test.py using a stdlib ThreadingHTTPServer fake gateway."""

from __future__ import annotations

import datetime
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from unittest import mock

SCRIPTS_DIR = Path(__file__).resolve().parent
SOAK_SCRIPT = SCRIPTS_DIR / "soak_test.py"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import soak_test  # noqa: E402


class FakeGatewayState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.requests: List[Dict[str, Any]] = []
        self.active_docs: set[str] = set()
        self.delete_attempts: Dict[str, int] = {}
        self.fail_query_status: Optional[int] = None
        self.delay_seconds: float = 0.0
        self.fail_first_delete: bool = False
        self.drop_connections: bool = False
        self.health_mode: Optional[str] = None
        self.ingest_status: Optional[int] = None
        self.fail_get_doc: bool = False


class FakeGatewayHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    @property
    def state(self) -> FakeGatewayState:
        return self.server.state  # type: ignore[attr-defined]

    def _record(self, method: str, body: bytes = b"") -> None:
        entry = {
            "method": method,
            "path": self.path,
            "authorization": self.headers.get("Authorization"),
            "content_type": self.headers.get("Content-Type"),
            "body": body,
        }
        with self.state.lock:
            self.state.requests.append(entry)

    def _maybe_drop(self) -> bool:
        if not self.state.drop_connections:
            return False
        self.close_connection = True
        try:
            self.connection.close()
        except OSError:
            pass
        return True

    def _send_json(self, status: int, payload: Dict[str, Any]) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except OSError:
            pass

    def _send_raw(self, status: int, body: bytes, content_type: str) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except OSError:
            pass

    def _send_empty(self, status: int) -> None:
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self) -> None:  # noqa: N802
        if self._maybe_drop():
            return
        if self.state.delay_seconds > 0:
            time.sleep(self.state.delay_seconds)
        self._record("GET")
        if self.path == "/v1/health":
            with self.state.lock:
                mode = self.state.health_mode
                docs = len(self.state.active_docs)
            if mode == "non_json":
                self._send_raw(200, b"not-json-health-body", "text/plain")
                return
            if mode == "degraded":
                self._send_json(200, {"status": "degraded", "documents": docs})
                return
            self._send_json(200, {"status": "ok", "documents": docs, "chunks": docs})
            return
        prefix = "/v1/documents/"
        if self.path.startswith(prefix):
            doc_id = self.path[len(prefix):]
            with self.state.lock:
                exists = doc_id in self.state.active_docs
                fail_get = self.state.fail_get_doc
            if fail_get:
                self._send_json(500, {"title": "error", "status": 500})
            elif exists:
                self._send_json(
                    200,
                    {"doc_id": doc_id, "filename": f"{doc_id}.md", "metadata": {}},
                )
            else:
                self._send_json(404, {"title": "not_found", "status": 404})
            return
        self._send_json(404, {"title": "not_found", "status": 404})

    def do_POST(self) -> None:  # noqa: N802
        length_header = self.headers.get("Content-Length")
        try:
            length = int(length_header or "0")
        except ValueError:
            length = 0
        body = self.rfile.read(length) if length > 0 else b""
        if self._maybe_drop():
            return
        if self.state.delay_seconds > 0:
            time.sleep(self.state.delay_seconds)
        self._record("POST", body)
        if self.path == "/v1/query":
            with self.state.lock:
                fail_status = self.state.fail_query_status
            if fail_status is not None:
                self._send_json(fail_status, {"title": "error", "status": fail_status})
                return
            self._send_json(
                200,
                {"question": "soak-no-match-zzz", "mode": "bm25", "sources": []},
            )
            return
        if self.path == "/v1/ingest":
            with self.state.lock:
                ingest_status = self.state.ingest_status
            if ingest_status is not None:
                self._send_json(ingest_status, {"title": "error", "status": ingest_status})
                return
            try:
                payload = json.loads(body.decode("utf-8"))
            except (UnicodeDecodeError, ValueError):
                self._send_json(400, {"title": "bad_request", "status": 400})
                return
            doc_id = payload.get("doc_id")
            with self.state.lock:
                self.state.active_docs.add(doc_id)
            self._send_json(
                201,
                {
                    "doc_id": doc_id,
                    "filename": payload.get("filename"),
                    "status": "ready",
                    "created": True,
                },
            )
            return
        self._send_json(404, {"title": "not_found", "status": 404})

    def do_DELETE(self) -> None:  # noqa: N802
        if self._maybe_drop():
            return
        if self.state.delay_seconds > 0:
            time.sleep(self.state.delay_seconds)
        self._record("DELETE")
        prefix = "/v1/documents/"
        if not self.path.startswith(prefix):
            self._send_json(404, {"title": "not_found", "status": 404})
            return
        doc_id = self.path[len(prefix):]
        with self.state.lock:
            attempts = self.state.delete_attempts.get(doc_id, 0) + 1
            self.state.delete_attempts[doc_id] = attempts
            fail = self.state.fail_first_delete and attempts == 1
            status = 500 if fail else (204 if doc_id in self.state.active_docs else 404)
            if status == 204:
                self.state.active_docs.discard(doc_id)
        if status == 204:
            self._send_empty(204)
        else:
            self._send_json(status, {"title": "error", "status": status})


class SoakTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.state = FakeGatewayState()
        handler = type(
            "BoundFakeGatewayHandler",
            (FakeGatewayHandler,),
            {},
        )
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.httpd.daemon_threads = True
        self.httpd.state = self.state  # type: ignore[attr-defined]
        self.server_thread = threading.Thread(
            target=self.httpd.serve_forever,
            kwargs={"poll_interval": 0.05},
            daemon=True,
        )
        self.server_thread.start()
        self.host, self.port = self.httpd.server_address[:2]
        self.base_url = f"http://{self.host}:{self.port}"
        self.tmpdir = tempfile.TemporaryDirectory(prefix="soak-test-")
        self.addCleanup(self.tmpdir.cleanup)

    def tearDown(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.server_thread.join(timeout=5)

    def run_cli(
        self,
        *args: str,
        env_extra: Optional[Dict[str, str]] = None,
        timeout: float = 30.0,
    ) -> subprocess.CompletedProcess[str]:
        env = os.environ.copy()
        env.pop("RAG_API_KEY", None)
        if env_extra:
            env.update(env_extra)
        return subprocess.run(
            [sys.executable, str(SOAK_SCRIPT), *args],
            capture_output=True,
            text=True,
            env=env,
            timeout=timeout,
        )

    def read_report(self, path: Path) -> Tuple[Dict[str, Any], str]:
        raw = path.read_text(encoding="utf-8")
        return json.loads(raw), raw

    def test_success_report_schema_auth_and_document_cleanup(self) -> None:
        secret = "soak-test-secret-key-not-for-output-0123456789"
        report_path = Path(self.tmpdir.name) / "reports" / "soak-report.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--api-key",
            secret,
            "--duration",
            "0.5",
            "--concurrency",
            "2",
            "--interval",
            "0",
            "--ingest-every",
            "2",
            "--json-report",
            str(report_path),
        )
        combined = result.stdout + result.stderr
        self.assertEqual(result.returncode, 0, f"stdout={result.stdout!r} stderr={result.stderr!r}")
        self.assertNotIn(secret, combined)
        self.assertNotIn("Authorization", combined)
        self.assertNotIn("Traceback", combined)

        report, raw_report = self.read_report(report_path)
        self.assertNotIn(secret, raw_report)
        self.assertEqual(
            set(report.keys()),
            {"config", "generated_at", "summary", "by_endpoint"},
        )
        config = report["config"]
        self.assertEqual(config["base_url"], self.base_url)
        self.assertEqual(config["duration"], 0.5)
        self.assertEqual(config["concurrency"], 2)
        self.assertEqual(config["interval"], 0)
        self.assertEqual(config["ingest_every"], 2)
        self.assertEqual(config["max_error_rate"], 0.01)
        self.assertEqual(config["max_p95_ms"], 2000)
        self.assertNotIn("api_key", config)
        self.assertNotIn(secret, json.dumps(config))
        generated_at = report["generated_at"]
        parsed = datetime.datetime.fromisoformat(generated_at.replace("Z", "+00:00"))
        self.assertIsNotNone(parsed.tzinfo)

        summary = report["summary"]
        self.assertEqual(
            set(summary.keys()),
            {
                "total_requests",
                "cycles",
                "errors",
                "error_rate",
                "rps",
                "p50_ms",
                "p95_ms",
                "p99_ms",
                "status_counts",
            },
        )
        self.assertGreater(summary["total_requests"], 0)
        self.assertGreater(summary["cycles"], 0)
        self.assertEqual(summary["errors"], 0)
        self.assertEqual(summary["error_rate"], 0.0)
        self.assertGreater(summary["rps"], 0.0)
        self.assertGreaterEqual(summary["p50_ms"], 0.0)
        self.assertLessEqual(summary["p50_ms"], summary["p95_ms"])
        self.assertLessEqual(summary["p95_ms"], summary["p99_ms"])
        status_counts = summary["status_counts"]
        self.assertIsInstance(status_counts, dict)
        self.assertEqual(sum(status_counts.values()), summary["total_requests"])
        self.assertGreaterEqual(status_counts.get("200", 0), 1)
        self.assertGreaterEqual(status_counts.get("201", 0), 1)
        self.assertGreaterEqual(status_counts.get("204", 0), 1)

        by_endpoint = report["by_endpoint"]
        expected_endpoints = {
            "GET /v1/health",
            "POST /v1/query",
            "POST /v1/ingest",
            "GET /v1/documents/{id}",
            "DELETE /v1/documents/{id}",
        }
        self.assertEqual(set(by_endpoint.keys()), expected_endpoints)
        self.assertEqual(
            sum(entry["requests"] for entry in by_endpoint.values()),
            summary["total_requests"],
        )
        for endpoint, entry in by_endpoint.items():
            self.assertEqual(
                set(entry.keys()),
                {"requests", "errors", "p50_ms", "p95_ms", "p99_ms"},
                endpoint,
            )
            self.assertGreater(entry["requests"], 0, endpoint)
            self.assertEqual(entry["errors"], 0, endpoint)
            self.assertLessEqual(entry["p50_ms"], entry["p95_ms"], endpoint)
            self.assertLessEqual(entry["p95_ms"], entry["p99_ms"], endpoint)

        # Auth header sent on every request, JSON content type on POSTs.
        self.assertTrue(self.state.requests)
        for request in self.state.requests:
            self.assertEqual(request["authorization"], f"Bearer {secret}")
            if request["method"] == "POST":
                self.assertIn("application/json", request["content_type"] or "")
        self.assertEqual(self.state.active_docs, set())
        self.assertGreater(min(self.state.delete_attempts.values()), 0)

        query_bodies = [
            json.loads(r["body"].decode("utf-8"))
            for r in self.state.requests
            if r["method"] == "POST" and r["path"] == "/v1/query"
        ]
        self.assertTrue(query_bodies)
        for body in query_bodies:
            self.assertEqual(
                body,
                {"question": "soak-no-match-zzz", "mode": "bm25", "top_k": 5},
            )
        doc_id_pattern = re.compile(r"^soak-[0-9a-f]{8}-\d+-\d+$")
        ingest_bodies = [
            json.loads(r["body"].decode("utf-8"))
            for r in self.state.requests
            if r["method"] == "POST" and r["path"] == "/v1/ingest"
        ]
        self.assertTrue(ingest_bodies)
        for body in ingest_bodies:
            doc_id = body["doc_id"]
            self.assertRegex(doc_id, doc_id_pattern)
            self.assertLessEqual(len(doc_id), 64)
            self.assertEqual(body["filename"], f"soak-{doc_id}.md")
            self.assertEqual(
                body["text"],
                f"soak document {doc_id} unique token {doc_id}",
            )
            self.assertGreaterEqual(self.state.delete_attempts.get(doc_id, 0), 1)
        # No temporary report files left behind by the atomic write.
        report_dir = report_path.parent
        self.assertEqual([p.name for p in report_dir.iterdir()], [report_path.name])

    def test_environment_api_key_used_and_not_printed(self) -> None:
        secret = "env-soak-secret-9876543210abcdef"
        report_path = Path(self.tmpdir.name) / "env-report.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.2",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--json-report",
            str(report_path),
            env_extra={"RAG_API_KEY": secret},
        )
        combined = result.stdout + result.stderr
        self.assertEqual(result.returncode, 0, combined)
        self.assertNotIn(secret, combined)
        self.assertNotIn(secret, report_path.read_text(encoding="utf-8"))
        self.assertTrue(self.state.requests)
        for request in self.state.requests:
            self.assertEqual(request["authorization"], f"Bearer {secret}")

    def test_no_api_key_sends_no_authorization_header(self) -> None:
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.2",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(self.state.requests)
        for request in self.state.requests:
            self.assertIsNone(request["authorization"])

    def test_no_ingest_exercises_only_health_and_query(self) -> None:
        report_path = Path(self.tmpdir.name) / "no-ingest.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.25",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        self.assertTrue(report["config"]["no_ingest"])
        self.assertEqual(
            set(report["by_endpoint"].keys()),
            {"GET /v1/health", "POST /v1/query"},
        )
        self.assertNotIn("201", report["summary"]["status_counts"])
        self.assertNotIn("204", report["summary"]["status_counts"])
        self.assertEqual(self.state.active_docs, set())
        for request in self.state.requests:
            self.assertNotIn("/v1/ingest", request["path"])
            self.assertNotIn("/v1/documents/", request["path"])

    def test_query_500_counts_errors_and_fails_error_threshold(self) -> None:
        self.state.fail_query_status = 500
        report_path = Path(self.tmpdir.name) / "errors.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.25",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        summary = report["summary"]
        self.assertGreater(summary["errors"], 0)
        self.assertGreater(summary["error_rate"], 0.01)
        self.assertGreater(summary["status_counts"].get("500", 0), 0)
        self.assertGreater(report["by_endpoint"]["POST /v1/query"]["errors"], 0)
        self.assertEqual(report["by_endpoint"]["GET /v1/health"]["errors"], 0)

    def test_latency_threshold_failure(self) -> None:
        self.state.delay_seconds = 0.04
        report_path = Path(self.tmpdir.name) / "slow.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.25",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--max-p95-ms",
            "10",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        summary = report["summary"]
        self.assertEqual(summary["errors"], 0)
        self.assertGreater(summary["p95_ms"], 10.0)
        self.assertIn("FAIL", result.stdout)

    def test_failed_delete_counts_error_and_cleanup_is_attempted(self) -> None:
        self.state.fail_first_delete = True
        report_path = Path(self.tmpdir.name) / "delete.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.3",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--ingest-every",
            "1",
            "--max-error-rate",
            "1",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        summary = report["summary"]
        self.assertGreater(summary["errors"], 0)
        self.assertGreater(
            report["by_endpoint"]["DELETE /v1/documents/{id}"]["errors"],
            0,
        )
        self.assertGreater(summary["status_counts"].get("500", 0), 0)
        self.assertTrue(self.state.delete_attempts)
        for doc_id, attempts in self.state.delete_attempts.items():
            self.assertEqual(attempts, 2, doc_id)
        self.assertEqual(self.state.active_docs, set())
        self.assertEqual(
            self.state.delete_attempts and set(self.state.delete_attempts.keys()),
            {
                json.loads(r["body"].decode("utf-8"))["doc_id"]
                for r in self.state.requests
                if r["method"] == "POST" and r["path"] == "/v1/ingest"
            },
        )

    def test_network_errors_are_counted(self) -> None:
        self.state.drop_connections = True
        report_path = Path(self.tmpdir.name) / "network.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.2",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        summary = report["summary"]
        self.assertGreater(summary["total_requests"], 0)
        self.assertEqual(summary["errors"], summary["total_requests"])
        self.assertEqual(summary["error_rate"], 1.0)
        self.assertEqual(
            summary["status_counts"],
            {"network_error": summary["total_requests"]},
        )
        for entry in report["by_endpoint"].values():
            self.assertEqual(entry["requests"], entry["errors"])

    def test_argument_validation_rejects_invalid_values(self) -> None:
        invalid_cases = [
            (["--duration", "0"], "--duration"),
            (["--duration", "-1"], "--duration"),
            (["--duration", "nan"], "--duration"),
            (["--concurrency", "0"], "--concurrency"),
            (["--concurrency", "not-an-int"], "--concurrency"),
            (["--interval", "-0.1"], "--interval"),
            (["--interval", "inf"], "--interval"),
            (["--ingest-every", "0"], "--ingest-every"),
            (["--max-error-rate", "1.1"], "--max-error-rate"),
            (["--max-error-rate", "-0.1"], "--max-error-rate"),
            (["--max-p95-ms", "0"], "--max-p95-ms"),
            (["--max-p95-ms", "nan"], "--max-p95-ms"),
            (["--base-url", "not-a-url"], "--base-url"),
            (["--json-report", ""], "--json-report"),
            (["--unknown-flag"], "unrecognized arguments"),
        ]
        for args, needle in invalid_cases:
            with self.subTest(args=args):
                result = self.run_cli(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(needle, result.stderr)
                self.assertNotIn("Traceback", result.stderr)

    def test_base_url_rejects_malformed_credentials_path_query_fragment(self) -> None:
        cases = [
            "http://[::1",
            "http://user:s3cr3t-pass@127.0.0.1:8080",
            "http://user@127.0.0.1:8080",
            "http://127.0.0.1:8080/some/path",
            "http://127.0.0.1:8080/?token=s3cr3t-query",
            "http://127.0.0.1:8080/?",
            "http://127.0.0.1:8080/#s3cr3t-fragment",
            "http://127.0.0.1:8080/#",
            "ftp://127.0.0.1:8080",
            "http:///nohost",
            "http://:8080",
        ]
        for url in cases:
            with self.subTest(url=url):
                result = self.run_cli(
                    "--duration",
                    "0.1",
                    "--no-ingest",
                    "--base-url",
                    url,
                )
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn("--base-url", result.stderr)
                self.assertNotIn("Traceback", result.stderr + result.stdout)
                self.assertNotIn("s3cr3t", result.stderr + result.stdout)

    def test_health_200_invalid_or_degraded_body_counts_as_error(self) -> None:
        for mode in ("non_json", "degraded"):
            with self.subTest(mode=mode):
                self.state.health_mode = mode
                report_path = Path(self.tmpdir.name) / f"health-{mode}.json"
                result = self.run_cli(
                    "--base-url",
                    self.base_url,
                    "--duration",
                    "0.2",
                    "--concurrency",
                    "1",
                    "--interval",
                    "0",
                    "--no-ingest",
                    "--json-report",
                    str(report_path),
                )
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                report, _ = self.read_report(report_path)
                health = report["by_endpoint"]["GET /v1/health"]
                self.assertGreater(health["errors"], 0)
                self.assertEqual(health["errors"], health["requests"])
                self.assertEqual(
                    report["by_endpoint"]["POST /v1/query"]["errors"], 0
                )
                self.assertGreater(report["summary"]["status_counts"].get("200", 0), 0)

    def test_ingest_failure_skips_document_read_and_delete(self) -> None:
        self.state.ingest_status = 500
        report_path = Path(self.tmpdir.name) / "ingest-failure.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.25",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--ingest-every",
            "1",
            "--max-error-rate",
            "1",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        self.assertGreater(report["by_endpoint"]["POST /v1/ingest"]["errors"], 0)
        self.assertNotIn("GET /v1/documents/{id}", report["by_endpoint"])
        self.assertNotIn("DELETE /v1/documents/{id}", report["by_endpoint"])
        self.assertEqual(self.state.delete_attempts, {})
        self.assertEqual(self.state.active_docs, set())
        for request in self.state.requests:
            self.assertNotIn("/v1/documents/", request["path"])

    def test_get_document_failure_still_deletes_document(self) -> None:
        self.state.fail_get_doc = True
        report_path = Path(self.tmpdir.name) / "get-failure.json"
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.3",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--ingest-every",
            "1",
            "--max-error-rate",
            "1",
            "--json-report",
            str(report_path),
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report, _ = self.read_report(report_path)
        get_entry = report["by_endpoint"]["GET /v1/documents/{id}"]
        delete_entry = report["by_endpoint"]["DELETE /v1/documents/{id}"]
        self.assertGreater(get_entry["errors"], 0)
        self.assertGreater(delete_entry["requests"], 0)
        self.assertEqual(delete_entry["errors"], 0)
        self.assertEqual(self.state.active_docs, set())
        self.assertTrue(self.state.delete_attempts)
        for attempts in self.state.delete_attempts.values():
            self.assertEqual(attempts, 1)

    def test_report_write_failure_exits_one_without_traceback(self) -> None:
        existing_dir = Path(self.tmpdir.name) / "cannot-replace-with-file"
        existing_dir.mkdir()
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.2",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            "--json-report",
            str(existing_dir),
        )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("Failed to write JSON report", result.stderr)
        self.assertNotIn("Traceback", result.stderr + result.stdout)
        self.assertIn("Soak summary:", result.stdout)
        self.assertEqual(
            [p.name for p in Path(self.tmpdir.name).iterdir()],
            [existing_dir.name],
        )

    def test_proxy_environment_variables_are_ignored(self) -> None:
        result = self.run_cli(
            "--base-url",
            self.base_url,
            "--duration",
            "0.2",
            "--concurrency",
            "1",
            "--interval",
            "0",
            "--no-ingest",
            env_extra={
                "http_proxy": "http://127.0.0.1:1",
                "https_proxy": "http://127.0.0.1:1",
                "no_proxy": "",
            },
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(self.state.requests)

    def test_sigint_exits_130_cleans_up_failed_delete_and_writes_no_report(self) -> None:
        self.state.fail_first_delete = True
        report_path = Path(self.tmpdir.name) / "interrupted.json"
        trigger_path = Path(self.tmpdir.name) / "interrupt.trigger"
        wrapper = Path(self.tmpdir.name) / "run_interrupted_soak.py"
        argv = [
            "--base-url",
            self.base_url,
            "--duration",
            "10",
            "--concurrency",
            "1",
            "--interval",
            "0.02",
            "--ingest-every",
            "1",
            "--max-error-rate",
            "1",
            "--json-report",
            str(report_path),
        ]
        wrapper.write_text(
            "import os, signal, sys, threading, time\n"
            f"sys.path.insert(0, {str(SCRIPTS_DIR)!r})\n"
            "import soak_test\n"
            f"trigger = {str(trigger_path)!r}\n"
            "def wait_and_interrupt():\n"
            "    while not os.path.exists(trigger):\n"
            "        time.sleep(0.01)\n"
            "    signal.raise_signal(signal.SIGINT)\n"
            "threading.Thread(target=wait_and_interrupt, daemon=True).start()\n"
            f"sys.exit(soak_test.main({argv!r}))\n",
            encoding="utf-8",
        )
        env = os.environ.copy()
        env.pop("RAG_API_KEY", None)
        process = subprocess.Popen(
            [sys.executable, str(wrapper)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
        )
        try:
            wait_deadline = time.monotonic() + 10.0
            saw_failed_delete = False
            while time.monotonic() < wait_deadline:
                with self.state.lock:
                    saw_failed_delete = any(
                        attempts >= 1
                        for attempts in self.state.delete_attempts.values()
                    )
                if saw_failed_delete or process.poll() is not None:
                    break
                time.sleep(0.01)
            self.assertTrue(saw_failed_delete, "soak child never attempted a failed DELETE")
            trigger_path.write_text("interrupt", encoding="utf-8")
            stdout, stderr = process.communicate(timeout=10)
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate()
        combined = stdout + stderr
        self.assertEqual(process.returncode, 130, combined)
        self.assertFalse(report_path.exists())
        self.assertNotIn("Traceback", combined)
        self.assertIn("interrupted", combined.lower())
        self.assertEqual(self.state.active_docs, set())
        self.assertTrue(self.state.delete_attempts)
        self.assertTrue(
            any(attempts >= 2 for attempts in self.state.delete_attempts.values())
        )


class SoakUnitTests(unittest.TestCase):
    def test_cli_defaults(self) -> None:
        parser = soak_test.build_parser()
        args = parser.parse_args([])
        self.assertEqual(args.base_url, "http://localhost:8080")
        self.assertIsNone(args.api_key)
        self.assertEqual(args.duration, 30.0)
        self.assertEqual(args.concurrency, 4)
        self.assertEqual(args.interval, 0.2)
        self.assertEqual(args.ingest_every, 5)
        self.assertEqual(args.max_error_rate, 0.01)
        self.assertEqual(args.max_p95_ms, 2000.0)
        self.assertIsNone(args.json_report)
        self.assertFalse(args.no_ingest)

    def test_parse_args_resolves_api_key_precedence(self) -> None:
        args = soak_test.parse_args([], environ={"RAG_API_KEY": "env-key"})
        self.assertEqual(args.api_key, "env-key")
        args = soak_test.parse_args(["--api-key", "cli-key"], environ={"RAG_API_KEY": "env-key"})
        self.assertEqual(args.api_key, "cli-key")
        args = soak_test.parse_args([], environ={"RAG_API_KEY": ""})
        self.assertIsNone(args.api_key)
        args = soak_test.parse_args(
            ["--base-url", "http://localhost:9000/", "--duration", "0.5"],
            environ={},
        )
        self.assertEqual(args.base_url, "http://localhost:9000")
        args = soak_test.parse_args(
            ["--base-url", "HTTP://[::1]:8080/"],
            environ={},
        )
        self.assertEqual(args.base_url, "http://[::1]:8080")

    def test_main_returns_130_silently_on_keyboard_interrupt(self) -> None:
        with mock.patch.object(soak_test, "run_soak", side_effect=KeyboardInterrupt):
            self.assertEqual(soak_test.main(["--duration", "0.1"]), 130)

    def test_percentile_math_and_empty_latencies(self) -> None:
        self.assertEqual(soak_test.percentile([], 50), 0.0)
        self.assertEqual(soak_test.percentile([], 95), 0.0)
        self.assertEqual(soak_test.percentile([], 99), 0.0)
        self.assertEqual(soak_test.percentile([5.0], 50), 5.0)
        values = [1.0, 2.0, 3.0, 4.0]
        self.assertEqual(soak_test.percentile(values, 50), 2.0)
        self.assertEqual(soak_test.percentile(values, 95), 4.0)
        self.assertEqual(soak_test.percentile(values, 99), 4.0)
        values = [10.0, 20.0, 30.0, 40.0, 50.0]
        self.assertEqual(soak_test.percentile(values, 50), 30.0)
        self.assertEqual(soak_test.percentile(values, 95), 50.0)
        self.assertEqual(soak_test.percentile(values, 99), 50.0)

    def test_build_report_schema_and_empty_report(self) -> None:
        config = {
            "base_url": "http://localhost:8080",
            "duration": 1.0,
            "concurrency": 1,
            "interval": 0.0,
            "ingest_every": 5,
            "max_error_rate": 0.01,
            "max_p95_ms": 2000.0,
            "no_ingest": False,
        }
        empty = soak_test.build_report(config, [], 0, 1.0, generated_at="2026-12-19T00:00:00Z")
        self.assertEqual(empty["config"], config)
        self.assertEqual(empty["generated_at"], "2026-12-19T00:00:00Z")
        self.assertEqual(empty["by_endpoint"], {})
        self.assertEqual(empty["summary"]["total_requests"], 0)
        self.assertEqual(empty["summary"]["errors"], 0)
        self.assertEqual(empty["summary"]["error_rate"], 0.0)
        self.assertEqual(empty["summary"]["rps"], 0.0)
        self.assertEqual(empty["summary"]["p50_ms"], 0.0)
        self.assertEqual(empty["summary"]["p95_ms"], 0.0)
        self.assertEqual(empty["summary"]["p99_ms"], 0.0)
        self.assertEqual(empty["summary"]["status_counts"], {})
        records = [
            soak_test.RequestRecord("GET /v1/health", True, 200, 1.0),
            soak_test.RequestRecord("GET /v1/health", False, 500, 3.0),
            soak_test.RequestRecord("POST /v1/query", False, None, 5.0),
        ]
        report = soak_test.build_report(config, records, 2, 2.0, generated_at="2026-12-19T00:00:00Z")
        summary = report["summary"]
        self.assertEqual(summary["total_requests"], 3)
        self.assertEqual(summary["cycles"], 2)
        self.assertEqual(summary["errors"], 2)
        self.assertEqual(summary["error_rate"], 2.0 / 3.0)
        self.assertEqual(summary["rps"], 1.5)
        self.assertEqual(summary["p50_ms"], 3.0)
        self.assertEqual(summary["p95_ms"], 5.0)
        self.assertEqual(summary["p99_ms"], 5.0)
        self.assertEqual(summary["status_counts"], {"200": 1, "500": 1, "network_error": 1})
        self.assertEqual(
            report["by_endpoint"]["GET /v1/health"],
            {
                "requests": 2,
                "errors": 1,
                "p50_ms": 1.0,
                "p95_ms": 3.0,
                "p99_ms": 3.0,
            },
        )

    def test_evaluate_thresholds(self) -> None:
        self.assertFalse(soak_test.evaluate_thresholds(0, 0.0, 0.0, 0.01, 2000.0))
        self.assertTrue(soak_test.evaluate_thresholds(10, 0.01, 2000.0, 0.01, 2000.0))
        self.assertTrue(soak_test.evaluate_thresholds(10, 0.0, 0.0, 0.01, 2000.0))
        self.assertFalse(soak_test.evaluate_thresholds(10, 0.02, 1.0, 0.01, 2000.0))
        self.assertFalse(soak_test.evaluate_thresholds(10, 0.0, 2001.0, 0.01, 2000.0))

    def test_interruptible_wait_and_sigint_handler(self) -> None:
        stop_event = threading.Event()
        self.assertFalse(soak_test.interruptible_wait(stop_event, 0.01))
        timer = threading.Timer(0.05, stop_event.set)
        timer.start()
        start = time.monotonic()
        try:
            stopped = soak_test.interruptible_wait(stop_event, 5.0)
        finally:
            timer.cancel()
        elapsed = time.monotonic() - start
        self.assertTrue(stopped)
        self.assertLess(elapsed, 1.0)

        stop_event = threading.Event()
        interrupted_event = threading.Event()
        handler = soak_test.make_sigint_handler(stop_event, interrupted_event)
        handler(2, None)
        self.assertTrue(stop_event.is_set())
        self.assertTrue(interrupted_event.is_set())

    def test_atomic_report_write_replaces_existing_file(self) -> None:
        with tempfile.TemporaryDirectory(prefix="soak-atomic-") as tmp:
            target = Path(tmp) / "nested" / "report.json"
            soak_test.write_report_atomic(str(target), {"a": 1})
            self.assertEqual(json.loads(target.read_text(encoding="utf-8")), {"a": 1})
            soak_test.write_report_atomic(str(target), {"a": 2})
            self.assertEqual(json.loads(target.read_text(encoding="utf-8")), {"a": 2})
            self.assertEqual([p.name for p in target.parent.iterdir()], ["report.json"])

    def test_http_request_handles_request_value_error_as_network_error(self) -> None:
        outcome = soak_test.http_request("GET", "http://[::1")
        self.assertIsNone(outcome.status)
        self.assertEqual(outcome.body, b"")
        self.assertGreaterEqual(outcome.latency_ms, 0.0)


if __name__ == "__main__":
    unittest.main()
