from __future__ import annotations

from contextvars import ContextVar
from datetime import datetime, timezone
import json
import logging
import re
import sys
import time
import uuid
from typing import Any, Awaitable, Callable

REQUEST_ID_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
REQUEST_ID_HEADER = "x-request-id"

request_id_var: ContextVar[str | None] = ContextVar("request_id", default=None)

_STANDARD_RECORD_ATTRS = frozenset(
    logging.LogRecord("", 0, "", 0, "", (), None).__dict__.keys()
) | {"message", "asctime", "color_message"}

_INTERNAL_ERROR_BODY = b"Internal Server Error"

request_logger = logging.getLogger("app.request")


def get_request_id() -> str | None:
    return request_id_var.get()


class JsonFormatter(logging.Formatter):
    """Render one log record as a single-line JSON object."""

    def format(self, record: logging.LogRecord) -> str:
        timestamp = (
            datetime.fromtimestamp(record.created, tz=timezone.utc)
            .isoformat(timespec="milliseconds")
            .replace("+00:00", "Z")
        )
        payload: dict[str, Any] = {
            "timestamp": timestamp,
            "level": record.levelname,
            "service": "ai-python",
            "logger": record.name,
            "message": record.getMessage(),
        }
        exception_info = record.exc_info
        if (
            exception_info
            and isinstance(exception_info, tuple)
            and exception_info[0] is not None
        ):
            exception_type = getattr(exception_info[0], "__name__", None)
            if exception_type:
                payload["exception_type"] = exception_type
        context_request_id = request_id_var.get()
        if context_request_id:
            payload["request_id"] = context_request_id
        for key, value in record.__dict__.items():
            if key in _STANDARD_RECORD_ATTRS or key in payload:
                continue
            if key == "request_id":
                if context_request_id:
                    continue
                payload["request_id"] = value
                continue
            payload[key] = value
        return json.dumps(payload, ensure_ascii=False, default=str, separators=(",", ":"))


def configure_logging() -> None:
    """Configure root/uvicorn logging to emit JSON on stdout (idempotent)."""
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    for handler in list(root.handlers):
        root.removeHandler(handler)
    handler = logging.StreamHandler(sys.stdout)
    handler.setLevel(logging.INFO)
    handler.setFormatter(JsonFormatter())
    root.addHandler(handler)

    for name in ("uvicorn", "uvicorn.error", "uvicorn.access"):
        logger = logging.getLogger(name)
        for existing in list(logger.handlers):
            logger.removeHandler(existing)
    logging.getLogger("uvicorn").propagate = True
    logging.getLogger("uvicorn.error").propagate = True
    logging.getLogger("uvicorn.access").disabled = True
    for name in ("httpx", "httpcore"):
        logging.getLogger(name).setLevel(logging.WARNING)


def _request_header(scope: dict[str, Any]) -> str | None:
    for raw_name, raw_value in scope.get("headers", []):
        if raw_name.lower() == b"x-request-id":
            try:
                return raw_value.decode("latin-1")
            except (UnicodeDecodeError, AttributeError):
                return None
    return None


class RequestContextMiddleware:
    """Pure ASGI request-id correlation and structured completion logging."""

    def __init__(self, app: Callable[..., Awaitable[None]]) -> None:
        self._app = app

    async def __call__(
        self,
        scope: dict[str, Any],
        receive: Callable[[], Awaitable[dict[str, Any]]],
        send: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        if scope.get("type") != "http":
            await self._app(scope, receive, send)
            return

        incoming = _request_header(scope)
        if incoming is not None and REQUEST_ID_PATTERN.fullmatch(incoming):
            request_id = incoming
        else:
            request_id = str(uuid.uuid4())

        token = request_id_var.set(request_id)
        method = str(scope.get("method", "GET")).upper()
        path = str(scope.get("path") or "/")
        start = time.perf_counter()
        status = 200
        response_started = False

        async def send_wrapper(message: dict[str, Any]) -> None:
            nonlocal status, response_started
            if message.get("type") == "http.response.start":
                response_started = True
                status = int(message.get("status", 200))
                headers = [
                    (name, value)
                    for name, value in message.get("headers", [])
                    if name.lower() != b"x-request-id"
                ]
                headers.append((b"x-request-id", request_id.encode("latin-1")))
                message = {**message, "headers": headers}
            await send(message)

        try:
            await self._app(scope, receive, send_wrapper)
        except BaseException as exc:
            if isinstance(exc, Exception) and not response_started:
                status = 500
                await send_wrapper(
                    {
                        "type": "http.response.start",
                        "status": 500,
                        "headers": [
                            (b"content-type", b"text/plain; charset=utf-8"),
                            (b"content-length", str(len(_INTERNAL_ERROR_BODY)).encode("ascii")),
                        ],
                    }
                )
                await send_wrapper(
                    {
                        "type": "http.response.body",
                        "body": _INTERNAL_ERROR_BODY,
                        "more_body": False,
                    }
                )
            else:
                if not response_started and not isinstance(exc, Exception):
                    status = 499
                raise
        finally:
            duration_ms = max(0, int(round((time.perf_counter() - start) * 1000)))
            request_logger.info(
                "request completed",
                extra={
                    "request_id": request_id,
                    "method": method,
                    "path": path,
                    "status": status,
                    "duration_ms": duration_ms,
                },
            )
            request_id_var.reset(token)
