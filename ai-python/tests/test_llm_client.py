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


def _settings(api_key: str = "sk-test-secret-999") -> Settings:
    return Settings(
        llm_api_key=api_key,
        embedding_api_key=api_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        embed_batch_size=2,
    )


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
