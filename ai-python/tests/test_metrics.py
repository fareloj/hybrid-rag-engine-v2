"""Prometheus metrics tests for ai-python (Front 4 Task 2).

The default Prometheus registry is process-global, so all assertions use
deltas around operations instead of assuming zero starting counters.
"""

from __future__ import annotations

import re

import httpx
import pytest
import respx
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app

CHAT_URL = "https://api.example.test/v1/chat/completions"
EMBED_URL = "https://api.example.test/v1/embeddings"
OLLAMA_URL = "http://ollama.test:11434"
OLLAMA_EMBED_URL = f"{OLLAMA_URL}/api/embed"
SECRET = "sk-test-secret-999"


def _settings(**overrides):
    values = {
        "llm_api_key": SECRET,
        "embedding_api_key": SECRET,
        "chat_url": CHAT_URL,
        "embedding_url": EMBED_URL,
        "text_model": "deepseek-v4.1-flash",
        "embedding_model": "gemini-embedding-2",
        "embed_batch_size": 32,
    }
    values.update(overrides)
    return Settings(**values)


def _demo_settings():
    return Settings(
        llm_api_key="",
        embedding_api_key="",
        chat_url=CHAT_URL,
        embedding_url=EMBED_URL,
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        ai_mode="demo",
        embedding_provider="demo",
        llm_provider="demo",
    )


def _metric_value(body: str, name: str, **labels: str) -> float:
    """Sum a metric series matching name + all given labels in exposition text."""
    total = 0.0
    for line in body.splitlines():
        if line.startswith("#") or not line.strip():
            continue
        match = re.match(r"^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)$", line)
        if not match:
            continue
        sample, label_text, raw_value = match.groups()
        if sample != name:
            continue
        labels_in_line = dict(re.findall(r'(\w+)="((?:[^"\\]|\\.)*)"', label_text or ""))
        if all(labels_in_line.get(k) == v for k, v in labels.items()):
            total += float(raw_value)
    return total


def _scrape(client: TestClient) -> str:
    resp = client.get("/metrics")
    assert resp.status_code == 200
    return resp.text


def test_metrics_endpoint_content_type_and_names():
    client = TestClient(create_app(_settings()))
    resp = client.get("/metrics", headers={"X-Request-Id": "req-metrics-content"})
    assert resp.status_code == 200
    assert resp.headers["x-request-id"] == "req-metrics-content"
    assert resp.headers["content-type"].startswith("text/plain")
    assert "rag_http_requests_total" in resp.text
    assert "rag_http_request_duration_seconds" in resp.text
    assert "rag_upstream_requests_total" in resp.text
    assert "rag_upstream_request_duration_seconds" in resp.text
    assert "rag_ollama_model_missing_total" in resp.text
    assert "rag_stream_requests_total" in resp.text
    assert SECRET not in resp.text


def test_http_metrics_count_health_and_normalize_unknown_routes():
    client = TestClient(create_app(_settings()))
    before_health = _metric_value(
        _scrape(client), "rag_http_requests_total",
        method="GET", route="/health", status="200")
    before_other = _metric_value(
        _scrape(client), "rag_http_requests_total",
        method="GET", route="other", status="404")

    health = client.get("/health", headers={"X-Request-Id": "req-health-metrics"})
    assert health.status_code == 200
    assert health.headers["x-request-id"] == "req-health-metrics"
    missing = client.get("/no-such-path")
    assert missing.status_code == 404
    assert missing.headers["x-request-id"]

    after = _scrape(client)
    assert _metric_value(after, "rag_http_requests_total",
                         method="GET", route="/health", status="200") == before_health + 1
    assert _metric_value(after, "rag_http_requests_total",
                         method="GET", route="other", status="404") == before_other + 1
    # Histogram count for the same series also recorded.
    assert _metric_value(after, "rag_http_request_duration_seconds_count",
                         method="GET", route="/health") >= 1


def test_metrics_endpoint_is_excluded_from_http_metrics():
    client = TestClient(create_app(_settings()))
    before = _metric_value(
        _scrape(client), "rag_http_requests_total",
        method="GET", route="/metrics", status="200")
    _scrape(client)
    _scrape(client)
    after = _metric_value(
        _scrape(client), "rag_http_requests_total",
        method="GET", route="/metrics", status="200")
    assert after == before


@respx.mock
def test_cloud_embed_success_and_error_count_upstream_attempts():
    route = respx.post(EMBED_URL).mock(side_effect=[
        httpx.Response(200, json={
            "model": "gemini-embedding-2",
            "data": [{"index": 0, "embedding": [0.1, 0.2]}],
        }),
        httpx.Response(500, json={"error": {"message": "boom-secret-detail"}}),
    ])
    client = TestClient(create_app(_settings()))
    before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="embed", outcome="success")
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="embed", outcome="error")

    ok = client.post("/embed", json={"texts": ["hello"]})
    assert ok.status_code == 200
    err = client.post("/embed", json={"texts": ["hello"]})
    assert err.status_code == 500
    assert "boom-secret-detail" not in _scrape(client)

    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="embed", outcome="success") == before_ok + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="embed", outcome="error") == before_err + 1
    assert _metric_value(after, "rag_upstream_request_duration_seconds_count",
                         operation="embed") >= 2
    assert route.call_count == 2


@respx.mock
def test_generate_and_image_describe_count_upstream():
    respx.post(CHAT_URL).mock(side_effect=[
        httpx.Response(200, json={
            "model": "text-model",
            "choices": [{"message": {"content": "the answer"}}],
        }),
        httpx.Response(200, json={
            "model": "text-model",
            "choices": [{"message": {"content": "image description"}}],
        }),
    ])
    client = TestClient(create_app(_settings()))
    before_gen = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate", outcome="success")
    before_img = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="image_describe", outcome="success")

    gen = client.post("/generate", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    })
    assert gen.status_code == 200
    img = client.post("/parse", files={"file": ("pic.png", b"\x89PNG-fake-bytes", "image/png")})
    assert img.status_code == 200

    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate", outcome="success") == before_gen + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="image_describe", outcome="success") == before_img + 1


def test_missing_api_key_counts_http_but_not_upstream_or_stream():
    settings = _settings(llm_api_key="", embedding_api_key="")
    client = TestClient(create_app(settings))
    before_http = _metric_value(_scrape(client), "rag_http_requests_total",
                                method="POST", route="/generate", status="503")
    before_up = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate", outcome="error")
    before_stream = _metric_value(_scrape(client), "rag_stream_requests_total")

    resp = client.post("/generate", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    })
    assert resp.status_code == 503
    stream_resp = client.post("/generate/stream", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    })
    assert stream_resp.status_code == 503

    after = _scrape(client)
    assert _metric_value(after, "rag_http_requests_total",
                         method="POST", route="/generate", status="503") == before_http + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate", outcome="error") == before_up
    assert _metric_value(after, "rag_stream_requests_total") == before_stream


@respx.mock
def test_ollama_404_increments_model_missing_and_upstream_error():
    respx.post(OLLAMA_EMBED_URL).mock(
        return_value=httpx.Response(404, json={"error": "model not found"}))
    settings = _settings(
        llm_api_key="", embedding_api_key="",
        embedding_provider="ollama", llm_provider="demo",
        ollama_base_url=OLLAMA_URL, ollama_embedding_model="qwen3-embedding:0.6b",
    )
    client = TestClient(create_app(settings))
    before_missing = _metric_value(_scrape(client), "rag_ollama_model_missing_total")
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="embed", outcome="error")

    resp = client.post("/embed", json={"texts": ["hello"]})
    assert resp.status_code == 404

    after = _scrape(client)
    assert _metric_value(after, "rag_ollama_model_missing_total") == before_missing + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="embed", outcome="error") == before_err + 1


def test_demo_mode_counts_stream_but_not_upstream():
    client = TestClient(create_app(_demo_settings()))
    before_stream = _metric_value(_scrape(client), "rag_stream_requests_total")
    before_embed = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                 operation="embed", outcome="success")
    before_gen = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate", outcome="success")

    embed = client.post("/embed", json={"texts": ["hello"]})
    assert embed.status_code == 200
    gen = client.post("/generate", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    })
    assert gen.status_code == 200

    with client.stream("POST", "/generate/stream", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    }) as stream_resp:
        assert stream_resp.status_code == 200
        body = "".join(stream_resp.iter_text())
    assert "[DONE]" not in body  # ai-python stream ends with a done event payload
    assert "\"done\"" in body

    after = _scrape(client)
    assert _metric_value(after, "rag_stream_requests_total") == before_stream + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="embed", outcome="success") == before_embed
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate", outcome="success") == before_gen
    # HTTP metrics still count the demo requests with final streaming status.
    assert _metric_value(after, "rag_http_requests_total",
                         method="POST", route="/generate/stream", status="200") >= 1


@respx.mock
def test_cloud_stream_counts_stream_and_upstream_once():
    def _handler(request):
        sse = (
            'data: {"model":"text-model","choices":[{"delta":{"content":"hi"}}]}\n\n'
            'data: [DONE]\n\n'
        )
        return httpx.Response(200, content=sse.encode(), headers={"content-type": "text/event-stream"})

    respx.post(CHAT_URL).mock(side_effect=_handler)
    client = TestClient(create_app(_settings()))
    before_stream = _metric_value(_scrape(client), "rag_stream_requests_total")
    before_up = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate_stream", outcome="success")
    before_up_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                  operation="generate_stream", outcome="error")

    with client.stream("POST", "/generate/stream", json={
        "question": "q?",
        "chunks": [{"citation_id": 1, "filename": "a.md", "text": "ctx"}],
    }) as resp:
        assert resp.status_code == 200
        body = "".join(resp.iter_text())
    assert "hi" in body

    after = _scrape(client)
    assert _metric_value(after, "rag_stream_requests_total") == before_stream + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="success") == before_up + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="error") == before_up_err


def test_normalize_route_known_and_unknown():
    from app.metrics import normalize_route

    assert normalize_route("/parse") == "/parse"
    assert normalize_route("/embed") == "/embed"
    assert normalize_route("/generate") == "/generate"
    assert normalize_route("/generate/stream") == "/generate/stream"
    assert normalize_route("/health") == "/health"
    assert normalize_route("/metrics") == "/metrics"
    assert normalize_route("/documents/secret-id") == "other"
    assert normalize_route("") == "other"


class _ChunkedStream(httpx.AsyncByteStream):
    def __init__(self, chunks):
        self._chunks = chunks

    async def __aiter__(self):
        for chunk in self._chunks:
            yield chunk


class _HangStream(httpx.AsyncByteStream):
    async def __aiter__(self):
        yield b'data: {"choices":[{"delta":{"content":"partial"}}]}\n\n'
        await __import__("asyncio").sleep(60)
        yield b"data: [DONE]\n\n"


@respx.mock
async def test_cloud_stream_error_branches_record_exactly_one_error():
    from app.llm_client import ChunkInput, LlmClient

    chunks = [ChunkInput(citation_id=1, filename="a.md", text="ctx")]
    cases = []

    def _sse(*lines):
        async def _collect(_client):
            events = []
            async for event in _client.generate_stream("q?", chunks):
                events.append(event)
            return events
        return _collect

    # Each case: (response factory, expected final event kind)
    cases.append(("http500", httpx.Response(500, json={"error": {"message": "boom"}}), "error"))
    cases.append(("malformed", httpx.Response(200, stream=_ChunkedStream([b"data: not-json\n\n"])), "error"))
    cases.append(("eof", httpx.Response(200, stream=_ChunkedStream(
        [b'data: {"choices":[{"delta":{"content":"hi"}}]}\n\n'])), "error"))
    for name, response, expected_kind in cases:
        client = TestClient(create_app(_settings()))
        before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                   operation="generate_stream", outcome="error")
        before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                  operation="generate_stream", outcome="success")
        respx.post(CHAT_URL).mock(return_value=response)
        llm = LlmClient(_settings())
        events = await _sse()(llm)
        assert events[-1].kind == expected_kind, name
        after = _scrape(client)
        assert _metric_value(after, "rag_upstream_requests_total",
                             operation="generate_stream", outcome="error") == before_err + 1, name
        assert _metric_value(after, "rag_upstream_requests_total",
                             operation="generate_stream", outcome="success") == before_ok, name

    # Transport error branch.
    client = TestClient(create_app(_settings()))
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate_stream", outcome="error")
    before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate_stream", outcome="success")
    respx.post(CHAT_URL).mock(side_effect=httpx.ReadTimeout("timed out"))
    llm = LlmClient(_settings())
    events = await _sse()(llm)
    assert events[-1].kind == "error"
    assert events[-1].status == 503
    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="error") == before_err + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="success") == before_ok


@respx.mock
async def test_cloud_stream_early_close_records_neither_success_nor_error():
    import asyncio

    from app.llm_client import ChunkInput, LlmClient

    respx.post(CHAT_URL).mock(return_value=httpx.Response(
        200, stream=_HangStream(), headers={"content-type": "text/event-stream"}))
    client = TestClient(create_app(_settings()))
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate_stream", outcome="error")
    before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate_stream", outcome="success")
    before_stream = _metric_value(_scrape(client), "rag_stream_requests_total")

    llm = LlmClient(_settings())
    chunks = [ChunkInput(citation_id=1, filename="a.md", text="ctx")]
    gen = llm.generate_stream("q?", chunks)
    first = await asyncio.wait_for(gen.__anext__(), timeout=5)
    assert first.kind == "delta"
    await gen.aclose()

    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="error") == before_err
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="success") == before_ok
    assert _metric_value(after, "rag_stream_requests_total") == before_stream


@respx.mock
async def test_cloud_stream_cancellation_records_neither_success_nor_error():
    import asyncio

    from app.llm_client import ChunkInput, LlmClient

    respx.post(CHAT_URL).mock(return_value=httpx.Response(
        200, stream=_HangStream(), headers={"content-type": "text/event-stream"}))
    client = TestClient(create_app(_settings()))
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate_stream", outcome="error")
    before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate_stream", outcome="success")
    before_stream = _metric_value(_scrape(client), "rag_stream_requests_total")

    llm = LlmClient(_settings())
    chunks = [ChunkInput(citation_id=1, filename="a.md", text="ctx")]
    received = []

    async def consume():
        async for event in llm.generate_stream("q?", chunks):
            received.append(event)

    task = asyncio.create_task(consume())
    for _ in range(100):
        if received:
            break
        await asyncio.sleep(0.02)
    assert received and received[0].kind == "delta"
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="error") == before_err
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="success") == before_ok
    assert _metric_value(after, "rag_stream_requests_total") == before_stream


@respx.mock
async def test_cloud_stream_error_event_then_close_records_exactly_one_error():
    from app.llm_client import ChunkInput, LlmClient

    chunks = [ChunkInput(citation_id=1, filename="a.md", text="ctx")]
    cases = [
        ("http500", httpx.Response(500, json={"error": {"message": "boom"}})),
        ("malformed", httpx.Response(200, stream=_ChunkedStream([b"data: not-json\n\n"]))),
    ]
    for name, response in cases:
        client = TestClient(create_app(_settings()))
        before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                   operation="generate_stream", outcome="error")
        before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                                  operation="generate_stream", outcome="success")
        respx.post(CHAT_URL).mock(return_value=response)
        llm = LlmClient(_settings())
        gen = llm.generate_stream("q?", chunks)
        first = await gen.__anext__()
        assert first.kind == "error", name
        await gen.aclose()
        after = _scrape(client)
        assert _metric_value(after, "rag_upstream_requests_total",
                             operation="generate_stream", outcome="error") == before_err + 1, name
        assert _metric_value(after, "rag_upstream_requests_total",
                             operation="generate_stream", outcome="success") == before_ok, name


@respx.mock
async def test_cloud_stream_error_event_then_cancel_records_exactly_one_error():
    import asyncio

    from app.llm_client import ChunkInput, LlmClient

    respx.post(CHAT_URL).mock(return_value=httpx.Response(
        500, json={"error": {"message": "boom"}}))
    client = TestClient(create_app(_settings()))
    before_err = _metric_value(_scrape(client), "rag_upstream_requests_total",
                               operation="generate_stream", outcome="error")
    before_ok = _metric_value(_scrape(client), "rag_upstream_requests_total",
                              operation="generate_stream", outcome="success")

    llm = LlmClient(_settings())
    chunks = [ChunkInput(citation_id=1, filename="a.md", text="ctx")]
    received = []
    release = asyncio.Event()
    gen = llm.generate_stream("q?", chunks)

    async def consume():
        async for event in gen:
            received.append(event)
            # Pause without resuming the generator: it stays suspended at
            # the error yield until cancelled/closed below.
            await release.wait()

    task = asyncio.create_task(consume())
    for _ in range(100):
        if received:
            break
        await asyncio.sleep(0.02)
    assert received and received[0].kind == "error"
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    await gen.aclose()

    after = _scrape(client)
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="error") == before_err + 1
    assert _metric_value(after, "rag_upstream_requests_total",
                         operation="generate_stream", outcome="success") == before_ok


def test_no_secrets_in_metrics_after_secret_operation():
    client = TestClient(create_app(_settings()))
    client.get("/health")
    body = _scrape(client)
    assert SECRET not in body
    assert "Bearer" not in body
