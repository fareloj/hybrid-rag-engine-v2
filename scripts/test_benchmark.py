from __future__ import annotations

import json
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote

sys.path.insert(0, str(Path(__file__).resolve().parent))

import benchmark


class FakeState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.requests: list[tuple[str, str, object]] = []
        self.docs: dict[str, int] = {}
        self.fail_query_statuses: list[int] = []


class FakeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args) -> None:  # noqa: ANN002
        pass

    @property
    def state(self) -> FakeState:
        return self.server.state  # type: ignore[attr-defined]

    def _send_json(self, status: int, body: object | None = None) -> None:
        raw = b"" if body is None else json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        if raw:
            self.wfile.write(raw)

    def _read_json(self) -> object:
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length else b""
        return json.loads(raw) if raw else None

    def _record(self, method: str, payload: object) -> None:
        with self.state.lock:
            self.state.requests.append((method, self.path, payload))

    def do_GET(self) -> None:  # noqa: N802
        self._record("GET", None)
        with self.state.lock:
            documents = len(self.state.docs)
            chunks = sum(self.state.docs.values())
        if self.path == "/healthz":
            self._send_json(200, {"status": "ok"})
        elif self.path == "/api/health":
            self._send_json(
                200,
                {
                    "status": "ok",
                    "gateway": {"status": "ok", "documents_in_db": documents},
                    "ai_python": {
                        "status": "ok",
                        "api_key_configured": False,
                        "mode": "demo",
                    },
                    "engine_rust": {
                        "status": "ok",
                        "document_count": documents,
                        "chunk_count": chunks,
                        "embedding_dim": 384,
                    },
                },
            )
        elif self.path == "/v1/health":
            self._send_json(200, {"status": "ok", "documents": documents, "chunks": chunks})
        else:
            self._send_json(404, {"code": "not_found"})

    def do_POST(self) -> None:  # noqa: N802
        payload = self._read_json()
        self._record("POST", payload)
        if self.path == "/v1/ingest":
            doc_id = payload["doc_id"]
            with self.state.lock:
                self.state.docs[doc_id] = 2
            self._send_json(
                201,
                {
                    "doc_id": doc_id,
                    "filename": payload["filename"],
                    "status": "ready",
                    "chunks": 2,
                    "created": True,
                },
            )
        elif self.path == "/v1/query":
            with self.state.lock:
                failure = self.state.fail_query_statuses.pop(0) if self.state.fail_query_statuses else None
            if failure is not None:
                self._send_json(failure, {"code": "rate_limited"})
                return
            self._send_json(
                200,
                {
                    "answer": "[DEMO extractive, no LLM] Example answer [1]",
                    "model": "demo-extractive",
                    "mode": payload["mode"],
                    "sources": [
                        {
                            "citation_id": 1,
                            "doc_id": "doc-1",
                            "filename": "doc-1.md",
                            "chunk_index": 0,
                            "snippet": "Example snippet.",
                            "score": 0.5,
                        }
                    ],
                },
            )
        else:
            self._send_json(404, {"code": "not_found"})

    def do_DELETE(self) -> None:  # noqa: N802
        self._record("DELETE", None)
        prefix = "/v1/documents/"
        if self.path.startswith(prefix):
            doc_id = unquote(self.path[len(prefix) :])
            with self.state.lock:
                existed = self.state.docs.pop(doc_id, None) is not None
            if existed:
                self._send_json(204)
                return
        self._send_json(404, {"code": "not_found"})


class BenchmarkTest(unittest.TestCase):
    def start_fake_gateway(self) -> tuple[str, ThreadingHTTPServer]:
        server = ThreadingHTTPServer(("127.0.0.1", 0), FakeHandler)
        server.daemon_threads = True
        server.state = FakeState()  # type: ignore[attr-defined]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        def cleanup() -> None:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)

        self.addCleanup(cleanup)
        return f"http://127.0.0.1:{server.server_address[1]}", server

    def test_percentile_and_latency_summary(self) -> None:
        self.assertEqual(benchmark.percentile([], 95), 0.0)
        self.assertEqual(benchmark.percentile([7.5], 50), 7.5)
        self.assertEqual(benchmark.percentile([1, 2, 3, 4], 50), 2.0)
        self.assertEqual(benchmark.percentile([1, 2, 3, 4], 95), 4.0)
        with self.assertRaises(ValueError):
            benchmark.percentile([1.0], 0)
        with self.assertRaises(ValueError):
            benchmark.percentile([1.0], 101)

        summary = benchmark.summarize_latencies([10, 20, 30, 40, 50])
        self.assertEqual(summary["count"], 5)
        self.assertEqual(summary["min_ms"], 10.0)
        self.assertEqual(summary["mean_ms"], 30.0)
        self.assertEqual(summary["p50_ms"], 30.0)
        self.assertEqual(summary["p95_ms"], 50.0)
        self.assertEqual(summary["p99_ms"], 50.0)
        self.assertEqual(summary["max_ms"], 50.0)

        empty = benchmark.summarize_latencies([])
        self.assertEqual(empty["count"], 0)
        self.assertEqual(empty["p95_ms"], 0.0)

    def test_parse_concurrency_list(self) -> None:
        self.assertEqual(benchmark.parse_concurrency_list("1, 8,32"), [1, 8, 32])
        for bad in ("", "0", "-1", "abc", "1,0", "8,,8"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                benchmark.parse_concurrency_list(bad)

    def test_make_corpus_is_deterministic_and_has_retrievable_topics(self) -> None:
        docs = benchmark.make_corpus(24, "bench-x")
        self.assertEqual(len(docs), 24)
        self.assertEqual(docs, benchmark.make_corpus(24, "bench-x"))
        self.assertEqual(docs[0]["doc_id"], "bench-x-00")
        self.assertEqual(docs[0]["filename"], "bench-x-00.md")
        self.assertEqual(len({d["doc_id"] for d in docs}), 24)
        self.assertTrue(all(len(d["text"]) >= 900 for d in docs))
        self.assertTrue(any("warranty period" in d["text"].lower() for d in docs))
        self.assertTrue(any("shipping" in d["text"].lower() for d in docs))
        self.assertTrue(all(q.strip() for q in benchmark.QUESTION_POOL))
        with self.assertRaises(ValueError):
            benchmark.make_corpus(0, "bench-x")

    def test_validate_query_response(self) -> None:
        good = {
            "answer": "[DEMO extractive, no LLM] Example [1]",
            "model": "demo-extractive",
            "mode": "hybrid",
            "sources": [
                {
                    "citation_id": 1,
                    "doc_id": "doc-1",
                    "filename": "doc-1.md",
                    "chunk_index": 0,
                    "snippet": "Example snippet.",
                    "score": 0.5,
                }
            ],
        }
        self.assertIsNone(benchmark.validate_query_response("hybrid", 200, good))
        self.assertIn("429", benchmark.validate_query_response("hybrid", 429, {"code": "rate_limited"}))
        self.assertIsNotNone(benchmark.validate_query_response("hybrid", 200, None))
        self.assertIsNotNone(benchmark.validate_query_response("hybrid", 200, {**good, "mode": "vector"}))
        self.assertIsNotNone(benchmark.validate_query_response("hybrid", 200, {**good, "sources": []}))
        self.assertIsNotNone(benchmark.validate_query_response("hybrid", 200, {**good, "answer": "   "}))

    def test_query_runner_against_fake_gateway(self) -> None:
        base_url, server = self.start_fake_gateway()
        result = benchmark.run_query_scenario(
            base_url,
            mode="hybrid",
            concurrency=2,
            total_requests=6,
            questions=("What is the warranty period?",),
            timeout=5.0,
        )
        self.assertEqual(result["requests"], 6)
        self.assertEqual(result["success"], 6)
        self.assertEqual(result["http_errors"], 0)
        self.assertEqual(result["validation_errors"], 0)
        self.assertEqual(result["latency_ms"]["count"], 6)
        self.assertGreater(result["elapsed_s"], 0)
        self.assertGreater(result["rps"], 0)
        self.assertEqual(result["error_samples"], [])
        query_requests = [r for r in server.state.requests if r[0] == "POST"]
        self.assertEqual(len(query_requests), 6)
        self.assertTrue(all(r[1] == "/v1/query" for r in query_requests))
        self.assertTrue(all(r[2]["mode"] == "hybrid" for r in query_requests))
        self.assertTrue(all(r[2]["question"] == "What is the warranty period?" for r in query_requests))

        server.state.fail_query_statuses = [429, 500]
        failed = benchmark.run_query_scenario(
            base_url,
            mode="bm25",
            concurrency=1,
            total_requests=4,
            questions=("What is the shipping time?",),
            timeout=5.0,
        )
        self.assertEqual(failed["requests"], 4)
        self.assertEqual(failed["success"], 2)
        self.assertEqual(failed["http_errors"], 2)
        self.assertEqual(failed["validation_errors"], 0)
        self.assertEqual(len(failed["error_samples"]), 2)

    def test_ingest_and_delete_runner_against_fake_gateway(self) -> None:
        base_url, server = self.start_fake_gateway()
        docs = benchmark.make_corpus(3, "test-run")
        ingest = benchmark.run_ingest_scenario(base_url, docs, timeout=5.0)
        self.assertEqual(ingest["documents"], 3)
        self.assertEqual(ingest["success"], 3)
        self.assertEqual(ingest["chunks_ingested"], 6)
        self.assertEqual(ingest["http_errors"], 0)
        self.assertEqual(ingest["validation_errors"], 0)
        self.assertEqual(ingest["latency_ms"]["count"], 3)
        self.assertGreater(ingest["docs_per_sec"], 0)
        self.assertEqual(set(server.state.docs), {d["doc_id"] for d in docs})

        cleanup = benchmark.delete_documents(
            base_url, [*(d["doc_id"] for d in docs), "missing-doc"], timeout=5.0
        )
        self.assertEqual(cleanup["deleted"], 3)
        self.assertEqual(cleanup["failed"], 1)
        self.assertEqual(len(cleanup["error_samples"]), 1)
        self.assertEqual(server.state.docs, {})

    def test_main_end_to_end_writes_json_and_cleans_up(self) -> None:
        base_url, server = self.start_fake_gateway()
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "result.json"
            exit_code = benchmark.main(
                [
                    "--base-url",
                    base_url,
                    "--docs",
                    "2",
                    "--requests",
                    "4",
                    "--concurrency",
                    "1",
                    "--modes",
                    "bm25",
                    "--warmup",
                    "1",
                    "--timeout",
                    "5",
                    "--json-out",
                    str(out),
                ]
            )
            self.assertEqual(exit_code, 0)
            data = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(data["meta"]["schema_version"], 1)
        self.assertEqual(data["meta"]["base_url"], base_url)
        self.assertEqual(data["meta"]["stack_mode"], "demo")
        self.assertEqual(data["ingest"]["documents"], 2)
        self.assertEqual(data["ingest"]["success"], 2)
        self.assertEqual(len(data["query"]), 1)
        self.assertEqual(data["query"][0]["mode"], "bm25")
        self.assertEqual(data["query"][0]["requests"], 4)
        self.assertEqual(data["cleanup"]["deleted"], 2)
        self.assertEqual(server.state.docs, {})


if __name__ == "__main__":
    unittest.main()
