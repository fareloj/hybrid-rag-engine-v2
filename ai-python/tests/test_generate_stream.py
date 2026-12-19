import json
import logging

import httpx
import pytest
import respx
from fastapi.testclient import TestClient

from app.config import Settings
from app.demo_mode import DEMO_TEXT_MODEL
from app.llm_client import (
    ChunkInput,
    LlmClient,
    MissingApiKeyError,
    UpstreamApiError,
)
from app.main import create_app

CHAT_URL = "https://api.example.test/v1/chat/completions"
SECRET = "sk-stream-secret-0123456789abcdef0123456789"
CHUNKS = [
    ChunkInput(
        citation_id=1,
        filename="arch.md",
        text="Rust provides vector search and BM25. It is fast and memory safe.",
    )
]


def _settings(**overrides) -> Settings:
    values = dict(
        llm_api_key=SECRET,
        embedding_api_key=SECRET,
        chat_url=CHAT_URL,
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        llm_provider="cloud",
        embedding_provider="demo",
    )
    values.update(overrides)
    return Settings(**values)


def _demo_settings() -> Settings:
    return Settings(
        llm_api_key="",
        embedding_api_key="",
        chat_url=CHAT_URL,
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        ai_mode="demo",
        embedding_provider="demo",
        llm_provider="demo",
    )


class _ChunkedStream(httpx.AsyncByteStream):
    def __init__(self, chunks: list[bytes]) -> None:
        self._chunks = chunks

    async def __aiter__(self):
        for chunk in self._chunks:
            yield chunk


def _sse_bytes(*lines: str) -> bytes:
    return b"".join((line + "\n\n").encode("utf-8") for line in lines)


def _parse_sse_lines(lines) -> list[dict]:
    events = []
    for line in lines:
        if not line:
            continue
        assert line.startswith("data: "), line
        events.append(json.loads(line[len("data: ") :]))
    return events


async def _collect(client: LlmClient) -> list:
    events = []
    async for event in client.generate_stream("Which language is fast?", CHUNKS):
        events.append(event)
    return events


def test_check_generate_ready_demo_and_cloud_missing_key():
    demo = LlmClient(_demo_settings())
    assert demo.check_generate_ready() is None

    cloud = LlmClient(_settings())
    assert cloud.check_generate_ready() is None

    missing = LlmClient(_settings(llm_api_key=""))
    with pytest.raises(MissingApiKeyError) as exc_info:
        missing.check_generate_ready()
    assert "LLM API key is not configured" in str(exc_info.value)


async def test_demo_generate_stream_slices_full_answer_and_ends_done(monkeypatch=None):
    client = LlmClient(_demo_settings())
    expected = await client.generate("Which language is fast?", CHUNKS)
    events = await _collect(client)
    assert events
    deltas = [event.text for event in events if event.kind == "delta"]
    assert deltas and all(0 < len(text) <= 32 for text in deltas)
    assert "".join(deltas) == expected.answer
    done = events[-1]
    assert done.kind == "done"
    assert done.model == DEMO_TEXT_MODEL
    assert done.usage is None
    assert done.status is None
    assert done.message is None
    assert client._client is None


async def test_demo_generate_stream_empty_answer_emits_no_deltas_then_done(monkeypatch):
    monkeypatch.setattr("app.llm_client.demo_generate", lambda question, chunks: "")
    client = LlmClient(_demo_settings())
    events = await _collect(client)
    assert len(events) == 1
    assert events[0].kind == "done"
    assert events[0].model == DEMO_TEXT_MODEL
    assert events[0].usage is None


@respx.mock
async def test_cloud_generate_stream_payload_and_sse_parsing_across_chunk_boundaries():
    captured = {}

    def _handler(request: httpx.Request) -> httpx.Response:
        captured["json"] = json.loads(request.read().decode("utf-8"))
        captured["headers"] = {k.lower(): v for k, v in request.headers.items()}
        chunks = [
            b'data: {"model":"gpt-stream","choices":[{"delta":{"role":"assistant"}}]}\n\n',
            b'data: {"choices":[{"delta":{"content":null}}]}\n\n',
            b'data: {"choices":[{"delta":{"content":"Hel',
            b'lo"}}]}\n\ndata: {"choices":[{"delta":{"content":" world"}}]}\n\n',
            b'data: {"choices":[],"model":"gpt-stream-final","usage":'
            b'{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}\n\n',
            b"data: [DONE]\n\n",
        ]
        return httpx.Response(
            200,
            headers={"content-type": "text/event-stream"},
            stream=_ChunkedStream(chunks),
        )

    respx.post(CHAT_URL).mock(side_effect=_handler)
    client = LlmClient(_settings())
    events = await _collect(client)

    assert captured["json"]["stream"] is True
    assert captured["json"]["stream_options"] == {"include_usage": True}
    assert captured["json"]["model"] == "deepseek-v4.1-flash"
    assert captured["json"]["temperature"] == 0.2
    assert "[1] (arch.md)" in captured["json"]["messages"][1]["content"]
    assert captured["headers"]["authorization"] == f"Bearer {SECRET}"
    assert captured["headers"]["content-type"] == "application/json"
    assert captured["headers"]["user-agent"] == "hybrid-rag-ai-python/0.1"
    assert captured["headers"]["x-opencode-session"].startswith("ragv2-")

    assert [(event.kind, event.text) for event in events[:-1]] == [
        ("delta", "Hello"),
        ("delta", " world"),
    ]
    done = events[-1]
    assert done.kind == "done"
    assert done.model == "gpt-stream-final"
    assert done.usage == {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
    assert events[-1].message is None


@respx.mock
async def test_cloud_generate_stream_missing_usage_stays_null_and_ignores_non_data_lines():
    body = _sse_bytes(
        ": keepalive comment",
        "event: message",
        'data: {"choices":[{"delta":{},"finish_reason":null}]}',
        'data: {"model":"gpt-model","choices":[{"delta":{"content":"Answer"}}]}',
        'data: {"choices":[{"delta":{"content":"!"}}]}',
        "data: [DONE]",
        'data: {"this":"after done is ignored"}',
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    events = await _collect(LlmClient(_settings()))
    assert [(event.kind, event.text) for event in events[:-1]] == [
        ("delta", "Answer"),
        ("delta", "!"),
    ]
    done = events[-1]
    assert done.kind == "done"
    assert done.model == "gpt-model"
    assert done.usage is None


@respx.mock
async def test_cloud_generate_stream_eof_without_done_yields_502_error_and_no_done():
    respx.post(CHAT_URL).mock(
        return_value=httpx.Response(
            200,
            content=_sse_bytes('data: {"choices":[{"delta":{"content":"partial"}}]}'),
        )
    )
    events = await _collect(LlmClient(_settings()))
    assert [(event.kind, event.text) for event in events[:-1]] == [("delta", "partial")]
    assert events[-1].kind == "error"
    assert events[-1].status == 502
    assert events[-1].message == "Chat completion streaming API ended unexpectedly."
    assert not any(event.kind == "done" for event in events)


@respx.mock
async def test_cloud_generate_stream_empty_model_falls_back_to_configured():
    body = _sse_bytes(
        'data: {"model":"","choices":[{"delta":{"content":"A"}}]}',
        'data: {"model":"","choices":[{"delta":{"content":"B"}}]}',
        "data: [DONE]",
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    events = await _collect(LlmClient(_settings()))
    assert [event.text for event in events if event.kind == "delta"] == ["A", "B"]
    assert events[-1].kind == "done"
    assert events[-1].model == "deepseek-v4.1-flash"


@respx.mock
async def test_cloud_generate_stream_empty_model_does_not_override_earlier_model():
    body = _sse_bytes(
        'data: {"model":"gpt-model","choices":[{"delta":{"content":"A"}}]}',
        'data: {"model":"","choices":[{"delta":{"content":"B"}}]}',
        "data: [DONE]",
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    events = await _collect(LlmClient(_settings()))
    assert [event.text for event in events if event.kind == "delta"] == ["A", "B"]
    assert events[-1].kind == "done"
    assert events[-1].model == "gpt-model"


@respx.mock
async def test_cloud_generate_stream_valid_usage_kept_when_later_usage_malformed():
    body = _sse_bytes(
        'data: {"choices":[{"delta":{"content":"A"}}],"usage":'
        '{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}',
        'data: {"choices":[{"delta":{"content":"B"}}],"usage":'
        '{"prompt_tokens":true,"completion_tokens":4,"total_tokens":4}}',
        'data: {"choices":[{"delta":{"content":"C"}}],"usage":'
        '{"prompt_tokens":-1,"completion_tokens":4,"total_tokens":4}}',
        "data: [DONE]",
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    events = await _collect(LlmClient(_settings()))
    assert [event.text for event in events if event.kind == "delta"] == ["A", "B", "C"]
    assert events[-1].kind == "done"
    assert events[-1].usage == {"prompt_tokens": 2, "completion_tokens": 1, "total_tokens": 3}


@respx.mock
async def test_cloud_generate_stream_http_errors_preserve_status_and_sanitize():
    respx.post(CHAT_URL).mock(
        side_effect=[
            httpx.Response(
                429,
                json={"error": {"message": f"Too many requests for key {SECRET}"}},
            ),
            httpx.Response(503, text=f"Service overloaded for key {SECRET}"),
        ]
    )
    client = LlmClient(_settings())
    rate_limited = await _collect(client)
    assert len(rate_limited) == 1
    assert rate_limited[0].kind == "error"
    assert rate_limited[0].status == 429
    assert "Too many requests" in rate_limited[0].message
    assert SECRET not in rate_limited[0].message
    assert "[REDACTED]" in rate_limited[0].message

    overloaded = await _collect(client)
    assert len(overloaded) == 1
    assert overloaded[0].kind == "error"
    assert overloaded[0].status == 503
    assert "Service overloaded" in overloaded[0].message
    assert SECRET not in overloaded[0].message


@respx.mock
async def test_cloud_generate_stream_transport_timeout_yields_sanitized_503_error():
    respx.post(CHAT_URL).mock(side_effect=httpx.ReadTimeout(f"timed out {SECRET}"))
    events = await _collect(LlmClient(_settings()))
    assert len(events) == 1
    assert events[0].kind == "error"
    assert events[0].status == 503
    assert events[0].message == "Chat completion streaming service is unavailable."
    assert SECRET not in events[0].message


@pytest.mark.parametrize(
    "body",
    [
        "data: {not json}\n\n",
        "data: []\n\n",
        'data: {"choices":"nope"}\n\n',
        'data: {"choices":[]}\n\n',
        'data: {"choices":[],"usage":{"prompt_tokens":1}}\n\n',
        'data: {"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":true}}\n\n',
        'data: {"choices":[1]}\n\n',
        'data: {"choices":[{"delta":"bad"}]}\n\n',
        'data: {"choices":[{"delta":{"content":123}}]}\n\n',
        'data: {"choices":[{"delta":{"content":["part"]}}]}\n\n',
        'data: {"model":123,"choices":[{"delta":{"content":"x"}}]}\n\n',
        'data: {"choices":[{"delta":{"content":"ok"}}]}\n\ndata: {"choices":[]}\n\n',
    ],
)
@respx.mock
async def test_cloud_generate_stream_malformed_data_yields_502_error_and_no_done(body):
    respx.post(CHAT_URL).mock(
        return_value=httpx.Response(200, content=body.encode("utf-8"))
    )
    events = await _collect(LlmClient(_settings()))
    assert events[-1].kind == "error"
    assert events[-1].status == 502
    assert events[-1].message == "Chat completion streaming API returned malformed data."
    assert not any(event.kind == "done" for event in events)


def _endpoint_post(client: TestClient, body: dict, path: str = "/generate/stream"):
    return client.post(path, json=body)


def test_generate_stream_endpoint_demo_joins_non_stream_and_sets_headers():
    app = create_app(_demo_settings())
    client = TestClient(app)
    body = {
        "question": "Which language is fast?",
        "chunks": [
            {
                "citation_id": 1,
                "filename": "arch.md",
                "text": "Rust provides vector search and BM25. It is fast and memory safe.",
            }
        ],
    }
    non_stream = _endpoint_post(client, body, "/generate")
    assert non_stream.status_code == 200
    answer = non_stream.json()["answer"]

    with client.stream(
        "POST",
        "/generate/stream",
        json=body,
        headers={"X-Request-Id": "req-stream-endpoint"},
    ) as resp:
        assert resp.status_code == 200
        assert resp.headers["content-type"].startswith("text/event-stream")
        assert resp.headers["cache-control"] == "no-cache"
        assert resp.headers["x-accel-buffering"] == "no"
        assert resp.headers["x-request-id"] == "req-stream-endpoint"
        raw_lines = list(resp.iter_lines())

    events = _parse_sse_lines(raw_lines)
    deltas = [event["text"] for event in events if event["type"] == "delta"]
    assert deltas and all(0 < len(text) <= 32 for text in deltas)
    assert "".join(deltas) == answer
    assert events[-1] == {"type": "done", "model": DEMO_TEXT_MODEL, "usage": None}
    assert all(set(event.keys()) <= {"type", "text", "model", "usage"} for event in events)
    raw = "\n".join(raw_lines)
    assert '"type": ' not in raw
    assert '"type":"delta"' in raw


def test_generate_stream_endpoint_missing_key_returns_503_json_before_stream():
    app = create_app(_settings(llm_api_key="", embedding_api_key="", llm_provider="cloud"))
    client = TestClient(app)
    body = {
        "question": "Q?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
    }
    with respx.mock(assert_all_called=False) as mock:
        route = mock.post(CHAT_URL).mock(side_effect=AssertionError("upstream must not be called"))
        resp = _endpoint_post(client, body)
        assert route.call_count == 0
    assert resp.status_code == 503
    assert resp.headers["content-type"].startswith("application/json")
    assert "LLM API key is not configured" in resp.json()["detail"]
    assert "x-accel-buffering" not in {k.lower() for k in resp.headers}


def test_generate_stream_endpoint_empty_chunks_returns_422():
    client = TestClient(create_app(_demo_settings()))
    resp = _endpoint_post(client, {"question": "Q?", "chunks": []})
    assert resp.status_code == 422


@respx.mock
def test_generate_stream_endpoint_cloud_maps_events_compact_unicode_and_no_secret(caplog):
    caplog.set_level(logging.DEBUG)
    body = _sse_bytes(
        'data: {"model":"gpt-stream","choices":[{"delta":{"content":"Ol\\u00e1 e "}}]}',
        'data: {"choices":[{"delta":{"content":"mundo"}}]}',
        'data: {"choices":[],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}',
        "data: [DONE]",
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    client = TestClient(create_app(_settings()))
    request_body = {
        "question": "Q?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
    }
    with client.stream("POST", "/generate/stream", json=request_body) as resp:
        assert resp.status_code == 200
        assert resp.headers["content-type"].startswith("text/event-stream")
        raw_lines = list(resp.iter_lines())
    events = _parse_sse_lines(raw_lines)
    assert events == [
        {"type": "delta", "text": "Olá e "},
        {"type": "delta", "text": "mundo"},
        {
            "type": "done",
            "model": "gpt-stream",
            "usage": {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5},
        },
    ]
    raw = "\n".join(raw_lines)
    assert "Olá e " in raw
    assert "\\u00e1" not in raw
    assert '"type": ' not in raw
    assert SECRET not in raw
    assert SECRET not in caplog.text


@respx.mock
def test_generate_stream_endpoint_upstream_error_event_shape_and_sanitized():
    respx.post(CHAT_URL).mock(
        return_value=httpx.Response(
            429,
            json={"error": {"message": f"rate limited for key {SECRET}"}},
        )
    )
    client = TestClient(create_app(_settings()))
    request_body = {
        "question": "Q?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
    }
    with client.stream("POST", "/generate/stream", json=request_body) as resp:
        assert resp.status_code == 200
        events = _parse_sse_lines(list(resp.iter_lines()))
    assert len(events) == 1
    assert events[0]["type"] == "error"
    assert events[0]["status"] == 429
    assert "rate limited" in events[0]["message"]
    assert SECRET not in events[0]["message"]


@respx.mock
def test_generate_stream_endpoint_eof_without_done_emits_error_event_and_no_done():
    respx.post(CHAT_URL).mock(
        return_value=httpx.Response(
            200,
            content=_sse_bytes('data: {"choices":[{"delta":{"content":"partial"}}]}'),
        )
    )
    client = TestClient(create_app(_settings()))
    request_body = {
        "question": "Q?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
    }
    with client.stream("POST", "/generate/stream", json=request_body) as resp:
        assert resp.status_code == 200
        raw_lines = list(resp.iter_lines())
    events = _parse_sse_lines(raw_lines)
    assert events == [
        {"type": "delta", "text": "partial"},
        {
            "type": "error",
            "status": 502,
            "message": "Chat completion streaming API ended unexpectedly.",
        },
    ]
    assert not any(event.get("type") == "done" for event in events)


@respx.mock
def test_generate_stream_endpoint_done_omits_usage_when_none():
    body = _sse_bytes(
        'data: {"choices":[{"delta":{"content":"Hi"}}]}',
        "data: [DONE]",
    )
    respx.post(CHAT_URL).mock(return_value=httpx.Response(200, content=body))
    client = TestClient(create_app(_settings()))
    request_body = {
        "question": "Q?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
    }
    with client.stream("POST", "/generate/stream", json=request_body) as resp:
        raw_lines = list(resp.iter_lines())
    events = _parse_sse_lines(raw_lines)
    assert events[-1] == {"type": "done", "model": "deepseek-v4.1-flash", "usage": None}
