import pytest
from fastapi.testclient import TestClient

from app.config import (
    VALID_LLM_PROVIDERS,
    VALID_EMBEDDING_PROVIDERS,
    Settings,
    load_settings,
)
from app.main import create_app

PROVIDER_ENV_VARS = (
    "AI_MODE",
    "EMBEDDING_PROVIDER",
    "LLM_PROVIDER",
    "OLLAMA_BASE_URL",
    "OLLAMA_EMBEDDING_MODEL",
    "OPENCODE_GO_KEY",
    "LLM_API_KEY",
    "EMBEDDING_API_KEY",
)


def _clear_provider_env(monkeypatch) -> None:
    for var in PROVIDER_ENV_VARS:
        monkeypatch.delenv(var, raising=False)


def _settings(**overrides) -> Settings:
    values = {
        "llm_api_key": "",
        "embedding_api_key": "",
        "chat_url": "https://api.example.test/v1/chat/completions",
        "embedding_url": "https://api.example.test/v1/embeddings",
        "text_model": "deepseek-v4.1-flash",
        "embedding_model": "gemini-embedding-2",
    }
    values.update(overrides)
    return Settings(**values)


def test_valid_provider_constants():
    assert VALID_EMBEDDING_PROVIDERS == ("auto", "demo", "cloud", "ollama")
    assert VALID_LLM_PROVIDERS == ("auto", "demo", "cloud")


def test_load_settings_defaults_to_demo_and_ollama_defaults(monkeypatch):
    _clear_provider_env(monkeypatch)

    settings = load_settings(load_dotenv_file=False)

    assert settings.embedding_mode == "demo"
    assert settings.generation_mode == "demo"
    assert settings.effective_mode == "demo"
    assert settings.ollama_base_url == "http://localhost:11434"
    assert settings.ollama_embedding_model == "qwen3-embedding:0.6b"


def test_load_settings_local_embedding_demo_generation_without_keys(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "auto")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "ollama")
    monkeypatch.setenv("LLM_PROVIDER", "demo")
    monkeypatch.setenv("OLLAMA_EMBEDDING_MODEL", "qwen3-embedding:4b")
    monkeypatch.setenv("OLLAMA_BASE_URL", "http://ollama:11434")

    settings = load_settings(load_dotenv_file=False)

    assert settings.embedding_mode == "ollama"
    assert settings.generation_mode == "demo"
    assert settings.effective_mode == "demo"
    assert settings.api_key_configured is False
    assert settings.ollama_base_url == "http://ollama:11434"
    assert settings.ollama_embedding_model == "qwen3-embedding:4b"


def test_load_settings_local_embedding_cloud_generation(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("EMBEDDING_PROVIDER", "ollama")
    monkeypatch.setenv("LLM_PROVIDER", "cloud")
    monkeypatch.setenv("LLM_API_KEY", "sk-test")
    monkeypatch.setenv("LLM_CHAT_URL", "https://api.example.test/v1/chat/completions")
    monkeypatch.setenv("LLM_MODEL", "gpt-4o-mini")

    settings = load_settings(load_dotenv_file=False)

    assert settings.embedding_mode == "ollama"
    assert settings.generation_mode == "cloud"
    assert settings.llm_api_key == "sk-test"

    programmatic = _settings(
        llm_api_key="sk-test",
        embedding_api_key="",
        embedding_provider="ollama",
        llm_provider="cloud",
    )
    assert programmatic.embedding_mode == "ollama"
    assert programmatic.generation_mode == "cloud"


def test_explicit_providers_override_legacy_ai_mode(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "demo")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "ollama")

    settings = load_settings(load_dotenv_file=False)

    assert settings.ai_mode == "demo"
    assert settings.embedding_mode == "ollama"
    assert settings.generation_mode == "demo"

    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    external = load_settings(load_dotenv_file=False)

    assert external.embedding_mode == "cloud"
    assert external.generation_mode == "cloud"

    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("AI_MODE", "auto")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-embedding-only")
    monkeypatch.setenv("EMBEDDING_URL", "https://embed.example.test/v1/embeddings")
    embedding_key_only = load_settings(load_dotenv_file=False)

    assert embedding_key_only.embedding_mode == "cloud"
    assert embedding_key_only.generation_mode == "cloud"


def test_invalid_provider_values_raise(monkeypatch):
    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("EMBEDDING_PROVIDER", "invalid")
    with pytest.raises(ValueError):
        load_settings(load_dotenv_file=False)

    _clear_provider_env(monkeypatch)
    monkeypatch.setenv("LLM_PROVIDER", "ollama")
    with pytest.raises(ValueError):
        load_settings(load_dotenv_file=False)

    with pytest.raises(ValueError):
        _settings(embedding_provider="invalid")
    with pytest.raises(ValueError):
        _settings(llm_provider="ollama")


def test_health_endpoint_exposes_embedding_and_generation_modes():
    client = TestClient(
        create_app(
            _settings(
                ai_mode="auto",
                embedding_provider="ollama",
                llm_provider="demo",
            )
        )
    )

    resp = client.get("/health")

    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["api_key_configured"] is False
    assert body["mode"] == "demo"
    assert body["embedding_mode"] == "ollama"
    assert body["generation_mode"] == "demo"
    for field in (
        "embedding_model",
        "text_model",
        "embedding_url",
        "chat_url",
    ):
        assert field in body
