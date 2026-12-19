from __future__ import annotations

import time
from typing import Any, Awaitable, Callable

from prometheus_client import CONTENT_TYPE_LATEST, Counter, Histogram, generate_latest

BUCKETS = (0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10)

_KNOWN_ROUTES = frozenset({
    "/parse",
    "/embed",
    "/generate",
    "/generate/stream",
    "/health",
    "/metrics",
})

http_requests_total = Counter(
    "rag_http_requests_total",
    "Total HTTP requests handled by ai-python",
    ["method", "route", "status"],
)
http_request_duration_seconds = Histogram(
    "rag_http_request_duration_seconds",
    "HTTP request duration in seconds",
    ["method", "route"],
    buckets=BUCKETS,
)
upstream_requests_total = Counter(
    "rag_upstream_requests_total",
    "Total upstream requests attempted by ai-python",
    ["operation", "outcome"],
)
upstream_request_duration_seconds = Histogram(
    "rag_upstream_request_duration_seconds",
    "Upstream request duration in seconds",
    ["operation"],
    buckets=BUCKETS,
)
ollama_model_missing_total = Counter(
    "rag_ollama_model_missing_total",
    "Total Ollama model-not-found responses",
)
stream_requests_total = Counter(
    "rag_stream_requests_total",
    "Total accepted streaming generation requests",
)


def normalize_route(path: str) -> str:
    return path if path in _KNOWN_ROUTES else "other"


def observe_http(method: str, route: str, status: int, duration_s: float) -> None:
    http_requests_total.labels(method=method, route=route, status=str(status)).inc()
    http_request_duration_seconds.labels(method=method, route=route).observe(duration_s)


def observe_upstream(operation: str, outcome: str, duration_s: float) -> None:
    upstream_requests_total.labels(operation=operation, outcome=outcome).inc()
    upstream_request_duration_seconds.labels(operation=operation).observe(duration_s)


def observe_ollama_model_missing() -> None:
    ollama_model_missing_total.inc()


def observe_stream_request() -> None:
    stream_requests_total.inc()


def render_metrics() -> tuple[bytes, str]:
    return generate_latest(), CONTENT_TYPE_LATEST


class MetricsMiddleware:
    """Pure ASGI middleware so streaming responses are never buffered."""

    def __init__(self, app: Callable[..., Awaitable[None]]) -> None:
        self._app = app

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self._app(scope, receive, send)
            return
        path = scope.get("path", "")
        if path == "/metrics":
            await self._app(scope, receive, send)
            return

        method = str(scope.get("method", "GET")).upper()
        route = normalize_route(path)
        start = time.perf_counter()
        status = 200
        response_started = False

        async def send_wrapper(message: dict[str, Any]) -> None:
            nonlocal status, response_started
            if message.get("type") == "http.response.start":
                response_started = True
                status = int(message.get("status", 200))
            await send(message)

        try:
            await self._app(scope, receive, send_wrapper)
        except Exception:
            if not response_started:
                status = 500
            raise
        finally:
            observe_http(method, route, status, time.perf_counter() - start)
