"""Structured JSON logging and request correlation tests (Front 4 Task 5)."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import json
import logging
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.logging_config import (
    JsonFormatter,
    REQUEST_ID_PATTERN,
    RequestContextMiddleware,
    configure_logging,
    get_request_id,
    request_id_var,
)
from app.main import create_app

UUID_RE = re.compile(
    r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"
)
ISO_UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|\+00:00)$")
SECRET = "sk-python-log-secret-0123456789abcdef0123456789"


def _settings() -> Settings:
    return Settings(
        llm_api_key="",
        embedding_api_key="",
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        ai_mode="demo",
        embedding_provider="demo",
        llm_provider="demo",
    )


class _ListCaptureHandler(logging.Handler):
    def __init__(self) -> None:
        super().__init__()
        self.lines: list[str] = []
        self.setFormatter(JsonFormatter())

    def emit(self, record: logging.LogRecord) -> None:
        self.lines.append(self.format(record))

    def payloads(self) -> list[dict]:
        return [json.loads(line) for line in self.lines]


def _attach_capture() -> _ListCaptureHandler:
    handler = _ListCaptureHandler()
    logging.getLogger().addHandler(handler)
    return handler


def _detach_capture(handler: logging.Handler) -> None:
    logging.getLogger().removeHandler(handler)


def _completion_payloads(handler: _ListCaptureHandler) -> list[dict]:
    return [
        payload
        for payload in handler.payloads()
        if payload.get("logger") == "app.request"
        and payload.get("message") == "request completed"
    ]


def test_request_id_pattern_and_contextvar_defaults():
    assert REQUEST_ID_PATTERN.fullmatch("req_ABC-123.x")
    assert not REQUEST_ID_PATTERN.fullmatch("bad id!")
    assert not REQUEST_ID_PATTERN.fullmatch("a" * 65)
    assert get_request_id() is None
    token = request_id_var.set("req-unit")
    try:
        assert get_request_id() == "req-unit"
    finally:
        request_id_var.reset(token)
    assert get_request_id() is None


def test_json_formatter_outputs_single_line_json_with_exact_fields_and_extras():
    token = request_id_var.set("req-format")
    try:
        record = logging.LogRecord(
            name="app.test",
            level=logging.INFO,
            pathname=__file__,
            lineno=1,
            msg='Line one\n"quoted" and Olá',
            args=(),
            exc_info=None,
        )
        record.method = "POST"
        record.path = "/embed"
        record.status = 200
        record.duration_ms = 12
        record.custom = object()
        record.color_message = "\x1b[32mcolored\x1b[0m"
        formatted = JsonFormatter().format(record)
    finally:
        request_id_var.reset(token)

    assert "\n" not in formatted
    assert "Olá" in formatted
    assert "\\u00e1" not in formatted
    assert "\x1b" not in formatted
    payload = json.loads(formatted)
    assert set(payload) >= {
        "timestamp",
        "level",
        "service",
        "logger",
        "message",
        "request_id",
        "method",
        "path",
        "status",
        "duration_ms",
        "custom",
    }
    assert "color_message" not in payload
    assert "exception_type" not in payload
    assert payload["level"] == "INFO"
    assert payload["service"] == "ai-python"
    assert payload["logger"] == "app.test"
    assert payload["message"] == 'Line one\n"quoted" and Olá'
    assert payload["request_id"] == "req-format"
    assert payload["method"] == "POST"
    assert payload["path"] == "/embed"
    assert payload["status"] == 200
    assert payload["duration_ms"] == 12
    assert isinstance(payload["custom"], str)
    assert ISO_UTC_RE.fullmatch(payload["timestamp"])
    assert datetime.fromisoformat(payload["timestamp"].replace("Z", "+00:00")).tzinfo == timezone.utc
    assert SECRET not in formatted

    context_free = logging.LogRecord(
        name="app.test",
        level=logging.WARNING,
        pathname=__file__,
        lineno=2,
        msg="no request",
        args=(),
        exc_info=None,
    )
    payload2 = json.loads(JsonFormatter().format(context_free))
    assert "request_id" not in payload2
    assert payload2["level"] == "WARNING"


def test_json_formatter_emits_only_exception_type_when_exc_info_present():
    record = logging.LogRecord(
        name="app.test",
        level=logging.ERROR,
        pathname=__file__,
        lineno=3,
        msg="operation failed",
        args=(),
        exc_info=(ValueError, ValueError(f"hidden {SECRET}"), None),
    )
    formatted = JsonFormatter().format(record)
    payload = json.loads(formatted)
    assert payload["exception_type"] == "ValueError"
    assert "Traceback" not in formatted
    assert "hidden" not in formatted
    assert SECRET not in formatted
    assert "exc_info" not in payload
    assert "stack_info" not in payload

    clean = logging.LogRecord(
        name="app.test",
        level=logging.ERROR,
        pathname=__file__,
        lineno=4,
        msg="plain failure",
        args=(),
        exc_info=None,
    )
    assert "exception_type" not in json.loads(JsonFormatter().format(clean))


def test_configure_logging_is_idempotent_and_propagates_uvicorn_to_json_root():
    configure_logging()
    first_handler = logging.getLogger().handlers[0]
    configure_logging()

    root = logging.getLogger()
    assert root.level == logging.INFO
    assert len(root.handlers) == 1
    assert isinstance(root.handlers[0].formatter, JsonFormatter)
    assert isinstance(first_handler.formatter, JsonFormatter)
    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        assert logging.getLogger(name).handlers == []
    assert logging.getLogger("uvicorn").propagate is True
    assert logging.getLogger("uvicorn.error").propagate is True
    assert logging.getLogger("uvicorn.access").disabled is True


def test_configure_logging_emits_one_json_line_for_uvicorn_and_none_for_access(capsys):
    configure_logging()
    logging.getLogger("uvicorn.error").info("uvicorn started %s", "ok")
    logging.getLogger("uvicorn.access").info("GET /health HTTP/1.1")
    captured = capsys.readouterr()
    lines = [line for line in captured.out.splitlines() if line.strip()]
    assert len(lines) == 1
    payload = json.loads(lines[0])
    assert payload["service"] == "ai-python"
    assert payload["logger"] == "uvicorn.error"
    assert payload["message"] == "uvicorn started ok"
    assert "GET /health HTTP/1.1" not in captured.out


def test_request_id_echo_completion_log_fields_and_context_reset():
    app = create_app(_settings())
    client = TestClient(app)
    capture = _attach_capture()
    try:
        resp = client.get(
            "/health?token=query-secret-123",
            headers={
                "X-Request-Id": "req-py-1",
                "Authorization": f"Bearer {SECRET}",
            },
        )
    finally:
        _detach_capture(capture)

    assert resp.status_code == 200
    assert resp.headers["X-Request-Id"] == "req-py-1"
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    payload = completions[0]
    assert payload["service"] == "ai-python"
    assert payload["level"] == "INFO"
    assert payload["logger"] == "app.request"
    assert payload["message"] == "request completed"
    assert payload["request_id"] == "req-py-1"
    assert payload["method"] == "GET"
    assert payload["path"] == "/health"
    assert payload["status"] == 200
    assert isinstance(payload["duration_ms"], int)
    assert payload["duration_ms"] >= 0
    assert ISO_UTC_RE.fullmatch(payload["timestamp"])
    joined = "\n".join(capture.lines)
    assert "query-secret-123" not in joined
    assert SECRET not in joined
    assert "Bearer" not in joined


def test_missing_or_invalid_request_id_is_replaced_with_uuid_v4():
    client = TestClient(create_app(_settings()))
    capture = _attach_capture()
    try:
        cases = [None, "bad id!", "a" * 65, "bad/slash", "two\nlines"]
        for header in cases:
            headers = {"X-Request-Id": header} if header is not None else {}
            resp = client.get("/health", headers=headers)
            assert resp.status_code == 200
            generated = resp.headers["X-Request-Id"]
            assert UUID_RE.fullmatch(generated), (header, generated)
    finally:
        _detach_capture(capture)
    logged_ids = [p["request_id"] for p in _completion_payloads(capture)]
    assert len(logged_ids) == len(cases)
    assert all(UUID_RE.fullmatch(value) for value in logged_ids)


def test_metrics_endpoint_gets_request_id_header_and_completion_log():
    client = TestClient(create_app(_settings()))
    capture = _attach_capture()
    try:
        resp = client.get("/metrics", headers={"X-Request-Id": "req-metrics-py"})
    finally:
        _detach_capture(capture)

    assert resp.status_code == 200
    assert resp.headers["X-Request-Id"] == "req-metrics-py"
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    assert completions[0]["request_id"] == "req-metrics-py"
    assert completions[0]["path"] == "/metrics"
    assert completions[0]["status"] == 200
    assert "rag_http_requests_total" in resp.text


def test_exception_path_returns_plain_500_with_request_id_and_logs():
    app = create_app(_settings())

    @app.get("/boom")
    async def boom():
        raise RuntimeError(f"boom {SECRET}")

    client = TestClient(app)
    capture = _attach_capture()
    try:
        resp = client.get("/boom", headers={"X-Request-Id": "req-boom-py"})
    finally:
        _detach_capture(capture)

    assert resp.status_code == 500
    assert resp.headers["x-request-id"] == "req-boom-py"
    assert resp.headers["content-type"].startswith("text/plain")
    assert resp.text == "Internal Server Error"
    assert SECRET not in resp.text
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    payload = completions[0]
    assert payload["request_id"] == "req-boom-py"
    assert payload["method"] == "GET"
    assert payload["path"] == "/boom"
    assert payload["status"] == 500
    assert SECRET not in "\n".join(capture.lines)
    metrics = client.get("/metrics")
    assert metrics.status_code == 200
    assert 'rag_http_requests_total{method="GET",route="other",status="500"}' in metrics.text


def _asgi_http_scope(path: str = "/explode", request_id: str = "req-explode") -> dict:
    return {
        "type": "http",
        "method": "GET",
        "path": path,
        "query_string": b"token=secret",
        "headers": [(b"x-request-id", request_id.encode("latin-1"))],
    }


async def _receive_empty():
    return {"type": "http.request", "body": b"", "more_body": False}


def _async_send(sent: list):
    async def send(message):
        sent.append(message)

    return send


async def test_request_context_middleware_turns_unhandled_exception_into_500_with_header():
    class _BoomApp:
        async def __call__(self, scope, receive, send):
            raise RuntimeError(f"boom {SECRET}")

    middleware = RequestContextMiddleware(_BoomApp())
    sent = []
    capture = _attach_capture()
    try:
        await middleware(_asgi_http_scope(), _receive_empty, _async_send(sent))
    finally:
        _detach_capture(capture)

    assert len(sent) == 2
    start, body = sent
    assert start["type"] == "http.response.start"
    assert start["status"] == 500
    headers = {name.lower(): value for name, value in start["headers"]}
    assert headers[b"x-request-id"] == b"req-explode"
    assert headers[b"content-type"].startswith(b"text/plain")
    assert body == {
        "type": "http.response.body",
        "body": b"Internal Server Error",
        "more_body": False,
    }
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    assert completions[0]["status"] == 500
    assert completions[0]["path"] == "/explode"
    assert completions[0]["request_id"] == "req-explode"
    assert SECRET not in "\n".join(capture.lines)


async def test_request_context_middleware_reraises_base_exception_logging_499_without_response():
    class _CancelApp:
        async def __call__(self, scope, receive, send):
            raise asyncio.CancelledError()

    middleware = RequestContextMiddleware(_CancelApp())
    sent = []
    capture = _attach_capture()
    try:
        with pytest.raises(asyncio.CancelledError):
            await middleware(
                _asgi_http_scope("/cancelled", "req-cancel"),
                _receive_empty,
                _async_send(sent),
            )
    finally:
        _detach_capture(capture)

    assert sent == []
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    assert completions[0]["status"] == 499
    assert completions[0]["status"] != 500
    assert completions[0]["path"] == "/cancelled"
    assert completions[0]["request_id"] == "req-cancel"


async def test_request_context_middleware_reraises_exception_after_response_started():
    class _StartedBoomApp:
        async def __call__(self, scope, receive, send):
            await send({"type": "http.response.start", "status": 200, "headers": []})
            raise RuntimeError(f"boom {SECRET}")

    middleware = RequestContextMiddleware(_StartedBoomApp())
    sent = []
    capture = _attach_capture()
    try:
        with pytest.raises(RuntimeError, match="boom"):
            await middleware(
                _asgi_http_scope("/started", "req-started"),
                _receive_empty,
                _async_send(sent),
            )
    finally:
        _detach_capture(capture)

    assert len(sent) == 1
    assert sent[0]["type"] == "http.response.start"
    headers = {name.lower(): value for name, value in sent[0]["headers"]}
    assert headers[b"x-request-id"] == b"req-started"
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    assert completions[0]["status"] == 200
    assert completions[0]["path"] == "/started"
    assert SECRET not in "\n".join(capture.lines)


def test_streaming_response_has_header_and_completion_log():
    client = TestClient(create_app(_settings()))
    capture = _attach_capture()
    try:
        with client.stream(
            "POST",
            "/generate/stream",
            headers={"X-Request-Id": "req-stream-py"},
            json={
                "question": "What?",
                "chunks": [{"citation_id": 1, "filename": "a.md", "text": "Context."}],
            },
        ) as resp:
            assert resp.status_code == 200
            assert resp.headers["X-Request-Id"] == "req-stream-py"
            body = "".join(resp.iter_text())
    finally:
        _detach_capture(capture)

    assert "\"done\"" in body
    assert get_request_id() is None
    completions = _completion_payloads(capture)
    assert len(completions) == 1
    payload = completions[0]
    assert payload["request_id"] == "req-stream-py"
    assert payload["method"] == "POST"
    assert payload["path"] == "/generate/stream"
    assert payload["status"] == 200
    assert isinstance(payload["duration_ms"], int)
    assert payload["duration_ms"] >= 0


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def _wait_for_health(url: str, proc: subprocess.Popen, deadline: float) -> None:
    last_error: Exception | None = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise AssertionError("uvicorn exited before becoming ready")
        try:
            with urllib.request.urlopen(url, timeout=1) as resp:
                if resp.status == 200:
                    return
        except (urllib.error.URLError, OSError) as exc:
            last_error = exc
        time.sleep(0.1)
    raise AssertionError(f"uvicorn did not become ready in time: {last_error}")


def test_subprocess_uvicorn_with_no_access_log_emits_json_stdout():
    ai_python_root = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory() as tempdir:
        env = os.environ.copy()
        env.update(
            {
                "PYTHONPATH": str(ai_python_root),
                "PYTHONUNBUFFERED": "1",
                "AI_MODE": "demo",
                "EMBEDDING_PROVIDER": "demo",
                "LLM_PROVIDER": "demo",
                "LLM_API_KEY": "",
                "EMBEDDING_API_KEY": "",
            }
        )
        stdout = ""
        stderr = ""
        last_failure = ""
        success = False
        for attempt in range(1, 4):
            port = _free_port()
            command = [
                sys.executable,
                "-u",
                "-m",
                "uvicorn",
                "app.main:app",
                "--host",
                "127.0.0.1",
                "--port",
                str(port),
                "--no-access-log",
            ]
            proc = subprocess.Popen(
                command,
                cwd=tempdir,
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            try:
                base = f"http://127.0.0.1:{port}"
                try:
                    _wait_for_health(f"{base}/health", proc, time.monotonic() + 15)
                except AssertionError as exc:
                    last_failure = f"attempt {attempt}: {exc}"
                    continue

                req_health = urllib.request.Request(
                    f"{base}/health", headers={"X-Request-Id": "req-subprocess-py"}
                )
                with urllib.request.urlopen(req_health, timeout=5) as resp:
                    assert resp.status == 200
                    assert resp.headers["X-Request-Id"] == "req-subprocess-py"

                req_metrics = urllib.request.Request(
                    f"{base}/metrics", headers={"X-Request-Id": "req-subprocess-metrics"}
                )
                with urllib.request.urlopen(req_metrics, timeout=5) as resp:
                    assert resp.status == 200
                    assert resp.headers["X-Request-Id"] == "req-subprocess-metrics"
                    metrics_body = resp.read().decode("utf-8")
                assert "rag_http_requests_total" in metrics_body
                success = True
                break
            finally:
                if proc.poll() is None:
                    proc.terminate()
                try:
                    out, err = proc.communicate(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    out, err = proc.communicate(timeout=10)
                stdout, stderr = out, err
        if not success:
            raise AssertionError(
                f"uvicorn subprocess failed after 3 attempts: {last_failure}; "
                f"stdout={stdout!r}; stderr={stderr!r}"
            )

    assert proc.returncode is not None
    assert "GET /health HTTP/1.1" not in stdout
    assert "GET /health HTTP/1.1" not in stderr
    lines = [line for line in stdout.splitlines() if line.strip()]
    assert lines, f"no stdout captured; stderr={stderr}"
    payloads = []
    for line in lines:
        try:
            payload = json.loads(line)
        except json.JSONDecodeError as exc:
            raise AssertionError(f"non-JSON uvicorn stdout line: {line!r}; stderr={stderr}") from exc
        assert payload.get("service") == "ai-python"
        assert "message" in payload
        assert "color_message" not in payload
        assert "color_message" not in line
        assert "\x1b" not in line
        assert "exception_type" not in payload
        payloads.append(payload)

    completions = [
        p
        for p in payloads
        if p.get("logger") == "app.request"
        and p.get("message") == "request completed"
    ]
    health_log = [
        p
        for p in completions
        if p.get("path") == "/health" and p.get("request_id") == "req-subprocess-py"
    ]
    metrics_log = [
        p
        for p in completions
        if p.get("path") == "/metrics" and p.get("request_id") == "req-subprocess-metrics"
    ]
    assert health_log, payloads
    assert metrics_log, payloads
    assert health_log[0]["status"] == 200
    assert metrics_log[0]["status"] == 200
