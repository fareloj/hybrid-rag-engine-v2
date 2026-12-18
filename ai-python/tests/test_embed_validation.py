import json

import httpx
import pytest
import respx

from app.config import Settings
from app.llm_client import LlmClient, UpstreamApiError

URL = "https://api.example.test/v1/embeddings"


def _settings() -> Settings:
    return Settings(
        llm_api_key="sk-api-test-key",
        embedding_api_key="sk-api-test-key",
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url=URL,
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )


@respx.mock
async def test_embed_accepts_mixed_json_numbers_and_coerces_to_float():
    respx.post(URL).mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "gemini-embedding-2",
                "data": [{"index": 0, "embedding": [1, 2.5, -3]}],
            },
        )
    )
    result = await LlmClient(_settings()).embed(["hello"])
    assert result.vectors == [[1.0, 2.5, -3.0]]
    assert all(isinstance(v, float) for v in result.vectors[0])
    assert result.dim == 3


@respx.mock
async def test_embed_rejects_bool_and_string_as_non_numeric():
    respx.post(URL).mock(
        side_effect=[
            httpx.Response(200, json={"model": "m", "data": [{"index": 0, "embedding": [1, True, 2]}]}),
            httpx.Response(200, json={"model": "m", "data": [{"index": 0, "embedding": [1, "2"]}]}),
        ]
    )
    client = LlmClient(_settings())
    for _ in range(2):
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["hello"])
        assert exc_info.value.status_code == 502
        assert "non-numeric embedding value" in exc_info.value.message


@respx.mock
async def test_embed_rejects_overflowing_integer_as_invalid_value():
    huge = "9" * 400
    raw = (
        '{"model":"gemini-embedding-2","data":[{"index":0,"embedding":[1, '
        + huge
        + "]}]}"
    ).encode("utf-8")
    respx.post(URL).mock(
        return_value=httpx.Response(200, content=raw, headers={"content-type": "application/json"})
    )
    with pytest.raises(UpstreamApiError) as exc_info:
        await LlmClient(_settings()).embed(["hello"])
    assert exc_info.value.status_code == 502
    assert "invalid embedding value" in exc_info.value.message


@respx.mock
async def test_embed_rejects_non_finite_json_numbers():
    respx.post(URL).mock(
        side_effect=[
            httpx.Response(
                200,
                content=b'{"model":"m","data":[{"index":0,"embedding":[NaN, 1.0]}]}',
                headers={"content-type": "application/json"},
            ),
            httpx.Response(
                200,
                content=b'{"model":"m","data":[{"index":0,"embedding":[Infinity]}]}',
                headers={"content-type": "application/json"},
            ),
        ]
    )
    client = LlmClient(_settings())
    for _ in range(2):
        with pytest.raises(UpstreamApiError) as exc_info:
            await client.embed(["hello"])
        assert exc_info.value.status_code == 502
        assert "non-finite embedding value" in exc_info.value.message


@respx.mock
async def test_embed_validation_error_precedence_is_preserved():
    huge = "9" * 400
    non_numeric_then_huge = (
        '{"model":"m","data":[{"index":0,"embedding":["x", ' + huge + "]}]}"
    ).encode("utf-8")
    huge_then_non_finite = (
        '{"model":"m","data":[{"index":0,"embedding":[NaN, ' + huge + "]}]}"
    ).encode("utf-8")
    respx.post(URL).mock(
        side_effect=[
            httpx.Response(200, content=non_numeric_then_huge, headers={"content-type": "application/json"}),
            httpx.Response(200, content=huge_then_non_finite, headers={"content-type": "application/json"}),
        ]
    )
    client = LlmClient(_settings())

    with pytest.raises(UpstreamApiError) as first:
        await client.embed(["hello"])
    assert "non-numeric embedding value" in first.value.message

    with pytest.raises(UpstreamApiError) as second:
        await client.embed(["hello"])
    assert "invalid embedding value" in second.value.message
