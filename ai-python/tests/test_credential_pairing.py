import pytest

from app.config import load_settings

CLEARED_ENV = (
    "AI_MODE",
    "EMBEDDING_PROVIDER",
    "LLM_PROVIDER",
    "OPENCODE_GO_KEY",
    "LLM_API_KEY",
    "EMBEDDING_API_KEY",
    "LLM_CHAT_URL",
    "EMBEDDING_URL",
    "ENDPOINT_OPENCODE",
    "ENDPOINT_TEXT_OPENCODE",
    "LLM_MODEL",
    "EMBEDDING_MODEL",
)


def _clear(monkeypatch) -> None:
    for name in CLEARED_ENV:
        monkeypatch.delenv(name, raising=False)


def test_llm_key_with_openrouter_chat_rejects_default_opencode_embedding(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("LLM_API_KEY", "sk-openrouter-secret")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")

    with pytest.raises(ValueError) as exc_info:
        load_settings(load_dotenv_file=False)

    message = str(exc_info.value)
    assert "EMBEDDING_URL" in message
    assert "ENDPOINT_OPENCODE" in message
    assert "sk-openrouter-secret" not in message


def test_llm_key_only_demo_generation_cloud_embedding_rejects_defaults(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "auto")
    monkeypatch.setenv("LLM_PROVIDER", "demo")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("LLM_API_KEY", "sk-generic-only")

    with pytest.raises(ValueError) as exc_info:
        load_settings(load_dotenv_file=False)

    assert "EMBEDDING_URL" in str(exc_info.value)
    assert "ENDPOINT_OPENCODE" in str(exc_info.value)


def test_llm_key_reused_for_explicit_same_origin_embedding(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "auto")
    monkeypatch.setenv("LLM_API_KEY", "sk-openrouter")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")
    monkeypatch.setenv("EMBEDDING_URL", "https://openrouter.ai/api/v1/embeddings")

    settings = load_settings(load_dotenv_file=False)

    assert settings.llm_api_key == "sk-openrouter"
    assert settings.embedding_api_key == "sk-openrouter"
    assert settings.chat_url == "https://openrouter.ai/api/v1/chat/completions"
    assert settings.embedding_url == "https://openrouter.ai/api/v1/embeddings"


def test_llm_key_rejected_for_different_origin_embedding_url(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("LLM_API_KEY", "sk-openrouter")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")
    monkeypatch.setenv(
        "EMBEDDING_URL",
        "https://generativelanguage.googleapis.com/v1beta/openai/embeddings",
    )

    with pytest.raises(ValueError):
        load_settings(load_dotenv_file=False)


def test_explicit_embedding_key_allows_different_origin(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("LLM_API_KEY", "sk-openrouter")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-gemini-embed")
    monkeypatch.setenv(
        "EMBEDDING_URL",
        "https://generativelanguage.googleapis.com/v1beta/openai/embeddings",
    )

    settings = load_settings(load_dotenv_file=False)

    assert settings.llm_api_key == "sk-openrouter"
    assert settings.embedding_api_key == "sk-gemini-embed"


def test_opencode_key_rejected_with_other_origin_chat_url(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("LLM_PROVIDER", "cloud")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode-secret")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")

    with pytest.raises(ValueError) as exc_info:
        load_settings(load_dotenv_file=False)

    message = str(exc_info.value)
    assert "OPENCODE_GO_KEY" in message
    assert "LLM_CHAT_URL" in message
    assert "sk-opencode-secret" not in message


def test_opencode_key_allowed_with_default_same_origin_and_endpoint_overrides(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    defaults = load_settings(load_dotenv_file=False)
    assert defaults.llm_api_key == "sk-opencode"
    assert defaults.embedding_api_key == "sk-opencode"

    monkeypatch.setenv(
        "LLM_CHAT_URL",
        "https://OPENCODE.AI:443/inference/go/openai/v1/chat/completions",
    )
    monkeypatch.setenv(
        "EMBEDDING_URL",
        "https://opencode.ai:443/inference/go/openai/v1/embeddings",
    )
    same_origin = load_settings(load_dotenv_file=False)
    assert same_origin.llm_api_key == "sk-opencode"
    assert same_origin.embedding_api_key == "sk-opencode"

    monkeypatch.delenv("LLM_CHAT_URL")
    monkeypatch.delenv("EMBEDDING_URL")
    monkeypatch.setenv("ENDPOINT_TEXT_OPENCODE", "https://custom.example.test/v1/chat/completions")
    monkeypatch.setenv("ENDPOINT_OPENCODE", "https://custom.example.test/v1/embeddings")
    endpoint_override = load_settings(load_dotenv_file=False)
    assert endpoint_override.llm_api_key == "sk-opencode"
    assert endpoint_override.embedding_api_key == "sk-opencode"


def test_opencode_key_rejected_with_other_origin_embedding_url(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("EMBEDDING_URL", "https://embed.example.test/v1/embeddings")

    with pytest.raises(ValueError) as exc_info:
        load_settings(load_dotenv_file=False)

    message = str(exc_info.value)
    assert "OPENCODE_GO_KEY" in message
    assert "EMBEDDING_URL" in message


def test_generic_keys_require_explicit_urls_when_cloud_active(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("LLM_API_KEY", "sk-generic")
    with pytest.raises(ValueError) as chat_exc:
        load_settings(load_dotenv_file=False)
    assert "LLM_CHAT_URL" in str(chat_exc.value)

    _clear(monkeypatch)
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-embedding")
    with pytest.raises(ValueError) as embed_exc:
        load_settings(load_dotenv_file=False)
    assert "EMBEDDING_URL" in str(embed_exc.value)


def test_malformed_opencode_endpoint_override_rejected_when_cloud_active(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("ENDPOINT_TEXT_OPENCODE", "not-a-url")
    with pytest.raises(ValueError) as chat_exc:
        load_settings(load_dotenv_file=False)
    assert "ENDPOINT_TEXT_OPENCODE" in str(chat_exc.value)

    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("ENDPOINT_OPENCODE", "ftp://opencode.ai/v1/embeddings")
    with pytest.raises(ValueError) as embed_exc:
        load_settings(load_dotenv_file=False)
    assert "ENDPOINT_OPENCODE" in str(embed_exc.value)


def test_malformed_url_with_configured_key_rejected(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("LLM_API_KEY", "sk-generic")
    monkeypatch.setenv("LLM_CHAT_URL", "not-a-url")
    with pytest.raises(ValueError) as chat_exc:
        load_settings(load_dotenv_file=False)
    assert "LLM_CHAT_URL" in str(chat_exc.value)

    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "cloud")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-embedding")
    monkeypatch.setenv("EMBEDDING_URL", "not-a-url")
    with pytest.raises(ValueError) as embed_exc:
        load_settings(load_dotenv_file=False)
    assert "EMBEDDING_URL" in str(embed_exc.value)


def test_both_keys_generic_precedence_and_opencode_chat_with_explicit_embedding(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("LLM_API_KEY", "sk-openrouter")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")
    monkeypatch.setenv("EMBEDDING_URL", "https://openrouter.ai/api/v1/embeddings")
    both = load_settings(load_dotenv_file=False)
    assert both.llm_api_key == "sk-openrouter"
    assert both.embedding_api_key == "sk-openrouter"

    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "external")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-embedding")
    monkeypatch.setenv("EMBEDDING_URL", "https://embed.example.test/v1/embeddings")
    mixed = load_settings(load_dotenv_file=False)
    assert mixed.llm_api_key == "sk-opencode"
    assert mixed.embedding_api_key == "sk-embedding"


def test_demo_mode_ignores_unpaired_cloud_keys(monkeypatch):
    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "demo")
    monkeypatch.setenv("LLM_API_KEY", "sk-stray")
    settings = load_settings(load_dotenv_file=False)
    assert settings.ai_mode == "demo"
    assert settings.effective_mode == "demo"

    _clear(monkeypatch)
    monkeypatch.setenv("AI_MODE", "demo")
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("LLM_CHAT_URL", "https://openrouter.ai/api/v1/chat/completions")
    settings = load_settings(load_dotenv_file=False)
    assert settings.effective_mode == "demo"
