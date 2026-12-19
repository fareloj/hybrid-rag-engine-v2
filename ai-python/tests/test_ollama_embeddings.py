import json

import httpx
import pytest
import respx

from app.config import Settings
from app.demo_mode import DEMO_EMBEDDING_DIM, DEMO_EMBEDDING_MODEL
from app.llm_client import (
    ChunkInput,
    DemoModeUnsupportedError,
    LlmClient,
    MissingApiKeyError,
    UpstreamApiError,
)

OLLAMA_URL = "http://ollama.test:11434"
EMBED_URL = f"{OLLAMA_URL}/api/embed"
OLLAMA_MODEL = "qwen3-embedding:0.6b"
EMBEDDING_URL = "https://api.example.test/v1/embeddings"
CHAT_URL = "https://api.example.test/v1/chat/completions"


def _settings(**overrides) -> Settings:
    values = {
        "llm_api_key": "",
        "embedding_api_key": "",
        "chat_url": CHAT_URL,
        "embedding_url": EMBEDDING_URL,
        "text_model": "deepseek-v4.1-flash",
        "embedding_model": "gemini-embedding-2",
        "ai_mode": "auto",
        "embedding_provider": "ollama",
        "llm_provider": "demo",
        "ollama_base_url": OLLAMA_URL,
        "ollama_embedding_model": OLLAMA_MODEL,
        "embed_batch_size": 32,
    }
    values.update(overrides)
    return Settings(**values)


@respx.mock
async def test_local_embedding_calls_ollama_api_and_returns_vectors():
    captured = []

    def _handler(request: httpx.Request) -> httpx.Response:
        captured.append(request)
        return httpx.Response(
            200,
            json={
                "model": OLLAMA_MODEL,
                "embeddings": [[0.1, 0.2], [0.3, 0.4]],
            },
        )

    route = respx.post(EMBED_URL).mock(side_effect=_handler)
    client = LlmClient(_settings())
    try:
        assert client._client is None
        result = await client.embed(["a", "b"])
        assert isinstance(client._client, httpx.AsyncClient)
        pooled = client._client
        result_again = await client.embed(["a", "b"])
        assert client._client is pooled
    finally:
        await client.aclose()

    assert result_again.vectors == [[0.1, 0.2], [0.3, 0.4]]
    assert result.vectors == [[0.1, 0.2], [0.3, 0.4]]
    assert result.model == OLLAMA_MODEL
    assert result.dim == 2
    assert route.call_count == 2
    assert len(respx.calls) == 2
    assert len(captured) == 2
    request = captured[0]
    assert request.method == "POST"
    assert str(request.url) == EMBED_URL
    assert "authorization" not in request.headers
    assert json.loads(request.read().decode("utf-8")) == {
        "model": OLLAMA_MODEL,
        "input": ["a", "b"],
    }


@respx.mock
async def test_ollama_embedding_batches_preserve_order():
    payloads = []

    def _handler(request: httpx.Request) -> httpx.Response:
        payloads.append(json.loads(request.read().decode("utf-8")))
        if len(payloads) == 1:
            return httpx.Response(200, json={"embeddings": [[0.1, 0.2], [0.3, 0.4]]})
        return httpx.Response(200, json={"embeddings": [[0.5, 0.6]]})

    route = respx.post(EMBED_URL).mock(side_effect=_handler)
    client = LlmClient(_settings(embed_batch_size=2))
    try:
        result = await client.embed(["t0", "t1", "t2"])
    finally:
        await client.aclose()

    assert route.call_count == 2
    assert payloads == [
        {"model": OLLAMA_MODEL, "input": ["t0", "t1"]},
        {"model": OLLAMA_MODEL, "input": ["t2"]},
    ]
    assert result.vectors == [[0.1, 0.2], [0.3, 0.4], [0.5, 0.6]]
    assert result.model == OLLAMA_MODEL
    assert result.dim == 2


@respx.mock
async def test_local_embedding_empty_texts_makes_no_http_call():
    respx.post(EMBED_URL).mock(side_effect=AssertionError("network call"))
    client = LlmClient(_settings())
    try:
        result = await client.embed([])
    finally:
        await client.aclose()

    assert result.vectors == []
    assert result.usage is None
    assert result.model == OLLAMA_MODEL
    assert result.dim == 0
    assert len(respx.calls) == 0
    assert client._client is None


@respx.mock
async def test_ollama_embedding_sums_prompt_eval_count_across_batches():
    respx.post(EMBED_URL).mock(
        side_effect=[
            httpx.Response(
                200,
                json={
                    "model": OLLAMA_MODEL,
                    "embeddings": [[0.1, 0.2], [0.3, 0.4]],
                    "prompt_eval_count": 5,
                },
            ),
            httpx.Response(
                200,
                json={
                    "model": OLLAMA_MODEL,
                    "embeddings": [[0.5, 0.6]],
                    "prompt_eval_count": 2,
                },
            ),
        ]
    )
    client = LlmClient(_settings(embed_batch_size=2))
    try:
        result = await client.embed(["t0", "t1", "t2"])
    finally:
        await client.aclose()
    assert result.vectors == [[0.1, 0.2], [0.3, 0.4], [0.5, 0.6]]
    assert result.usage == {"prompt_tokens": 7, "total_tokens": 7}


@respx.mock
async def test_ollama_embedding_ignores_malformed_prompt_eval_count():
    for bad in (True, False, -1, 2.5, "4", None):
        payload = {"model": OLLAMA_MODEL, "embeddings": [[0.1, 0.2]]}
        if bad is not None:
            payload["prompt_eval_count"] = bad
        respx.post(EMBED_URL).mock(return_value=httpx.Response(200, json=payload))
        client = LlmClient(_settings())
        try:
            result = await client.embed(["hello"])
        finally:
            await client.aclose()
        assert result.vectors == [[0.1, 0.2]]
        assert result.usage is None, bad


@respx.mock
async def test_ollama_embedding_valid_batch_usage_kept_when_other_batch_malformed():
    respx.post(EMBED_URL).mock(
        side_effect=[
            httpx.Response(
                200,
                json={"model": OLLAMA_MODEL, "embeddings": [[0.1, 0.2]], "prompt_eval_count": 4},
            ),
            httpx.Response(
                200,
                json={"model": OLLAMA_MODEL, "embeddings": [[0.3, 0.4]], "prompt_eval_count": -3},
            ),
        ]
    )
    client = LlmClient(_settings(embed_batch_size=1))
    try:
        result = await client.embed(["t0", "t1"])
    finally:
        await client.aclose()
    assert result.vectors == [[0.1, 0.2], [0.3, 0.4]]
    assert result.usage == {"prompt_tokens": 4, "total_tokens": 4}


@respx.mock
async def test_local_embedding_with_demo_generation_never_calls_cloud():
    embed_route = respx.post(EMBED_URL).mock(
        return_value=httpx.Response(
            200,
            json={"model": OLLAMA_MODEL, "embeddings": [[0.1, 0.2]]},
        )
    )
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("chat URL called"))
    cloud_embed_route = respx.post(EMBEDDING_URL).mock(
        side_effect=AssertionError("cloud embedding URL called")
    )
    client = LlmClient(_settings())
    try:
        embed_result = await client.embed(["hello"])
        generated = await client.generate(
            "Which language performs vector search?",
            [
                ChunkInput(
                    citation_id=1,
                    filename="arch.md",
                    text="Rust performs vector search and BM25.",
                )
            ],
        )
        with pytest.raises(DemoModeUnsupportedError) as exc_info:
            await client.describe_image("photo.jpg", b"\xff\xd8dummy", "image/jpeg")
    finally:
        await client.aclose()

    assert embed_result.vectors == [[0.1, 0.2]]
    assert embed_result.model == OLLAMA_MODEL
    assert embed_result.dim == 2
    assert embed_route.call_count == 1
    assert not chat_route.called
    assert not cloud_embed_route.called
    assert generated.answer.startswith("[DEMO extractive, no LLM] ")
    assert "[1]" in generated.answer
    assert generated.model == "demo-extractive"
    assert exc_info.value.status_code == 501
    assert len(respx.calls) == 1


@respx.mock
async def test_local_embedding_with_cloud_generation_uses_both_backends():
    embed_requests = []
    chat_requests = []

    def _embed_handler(request: httpx.Request) -> httpx.Response:
        embed_requests.append(request)
        return httpx.Response(
            200,
            json={"model": OLLAMA_MODEL, "embeddings": [[0.25, 0.75]]},
        )

    def _chat_handler(request: httpx.Request) -> httpx.Response:
        chat_requests.append(request)
        return httpx.Response(
            200,
            json={
                "model": "gpt-4o-mini",
                "choices": [{"message": {"content": "Cloud answer [1]."}}],
                "usage": {"total_tokens": 5},
            },
        )

    embed_route = respx.post(EMBED_URL).mock(side_effect=_embed_handler)
    chat_route = respx.post(CHAT_URL).mock(side_effect=_chat_handler)
    client = LlmClient(_settings(llm_provider="cloud", llm_api_key="sk-secret"))
    try:
        embed_result = await client.embed(["hello"])
        generated = await client.generate(
            "Question?",
            [ChunkInput(citation_id=1, filename="doc.md", text="Content.")],
        )
    finally:
        await client.aclose()

    assert embed_result.vectors == [[0.25, 0.75]]
    assert embed_result.model == OLLAMA_MODEL
    assert embed_result.dim == 2
    assert embed_route.call_count == 1
    assert chat_route.call_count == 1
    assert "authorization" not in embed_requests[0].headers
    assert chat_requests[0].headers.get("authorization") == "Bearer sk-secret"
    assert generated.answer == "Cloud answer [1]."
    assert generated.model == "gpt-4o-mini"
    assert len(respx.calls) == 2


@respx.mock
async def test_ollama_embedding_404_model_missing_is_sanitized():
    respx.post(EMBED_URL).mock(
        return_value=httpx.Response(
            404,
            json={"error": f"model '{OLLAMA_MODEL}' not found, try pulling it first"},
        )
    )
    client = LlmClient(_settings(embedding_api_key="sk-secret-embed"))
    try:
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["hello"])
    finally:
        await client.aclose()

    error = exc_info.value
    assert error.status_code == 404
    assert OLLAMA_MODEL in error.message
    assert f"ollama pull {OLLAMA_MODEL}" in error.message
    assert "http://" not in error.message
    assert "ollama.test" not in error.message
    assert "sk-secret-embed" not in error.message


@respx.mock
async def test_ollama_read_timeout_returns_503():
    respx.post(EMBED_URL).mock(side_effect=httpx.ReadTimeout("timed out"))
    client = LlmClient(_settings(embedding_api_key="sk-timeout-secret"))
    try:
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["hello"])
    finally:
        await client.aclose()

    error = exc_info.value
    assert error.status_code == 503
    assert error.message == "Ollama embedding service is unavailable."
    for forbidden in ("http://", "ollama.test", "sk-timeout-secret", "timed out"):
        assert forbidden not in error.message


@respx.mock
async def test_ollama_embedding_http_and_transport_errors_are_sanitized():
    respx.post(EMBED_URL).mock(
        side_effect=[
            httpx.Response(
                500,
                json={"error": "internal http://ollama.test:11434 stack sk-secret"},
            ),
            httpx.ConnectError("boom http://ollama.test:11434 sk-secret"),
        ]
    )
    client = LlmClient(_settings(embedding_api_key="sk-secret"))
    try:
        with pytest.raises(UpstreamApiError) as server_error:
            await client.embed(["hello"])
        with pytest.raises(UpstreamApiError) as transport_error:
            await client.embed(["hello"])
    finally:
        await client.aclose()

    assert server_error.value.status_code == 502
    assert "HTTP 500" in server_error.value.message
    assert transport_error.value.status_code == 503
    assert "unavailable" in transport_error.value.message.lower()
    for forbidden in ("http://", "ollama.test", "sk-secret", "stack", "boom"):
        assert forbidden not in server_error.value.message
        assert forbidden not in transport_error.value.message


@pytest.mark.parametrize(
    "response",
    [
        pytest.param(
            httpx.Response(
                200,
                content=b"not json",
                headers={"content-type": "application/json"},
            ),
            id="invalid-json",
        ),
        pytest.param(httpx.Response(200, json=["unexpected"]), id="non-object"),
        pytest.param(httpx.Response(200, json={"model": OLLAMA_MODEL}), id="missing-embeddings"),
        pytest.param(
            httpx.Response(200, json={"model": 123, "embeddings": [[0.1, 0.2]]}),
            id="non-string-model",
        ),
        pytest.param(
            httpx.Response(200, json={"model": OLLAMA_MODEL, "embeddings": "nope"}),
            id="non-list-embeddings",
        ),
    ],
)
@respx.mock
async def test_ollama_embedding_malformed_responses_return_502(response):
    respx.post(EMBED_URL).mock(return_value=response)
    client = LlmClient(_settings())
    try:
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["hello"])
    finally:
        await client.aclose()

    assert exc_info.value.status_code == 502
    assert "ollama.test" not in exc_info.value.message


@pytest.mark.parametrize(
    "response",
    [
        pytest.param(
            httpx.Response(200, json={"embeddings": [[0.1, 0.2]]}),
            id="count-mismatch",
        ),
        pytest.param(
            httpx.Response(200, json={"embeddings": []}),
            id="empty-embeddings-list",
        ),
        pytest.param(
            httpx.Response(200, json={"embeddings": [[0.1, 0.2], []]}),
            id="empty-vector",
        ),
        pytest.param(
            httpx.Response(200, json={"embeddings": [[0.1, 0.2], [0.3]]}),
            id="ragged-dimensions-within-batch",
        ),
        pytest.param(
            httpx.Response(200, json={"embeddings": [["0.1", 0.2], [0.3, 0.4]]}),
            id="string-value",
        ),
        pytest.param(
            httpx.Response(200, json={"embeddings": [[0.1, True], [0.3, 0.4]]}),
            id="bool-value",
        ),
        pytest.param(
            httpx.Response(
                200,
                content=b'{"embeddings":[[NaN, 0.2],[0.3, 0.4]]}',
                headers={"content-type": "application/json"},
            ),
            id="nan-value",
        ),
        pytest.param(
            httpx.Response(
                200,
                content=b'{"embeddings":[[Infinity, 0.2],[0.3, 0.4]]}',
                headers={"content-type": "application/json"},
            ),
            id="infinity-value",
        ),
    ],
)
@respx.mock
async def test_ollama_embedding_rejects_invalid_vectors(response):
    respx.post(EMBED_URL).mock(return_value=response)
    client = LlmClient(_settings(embed_batch_size=2))
    try:
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["a", "b"])
    finally:
        await client.aclose()

    assert exc_info.value.status_code == 502
    assert "ollama.test" not in exc_info.value.message


@respx.mock
async def test_ollama_embedding_rejects_ragged_dimensions_across_batches():
    respx.post(EMBED_URL).mock(
        side_effect=[
            httpx.Response(200, json={"embeddings": [[0.1, 0.2]]}),
            httpx.Response(200, json={"embeddings": [[0.3]]}),
        ]
    )
    client = LlmClient(_settings(embed_batch_size=1))
    try:
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["a", "b"])
    finally:
        await client.aclose()

    assert exc_info.value.status_code == 502
    assert "dimension" in exc_info.value.message.lower()


@respx.mock
async def test_demo_and_cloud_paths_unchanged():
    ollama_route = respx.post(EMBED_URL).mock(side_effect=AssertionError("ollama call in demo"))
    embed_route = respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("cloud embed call"))
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("cloud chat call"))

    auto_demo = LlmClient(_settings(embedding_provider="auto", llm_provider="auto"))
    assert auto_demo._settings.embedding_mode == "demo"
    assert auto_demo._settings.generation_mode == "demo"
    embed_result = await auto_demo.embed(["hello"])
    generated = await auto_demo.generate(
        "Question?",
        [ChunkInput(citation_id=1, filename="doc.md", text="Content.")],
    )
    with pytest.raises(DemoModeUnsupportedError):
        await auto_demo.describe_image("photo.jpg", b"\xff\xd8dummy", "image/jpeg")
    assert embed_result.usage is None
    assert embed_result.model == DEMO_EMBEDDING_MODEL == "demo-embedding-384"
    assert embed_result.dim == DEMO_EMBEDDING_DIM == 384
    assert generated.answer.startswith("[DEMO extractive, no LLM] ")
    assert len(respx.calls) == 0
    assert auto_demo._client is None

    programmatic = LlmClient(
        Settings(
            llm_api_key="",
            embedding_api_key="",
            chat_url=CHAT_URL,
            embedding_url=EMBEDDING_URL,
            text_model="deepseek-v4.1-flash",
            embedding_model="gemini-embedding-2",
            embedding_provider="auto",
            llm_provider="auto",
        )
    )
    assert programmatic._settings.ai_mode == "external"
    assert programmatic._settings.embedding_mode == "cloud"
    assert programmatic._settings.generation_mode == "cloud"
    with pytest.raises(MissingApiKeyError):
        await programmatic.embed(["hello"])
    with pytest.raises(MissingApiKeyError):
        await programmatic.generate(
            "Question?",
            [ChunkInput(citation_id=1, filename="doc.md", text="Content.")],
        )
    with pytest.raises(MissingApiKeyError):
        await programmatic.describe_image("photo.jpg", b"\xff\xd8dummy", "image/jpeg")
    assert not ollama_route.called
    assert not embed_route.called
    assert not chat_route.called
    assert len(respx.calls) == 0
    assert programmatic._client is None
