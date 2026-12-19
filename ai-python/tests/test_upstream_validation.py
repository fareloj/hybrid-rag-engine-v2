import httpx
import pytest
import respx
from fastapi.testclient import TestClient

from app.config import Settings
from app.llm_client import LlmClient, UpstreamApiError
from app.main import create_app


def _settings(api_key: str = "sk-api-test-key") -> Settings:
    return Settings(
        llm_api_key=api_key,
        embedding_api_key=api_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )


def _client() -> TestClient:
    return TestClient(create_app(_settings()), raise_server_exceptions=False)


@respx.mock
def test_unexpected_upstream_json_returns_502_not_500():
    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(200, json=["unexpected"])
    )
    respx.post("https://api.example.test/v1/chat/completions").mock(
        return_value=httpx.Response(200, json={"choices": "unexpected"})
    )
    client = _client()

    embed_resp = client.post("/embed", json={"texts": ["hi"]})
    assert embed_resp.status_code == 502

    generate_resp = client.post(
        "/generate",
        json={
            "question": "What is the summary?",
            "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Summary."}],
        },
    )
    assert generate_resp.status_code == 502

    image_resp = client.post(
        "/parse",
        files={"file": ("pic.jpg", b"\xff\xd8\xff\xe0dummy", "image/jpeg")},
    )
    assert image_resp.status_code == 502


@respx.mock
def test_embed_rejects_ragged_or_empty_vectors():
    respx.post("https://api.example.test/v1/embeddings").mock(
        side_effect=[
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [
                        {"index": 0, "embedding": [0.1, 0.2]},
                        {"index": 1, "embedding": [0.3]},
                    ],
                },
            ),
            httpx.Response(
                200,
                json={
                    "model": "gemini-embedding-2",
                    "data": [{"index": 0, "embedding": []}],
                },
            ),
        ]
    )
    client = _client()

    ragged = client.post("/embed", json={"texts": ["a", "b"]})
    assert ragged.status_code == 502

    empty = client.post("/embed", json={"texts": ["a"]})
    assert empty.status_code == 502


@respx.mock
def test_generate_rejects_empty_answer_and_malformed_usage():
    respx.post("https://api.example.test/v1/chat/completions").mock(
        side_effect=[
            httpx.Response(200, json={"choices": [{"message": {"content": "   "}}]}),
            httpx.Response(
                200,
                json={"choices": [{"message": {"content": "ok"}}], "usage": "bogus"},
            ),
        ]
    )
    client = _client()
    payload = {
        "question": "Question?",
        "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Passage."}],
    }

    empty_answer = client.post("/generate", json=payload)
    assert empty_answer.status_code == 502

    bad_usage = client.post("/generate", json=payload)
    assert bad_usage.status_code == 502


@respx.mock
async def test_embed_rejects_non_finite_values():
    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(
            200,
            content=b'{"model":"gemini-embedding-2","data":[{"index":0,"embedding":[NaN]}]}',
            headers={"content-type": "application/json"},
        )
    )
    client = LlmClient(_settings())
    with pytest.raises(UpstreamApiError) as exc_info:
        await client.embed(["hello"])
    assert exc_info.value.status_code == 502
