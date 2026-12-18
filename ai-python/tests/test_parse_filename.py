import httpx
import respx
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app


def _make_client() -> TestClient:
    settings = Settings(
        llm_api_key="sk-api-test-key",
        embedding_api_key="sk-api-test-key",
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )
    return TestClient(create_app(settings))


@respx.mock
def test_parse_image_sanitizes_filename_and_prompt():
    captured = {}

    def _handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = request.read().decode("utf-8")
        return httpx.Response(
            200,
            json={
                "model": "deepseek-v4.1-flash",
                "choices": [{"message": {"content": "Descrição da imagem."}}],
            },
        )

    respx.post("https://api.example.test/v1/chat/completions").mock(side_effect=_handler)
    client = _make_client()
    resp = client.post(
        "/parse",
        files={"file": ("../../evil/pic.jpg", b"\xff\xd8\xff\xe0dummy", "image/jpeg")},
    )
    assert resp.status_code == 200
    assert resp.json()["filename"] == "pic.jpg"
    assert "../../evil" not in captured["body"]
