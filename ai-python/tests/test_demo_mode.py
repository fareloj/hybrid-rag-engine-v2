import math

import httpx
import pytest
import respx
from fastapi.testclient import TestClient

from app.config import Settings, load_settings
from app.demo_mode import (
    DEMO_EMBEDDING_DIM,
    DEMO_EMBEDDING_MODEL,
    DEMO_TEXT_MODEL,
    demo_embed,
    demo_generate,
)
from app.llm_client import (
    ChunkInput,
    DemoModeUnsupportedError,
    LlmClient,
    MissingApiKeyError,
)
from app.main import create_app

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
    }
    values.update(overrides)
    return Settings(**values)


def _cosine(a: list[float], b: list[float]) -> float:
    return sum(x * y for x, y in zip(a, b, strict=True))


def _clear_mode_and_key_env(monkeypatch):
    for var in [
        "AI_MODE",
        "OPENCODE_GO_KEY",
        "LLM_API_KEY",
        "EMBEDDING_API_KEY",
    ]:
        monkeypatch.delenv(var, raising=False)


def test_load_settings_defaults_to_auto_and_effective_demo_without_keys(monkeypatch):
    _clear_mode_and_key_env(monkeypatch)

    settings = load_settings(load_dotenv_file=False)

    assert settings.ai_mode == "auto"
    assert settings.llm_api_key == ""
    assert settings.embedding_api_key == ""
    assert settings.effective_mode == "demo"


def test_load_settings_rejects_invalid_ai_mode(monkeypatch):
    _clear_mode_and_key_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "not-a-valid-mode")

    with pytest.raises(ValueError):
        load_settings(load_dotenv_file=False)


def test_load_settings_reads_explicit_ai_mode(monkeypatch):
    _clear_mode_and_key_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "demo")
    monkeypatch.setenv("LLM_API_KEY", "sk-dummy-key")

    settings = load_settings(load_dotenv_file=False)

    assert settings.ai_mode == "demo"
    assert settings.effective_mode == "demo"


def test_programmatic_settings_default_to_external():
    settings = Settings(
        llm_api_key="",
        embedding_api_key="",
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )

    assert settings.ai_mode == "external"
    assert settings.effective_mode == "external"


@pytest.mark.parametrize(
    ("ai_mode", "llm_key", "embedding_key", "expected"),
    [
        ("demo", "sk-llm", "sk-emb", "demo"),
        ("external", "", "", "external"),
        ("auto", "", "", "demo"),
        ("auto", "sk-llm", "", "external"),
        ("auto", "", "sk-emb", "external"),
        ("auto", "sk-llm", "sk-emb", "external"),
        ("auto", "   ", "", "demo"),
    ],
)
def test_effective_mode_matrix(ai_mode, llm_key, embedding_key, expected):
    settings = Settings(
        llm_api_key=llm_key,
        embedding_api_key=embedding_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
        ai_mode=ai_mode,
    )

    assert settings.effective_mode == expected


@respx.mock
def test_demo_embed_is_deterministic_384_finite_normalized_and_distinct():
    respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("network call in demo embed"))
    texts = ["Rust performs vector search", "Python parses documents"]

    first = demo_embed(texts)
    second = demo_embed(texts)

    assert first == second
    assert first[0] != first[1]
    assert DEMO_EMBEDDING_DIM == 384
    assert DEMO_EMBEDDING_MODEL == "demo-embedding-384"
    assert len(first) == 2
    for vector in first:
        assert len(vector) == 384
        assert all(math.isfinite(value) for value in vector)
        norm = math.sqrt(sum(value * value for value in vector))
        assert norm == pytest.approx(1.0, abs=1e-9)
    assert len(respx.calls) == 0


def test_demo_embed_shared_tokens_are_more_similar():
    base, related, unrelated = demo_embed(
        [
            "black cat sleeping on the sofa",
            "black cat eating food",
            "airplane takes off from the airport",
        ]
    )

    assert _cosine(base, related) > _cosine(base, unrelated)


def test_demo_embed_texts_without_tokens_remain_deterministic_and_normalized():
    texts = ["", "!!! --- ???"]

    first = demo_embed(texts)
    second = demo_embed(texts)

    assert first == second
    assert first[0] != first[1]
    for vector in first:
        assert len(vector) == 384
        assert all(math.isfinite(value) for value in vector)
        norm = math.sqrt(sum(value * value for value in vector))
        assert norm == pytest.approx(1.0, abs=1e-9)


def test_demo_generate_prefixes_extractive_answer_with_citations():
    answer = demo_generate(
        "Which language performs vector search?",
        [
            ChunkInput(citation_id=1, filename="arch.md", text="Rust performs vector search and BM25."),
            ChunkInput(citation_id=2, filename="py.md", text="Python parses documents."),
        ],
    )

    assert answer.startswith("[DEMO extractive, no LLM] ")
    assert "Rust performs vector search" in answer
    assert "[1]" in answer
    assert "[2]" in answer


@respx.mock
async def test_demo_llm_client_uses_demo_without_creating_http_client():
    embed_route = respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("network call"))
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = LlmClient(_settings(ai_mode="demo"))

    embed_result = await client.embed(["Rust vector search"])
    generate_result = await client.generate(
        "Which language performs vector search?",
        [ChunkInput(citation_id=1, filename="arch.md", text="Rust performs vector search and BM25.")],
    )

    assert embed_result.usage is None
    assert embed_result.model == DEMO_EMBEDDING_MODEL == "demo-embedding-384"
    assert embed_result.dim == 384
    assert len(embed_result.vectors) == 1
    assert len(embed_result.vectors[0]) == 384
    assert generate_result.answer.startswith("[DEMO extractive, no LLM] ")
    assert "[1]" in generate_result.answer
    assert "Rust" in generate_result.answer
    assert generate_result.model == DEMO_TEXT_MODEL == "demo-extractive"
    assert generate_result.usage is None
    assert not embed_route.called
    assert not chat_route.called
    assert len(respx.calls) == 0
    assert client._client is None


@respx.mock
async def test_demo_llm_client_describe_image_rejects_without_network():
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = LlmClient(_settings(ai_mode="demo"))

    with pytest.raises(DemoModeUnsupportedError) as exc_info:
        await client.describe_image("photo.jpg", b"\xff\xd8\xff\xe0dummy", "image/jpeg")

    assert exc_info.value.status_code == 501
    assert "demo" in str(exc_info.value).lower()
    assert not chat_route.called
    assert len(respx.calls) == 0
    assert client._client is None


@respx.mock
async def test_auto_mode_with_key_uses_external_llm_client():
    embed_route = respx.post(EMBEDDING_URL).mock(
        return_value=httpx.Response(
            200,
            json={"model": "upstream-embed", "data": [{"index": 0, "embedding": [0.25, 0.75]}]},
        )
    )
    chat_route = respx.post(CHAT_URL).mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "upstream-chat",
                "choices": [{"message": {"content": "External answer [1]."}}],
                "usage": {"total_tokens": 3},
            },
        )
    )
    client = LlmClient(
        _settings(ai_mode="auto", llm_api_key="sk-dummy", embedding_api_key="sk-dummy")
    )

    embed_result = await client.embed(["hi"])
    generate_result = await client.generate(
        "Summary?",
        [ChunkInput(citation_id=1, filename="doc.md", text="Content.")],
    )

    assert embed_result.model == "upstream-embed"
    assert embed_result.dim == 2
    assert embed_result.vectors == [[0.25, 0.75]]
    assert embed_result.usage is None
    assert generate_result.model == "upstream-chat"
    assert generate_result.answer == "External answer [1]."
    assert generate_result.usage == {"total_tokens": 3}
    assert embed_route.call_count == 1
    assert chat_route.call_count == 1


@respx.mock
async def test_external_without_key_raises_missing_api_key_and_never_calls_network():
    embed_route = respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("network call"))
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = LlmClient(_settings(ai_mode="external"))

    with pytest.raises(MissingApiKeyError):
        await client.embed(["hi"])
    with pytest.raises(MissingApiKeyError):
        await client.generate(
            "Summary?",
            [ChunkInput(citation_id=1, filename="doc.md", text="Content.")],
        )

    assert not embed_route.called
    assert not chat_route.called
    assert len(respx.calls) == 0


@respx.mock
def test_embed_endpoint_demo_returns_384_without_network():
    embed_route = respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("network call"))
    client = TestClient(create_app(_settings(ai_mode="demo")))

    resp = client.post("/embed", json={"texts": ["Rust vector search", "Python parses"]})

    assert resp.status_code == 200
    body = resp.json()
    assert body["model"] == DEMO_EMBEDDING_MODEL == "demo-embedding-384"
    assert body["dim"] == DEMO_EMBEDDING_DIM == 384
    assert len(body["vectors"]) == 2
    for vector in body["vectors"]:
        assert len(vector) == 384
        assert all(math.isfinite(value) for value in vector)
        norm = math.sqrt(sum(value * value for value in vector))
        assert norm == pytest.approx(1.0, abs=1e-9)
    assert not embed_route.called
    assert len(respx.calls) == 0


@respx.mock
def test_generate_endpoint_demo_returns_extractive_answer_without_network():
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = TestClient(create_app(_settings(ai_mode="demo")))

    resp = client.post(
        "/generate",
        json={
            "question": "Which language performs vector search?",
            "chunks": [
                {
                    "citation_id": 1,
                    "filename": "arch.md",
                    "text": "Rust performs vector search and BM25.",
                }
            ],
        },
    )

    assert resp.status_code == 200
    body = resp.json()
    assert body["answer"].startswith("[DEMO extractive, no LLM] ")
    assert "[1]" in body["answer"]
    assert "Rust" in body["answer"]
    assert body["model"] == DEMO_TEXT_MODEL == "demo-extractive"
    assert body["usage"] is None
    assert not chat_route.called
    assert len(respx.calls) == 0


@respx.mock
def test_parse_image_endpoint_in_demo_returns_501_without_network():
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = TestClient(create_app(_settings(ai_mode="demo")))

    resp = client.post(
        "/parse",
        files={"file": ("photo.jpg", b"\xff\xd8\xff\xe0dummy", "image/jpeg")},
    )

    assert resp.status_code == 501
    assert "demo" in resp.json()["detail"].lower()
    assert not chat_route.called
    assert len(respx.calls) == 0


@respx.mock
def test_auto_mode_with_dummy_key_uses_external_endpoints():
    embed_route = respx.post(EMBEDDING_URL).mock(
        return_value=httpx.Response(
            200,
            json={"model": "upstream-embed", "data": [{"index": 0, "embedding": [0.25, 0.75]}]},
        )
    )
    chat_route = respx.post(CHAT_URL).mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "upstream-chat",
                "choices": [{"message": {"content": "External answer [1]."}}],
            },
        )
    )
    client = TestClient(
        create_app(
            _settings(ai_mode="auto", llm_api_key="sk-dummy", embedding_api_key="sk-dummy")
        )
    )

    embed_resp = client.post("/embed", json={"texts": ["hi"]})
    generate_resp = client.post(
        "/generate",
        json={
            "question": "Summary?",
            "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
        },
    )

    assert embed_resp.status_code == 200
    assert embed_resp.json()["model"] == "upstream-embed"
    assert embed_resp.json()["dim"] == 2
    assert generate_resp.status_code == 200
    assert generate_resp.json()["model"] == "upstream-chat"
    assert generate_resp.json()["answer"] == "External answer [1]."
    assert embed_route.call_count == 1
    assert chat_route.call_count == 1


@respx.mock
def test_external_without_key_endpoints_return_503_without_network():
    embed_route = respx.post(EMBEDDING_URL).mock(side_effect=AssertionError("network call"))
    chat_route = respx.post(CHAT_URL).mock(side_effect=AssertionError("network call"))
    client = TestClient(create_app(_settings(ai_mode="external")))

    embed_resp = client.post("/embed", json={"texts": ["hi"]})
    generate_resp = client.post(
        "/generate",
        json={
            "question": "Summary?",
            "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Content."}],
        },
    )

    assert embed_resp.status_code == 503
    assert generate_resp.status_code == 503
    assert not embed_route.called
    assert not chat_route.called
    assert len(respx.calls) == 0


def test_health_reports_demo_mode_for_auto_without_keys():
    client = TestClient(create_app(_settings(ai_mode="auto")))

    resp = client.get("/health")

    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["mode"] == "demo"
    assert body["api_key_configured"] is False
    for field in ("embedding_model", "text_model", "embedding_url", "chat_url"):
        assert field in body


def test_health_reports_effective_models_per_mode():
    demo = TestClient(create_app(_settings(ai_mode="auto")))
    demo_body = demo.get("/health").json()
    assert demo_body["effective_embedding_model"] == "demo-embedding-384"
    assert demo_body["effective_text_model"] == "demo-extractive"

    cloud = TestClient(create_app(_settings(
        ai_mode="auto",
        llm_api_key="sk-cloud",
        embedding_api_key="sk-cloud",
        embedding_model="embed-model-x",
        text_model="text-model-y",
    )))
    cloud_body = cloud.get("/health").json()
    assert cloud_body["effective_embedding_model"] == "embed-model-x"
    assert cloud_body["effective_text_model"] == "text-model-y"

    ollama = TestClient(create_app(_settings(
        embedding_provider="ollama",
        llm_provider="demo",
        ollama_embedding_model="qwen3-embedding:4b",
    )))
    ollama_body = ollama.get("/health").json()
    assert ollama_body["effective_embedding_model"] == "qwen3-embedding:4b"
    assert ollama_body["effective_text_model"] == "demo-extractive"


def test_health_reports_external_mode_and_never_leaks_keys():
    client = TestClient(
        create_app(
            _settings(
                ai_mode="auto",
                llm_api_key="sk-health-secret-123",
                embedding_api_key="sk-health-secret-123",
            )
        )
    )

    resp = client.get("/health")

    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["mode"] == "external"
    assert body["api_key_configured"] is True
    assert "sk-health-secret-123" not in resp.text
