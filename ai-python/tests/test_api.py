import httpx
import respx
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app


def _make_client(api_key: str = "sk-api-test-key") -> TestClient:
    settings = Settings(
        llm_api_key=api_key,
        embedding_api_key=api_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )
    return TestClient(create_app(settings))


def test_health_exposes_models_and_endpoints_never_keys():
    client = _make_client("sk-super-secret-xyz")
    resp = client.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["api_key_configured"] is True
    assert body["llm_api_key_configured"] is True
    assert body["embedding_api_key_configured"] is True
    assert body["embedding_model"] == "gemini-embedding-2"
    assert body["text_model"] == "deepseek-v4.1-flash"
    assert body["embedding_url"] == "https://api.example.test/v1/embeddings"
    assert body["chat_url"] == "https://api.example.test/v1/chat/completions"
    assert "sk-super-secret-xyz" not in resp.text


def test_health_reports_separate_key_flags():
    llm_only = TestClient(
        create_app(
            Settings(
                llm_api_key="sk-llm-only-secret",
                embedding_api_key="",
                chat_url="https://api.example.test/v1/chat/completions",
                embedding_url="https://api.example.test/v1/embeddings",
                text_model="deepseek-v4.1-flash",
                embedding_model="gemini-embedding-2",
            )
        )
    )
    resp = llm_only.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["api_key_configured"] is False
    assert body["llm_api_key_configured"] is True
    assert body["embedding_api_key_configured"] is False
    assert "sk-llm-only-secret" not in resp.text

    embedding_only = TestClient(
        create_app(
            Settings(
                llm_api_key="",
                embedding_api_key="sk-embedding-only-secret",
                chat_url="https://api.example.test/v1/chat/completions",
                embedding_url="https://api.example.test/v1/embeddings",
                text_model="deepseek-v4.1-flash",
                embedding_model="gemini-embedding-2",
            )
        )
    )
    resp = embedding_only.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["api_key_configured"] is False
    assert body["llm_api_key_configured"] is False
    assert body["embedding_api_key_configured"] is True
    assert "sk-embedding-only-secret" not in resp.text


def test_parse_endpoint_accepts_markdown_and_rejects_unsupported():
    client = _make_client()
    ok = client.post(
        "/parse",
        files={"file": ("doc.md", b"# Hello\nContent here.", "text/markdown")},
    )
    assert ok.status_code == 200
    assert ok.json()["filename"] == "doc.md"
    assert "Content here." in ok.json()["text"]

    bad = client.post(
        "/parse",
        files={"file": ("doc.exe", b"MZ...", "application/octet-stream")},
    )
    assert bad.status_code == 415


@respx.mock
def test_embed_and_generate_endpoints_wire_upstream():
    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "gemini-embedding-2",
                "data": [{"index": 0, "embedding": [0.5, 0.5]}],
                "usage": {"prompt_tokens": 3, "total_tokens": 3},
            },
        )
    )
    respx.post("https://api.example.test/v1/chat/completions").mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "deepseek-v4.1-flash",
                "choices": [{"message": {"content": "Answer based on [1]."}}],
            },
        )
    )

    client = _make_client()
    emb = client.post("/embed", json={"texts": ["hi"]})
    assert emb.status_code == 200
    assert emb.json()["dim"] == 2
    assert emb.json()["usage"] == {"prompt_tokens": 3, "total_tokens": 3}

    gen = client.post(
        "/generate",
        json={
            "question": "What is the summary?",
            "chunks": [{"citation_id": 1, "filename": "doc.md", "text": "Summary here."}],
        },
    )
    assert gen.status_code == 200
    assert gen.json()["answer"] == "Answer based on [1]."


@respx.mock
def test_embed_endpoint_includes_null_usage_for_demo_and_missing_upstream_usage():
    demo = TestClient(
        create_app(
            Settings(
                llm_api_key="",
                embedding_api_key="",
                chat_url="https://api.example.test/v1/chat/completions",
                embedding_url="https://api.example.test/v1/embeddings",
                text_model="deepseek-v4.1-flash",
                embedding_model="gemini-embedding-2",
                ai_mode="demo",
                embedding_provider="demo",
                llm_provider="demo",
            )
        )
    )
    demo_resp = demo.post("/embed", json={"texts": ["hi"]})
    assert demo_resp.status_code == 200
    assert "usage" in demo_resp.json()
    assert demo_resp.json()["usage"] is None

    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(
            200,
            json={"model": "gemini-embedding-2", "data": [{"index": 0, "embedding": [0.5, 0.5]}]},
        )
    )
    client = _make_client()
    resp = client.post("/embed", json={"texts": ["hi"]})
    assert resp.status_code == 200
    assert "usage" in resp.json()
    assert resp.json()["usage"] is None


@respx.mock
def test_embed_returns_503_when_key_missing_and_402_on_empty_balance():
    no_key_client = _make_client(api_key="")
    r1 = no_key_client.post("/embed", json={"texts": ["hi"]})
    assert r1.status_code == 503

    respx.post("https://api.example.test/v1/embeddings").mock(
        return_value=httpx.Response(402, json={"error": {"message": "Your balance is empty"}})
    )
    client = _make_client()
    r2 = client.post("/embed", json={"texts": ["hi"]})
    assert r2.status_code == 402
    assert "balance is empty" in r2.json()["detail"]


@respx.mock
def test_parse_endpoint_accepts_images_via_vision_model():
    respx.post("https://api.example.test/v1/chat/completions").mock(
        return_value=httpx.Response(
            200,
            json={
                "model": "deepseek-v4.1-flash",
                "choices": [{"message": {"content": "Image of a mountain at sunset."}}],
            },
        )
    )
    client = _make_client()
    resp = client.post(
        "/parse",
        files={"file": ("sunset.jpg", b"\xff\xd8\xff\xe0dummy", "image/jpeg")},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["filename"] == "sunset.jpg"
    assert "mountain" in body["text"]
    assert body["char_count"] == len(body["text"])


def test_parse_endpoint_rejects_oversized_upload():
    client = _make_client()
    oversized = b"a" * (20 * 1024 * 1024 + 1)
    resp = client.post(
        "/parse",
        files={"file": ("big.txt", oversized, "text/plain")},
    )
    assert resp.status_code == 413
    assert "maximum allowed size" in resp.json()["detail"]
