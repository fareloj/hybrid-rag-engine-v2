import json

import httpx
import pytest
import respx

from app.config import Settings
from app.llm_client import (
    ChunkInput,
    LlmClient,
    MissingApiKeyError,
    UpstreamApiError,
)


def _settings(api_key: str = "sk-test-secret-999", **overrides) -> Settings:
    values = dict(
        llm_api_key=api_key,
        embedding_api_key=api_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        embed_batch_size=2,
    )
    values.update(overrides)
    return Settings(**values)


@respx.mock
async def test_provider_calls_use_distinct_llm_and_embedding_timeouts():
    timeouts = {}
    embed_route = respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=lambda request: (
            timeouts.__setitem__("embed", request.extensions["timeout"]["read"])
            or httpx.Response(
                200,
                json={"model": "gemini-embedding-2", "data": [{"index": 0, "embedding": [1.0, 0.0]}]},
            )
        )
    )
    ollama_route = respx.post("https://ollama.example.test/api/embed").mock(
        side_effect=lambda request: (
            timeouts.__setitem__("ollama", request.extensions["timeout"]["read"])
            or httpx.Response(
                200,
                json={"model": "qwen3-embedding:0.6b", "embeddings": [[1.0, 0.0]]},
            )
        )
    )
    def chat_handler(request):
        timeouts["chat"] = request.extensions["timeout"]["read"]
        body = json.loads(request.content)
        if body.get("stream"):
            content = (
                'data: {"model":"deepseek-v4.1-flash","choices":[{"delta":{"content":"Answer"}}]}\n\n'
                "data: [DONE]\n\n"
            )
            return httpx.Response(200, content=content.encode("utf-8"), headers={"content-type": "text/event-stream"})
        return httpx.Response(
            200,
            json={"model": "deepseek-v4.1-flash", "choices": [{"message": {"content": "Answer [1]."}}]},
        )

    chat_route = respx.post("https://api.example.test/v1/chat/completions").mock(side_effect=chat_handler)

    settings = _settings(
        llm_timeout_seconds=11,
        embedding_timeout_seconds=22,
        timeout_seconds=60,
    )
    client = LlmClient(settings)
    await client.embed(["hello"])
    generated = await client.generate(
        "Question?",
        [ChunkInput(citation_id=1, filename="doc.md", text="Context.")],
    )
    assert generated.answer == "Answer [1]."
    await client.describe_image("dog.jpg", b"\xff\xd8\xfffakejpeg", "image/jpeg")

    ollama_client = LlmClient(
        _settings(
            llm_timeout_seconds=11,
            embedding_timeout_seconds=22,
            timeout_seconds=60,
            embedding_provider="ollama",
            llm_provider="cloud",
            ollama_base_url="https://ollama.example.test",
        )
    )
    await ollama_client.embed(["hello"])

    stream_client = LlmClient(
        _settings(
            llm_timeout_seconds=11,
            embedding_timeout_seconds=22,
            timeout_seconds=60,
        )
    )
    events = [
        event
        async for event in stream_client.generate_stream(
            "Question?",
            [ChunkInput(citation_id=1, filename="doc.md", text="Context.")],
        )
    ]

    assert embed_route.call_count == 1
    assert ollama_route.call_count == 1
    assert chat_route.call_count == 3  # generate + describe_image + stream
    assert timeouts["embed"] == 22.0
    assert timeouts["ollama"] == 22.0
    assert timeouts["chat"] == 11.0
    assert events[-1].kind == "done"


@respx.mock
async def test_embed_batches_and_preserves_order():
    route = respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=[
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [
                        {"index": 1, "embedding": [0.2, 0.8]},
                        {"index": 0, "embedding": [1.0, 0.0]},
                    ],
                },
            ),
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [
                        {"index": 0, "embedding": [0.0, 1.0]},
                    ],
                },
            ),
        ]
    )
    client = LlmClient(_settings())
    result = await client.embed(["first", "second", "third"])

    assert route.call_count == 2
    assert result.model == "gemini-embedding-2"
    assert result.dim == 2
    assert result.vectors == [[1.0, 0.0], [0.2, 0.8], [0.0, 1.0]]
    assert result.usage is None


@respx.mock
async def test_embed_sums_valid_usage_across_batches():
    respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=[
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [
                        {"index": 0, "embedding": [1.0, 0.0]},
                        {"index": 1, "embedding": [0.0, 1.0]},
                    ],
                    "usage": {"prompt_tokens": 4, "total_tokens": 4},
                },
            ),
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [{"index": 0, "embedding": [0.5, 0.5]}],
                    "usage": {"prompt_tokens": 2, "total_tokens": 2},
                },
            ),
        ]
    )
    client = LlmClient(_settings(embed_batch_size=2))
    result = await client.embed(["first", "second", "third"])
    assert result.vectors == [[1.0, 0.0], [0.0, 1.0], [0.5, 0.5]]
    assert result.usage == {"prompt_tokens": 6, "total_tokens": 6}


@respx.mock
async def test_embed_ignores_malformed_usage_per_batch_and_keeps_embedding():
    respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=[
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [{"index": 0, "embedding": [1.0, 0.0]}],
                    "usage": {"prompt_tokens": 3, "total_tokens": 3},
                },
            ),
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [{"index": 0, "embedding": [0.0, 1.0]}],
                    "usage": {"prompt_tokens": True, "total_tokens": 5},
                },
            ),
        ]
    )
    client = LlmClient(_settings(embed_batch_size=1))
    result = await client.embed(["first", "second"])
    assert result.vectors == [[1.0, 0.0], [0.0, 1.0]]
    assert result.usage == {"prompt_tokens": 3, "total_tokens": 3}


@respx.mock
async def test_embed_all_malformed_or_missing_usage_yields_none():
    cases = [
        {"prompt_tokens": -1, "total_tokens": 2},
        {"prompt_tokens": 2, "total_tokens": 3.5},
        {"prompt_tokens": 2, "total_tokens": False},
        {"prompt_tokens": "2", "total_tokens": 2},
        {"prompt_tokens": 2},
        "not-an-object",
        None,
    ]
    for usage in cases:
        body = {
            "model": "gemini-embedding-2",
            "data": [{"index": 0, "embedding": [0.25, 0.75]}],
        }
        if usage is not None:
            body["usage"] = usage
        respx.post("https://api.example.test/v1/embeddings").mock(
            return_value=httpx.Response(200, json=body)
        )
        client = LlmClient(_settings(api_key="sk-usage-test-secret"))
        result = await client.embed(["hello"])
        assert result.vectors == [[0.25, 0.75]]
        assert result.usage is None, usage


@respx.mock
async def test_embed_empty_texts_has_no_usage():
    route = respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=AssertionError("network call")
    )
    client = LlmClient(_settings())
    result = await client.embed([])
    assert result.vectors == []
    assert result.usage is None
    assert not route.called


@respx.mock
async def test_generate_sends_grounded_prompt_with_citations():
    captured = {}

    def _handler(request: httpx.Request) -> httpx.Response:
        captured["json"] = request.read().decode("utf-8")
        captured["session"] = request.headers.get("x-opencode-session")
        return httpx.Response(
            200,
            json={
                "model": "deepseek-v4.1-flash",
                "choices": [{"message": {"content": "Rust powers the vector engine [1]."}}],
                "usage": {"prompt_tokens": 50, "completion_tokens": 12, "total_tokens": 62},
            },
        )

    respx.post("https://api.example.test/v1/chat/completions").mock(side_effect=_handler)
    client = LlmClient(_settings())
    res = await client.generate(
        question="Which language powers the engine?",
        chunks=[
            ChunkInput(citation_id=1, filename="arch.md", text="Rust provides vector search and BM25."),
        ],
    )

    assert res.answer == "Rust powers the vector engine [1]."
    assert res.model == "deepseek-v4.1-flash"
    assert "[1]" in captured["json"]
    assert "arch.md" in captured["json"]
    assert captured["session"] and captured["session"].startswith("ragv2-")


@respx.mock
async def test_upstream_402_propagates_sanitized_error():
    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(
            402,
            json={"error": {"message": "Your balance is empty for sk-test-secret-999"}},
        )
    )
    client = LlmClient(_settings("sk-test-secret-999"))
    with pytest.raises(UpstreamApiError) as exc_info:
        await client.embed(["hello"])

    assert exc_info.value.status_code == 402
    assert "balance is empty" in exc_info.value.message
    assert "sk-test-secret-999" not in exc_info.value.message


async def test_missing_api_key_raises_503_error():
    client = LlmClient(_settings(api_key=""))
    with pytest.raises(MissingApiKeyError):
        await client.embed(["hello"])


@respx.mock
async def test_describe_image_sends_multimodal_data_uri():
    captured = {}

    def _handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = request.read().decode("utf-8")
        return httpx.Response(
            200,
            json={
                "model": "deepseek-v4.1-flash",
                "choices": [
                    {"message": {"content": "Photo of a white dog with the text 'do not bark'."}}
                ],
            },
        )

    respx.post("https://api.example.test/v1/chat/completions").mock(side_effect=_handler)
    client = LlmClient(_settings())
    description = await client.describe_image("dog.jpg", b"\xff\xd8\xfffakejpeg", "image/jpeg")

    assert "white dog" in description
    assert "data:image/jpeg;base64," in captured["body"]
    assert '"type": "image_url"' in captured["body"] or '"type":"image_url"' in captured["body"]
