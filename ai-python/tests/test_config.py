from app.config import Settings, load_settings


def test_loads_opencode_env_variables(monkeypatch):
    for var in [
        "LLM_API_KEY",
        "LLM_CHAT_URL",
        "LLM_MODEL",
        "EMBEDDING_API_KEY",
        "EMBEDDING_URL",
        "EMBEDDING_MODEL",
    ]:
        monkeypatch.delenv(var, raising=False)

    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-secret-test-value")
    monkeypatch.setenv("ENDPOINT_OPENCODE", "https://opencode.ai/inference/openai/v1/embeddings")
    monkeypatch.setenv("ENDPOINT_TEXT_OPENCODE", "https://opencode.ai/inference/openai/v1/chat/completions")
    monkeypatch.setenv("EMBEDDING", "gemini-embedding-2")
    monkeypatch.setenv("TEXT_MODEL", "deepseek-v4.1-flash")

    settings = load_settings(load_dotenv_file=False)
    assert isinstance(settings, Settings)
    assert settings.embedding_url == "https://opencode.ai/inference/openai/v1/embeddings"
    assert settings.chat_url == "https://opencode.ai/inference/openai/v1/chat/completions"
    assert settings.embedding_model == "gemini-embedding-2"
    assert settings.text_model == "deepseek-v4.1-flash"
    assert settings.embedding_api_key == "sk-secret-test-value"
    assert settings.llm_api_key == "sk-secret-test-value"
    assert settings.api_key_configured is True


def test_generic_env_overrides_opencode(monkeypatch):
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-opencode")
    monkeypatch.setenv("ENDPOINT_OPENCODE", "https://opencode.ai/inference/openai/v1/embeddings")
    monkeypatch.setenv("ENDPOINT_TEXT_OPENCODE", "https://opencode.ai/inference/openai/v1/chat/completions")
    monkeypatch.setenv("EMBEDDING", "gemini-embedding-2")
    monkeypatch.setenv("TEXT_MODEL", "deepseek-v4.1-flash")

    monkeypatch.setenv("LLM_API_KEY", "sk-custom-llm")
    monkeypatch.setenv("LLM_CHAT_URL", "https://api.openai.com/v1/chat/completions")
    monkeypatch.setenv("LLM_MODEL", "gpt-4o-mini")
    monkeypatch.setenv("EMBEDDING_API_KEY", "sk-custom-emb")
    monkeypatch.setenv("EMBEDDING_URL", "https://api.openai.com/v1/embeddings")
    monkeypatch.setenv("EMBEDDING_MODEL", "text-embedding-3-small")

    settings = load_settings(load_dotenv_file=False)
    assert settings.llm_api_key == "sk-custom-llm"
    assert settings.chat_url == "https://api.openai.com/v1/chat/completions"
    assert settings.text_model == "gpt-4o-mini"
    assert settings.embedding_api_key == "sk-custom-emb"
    assert settings.embedding_url == "https://api.openai.com/v1/embeddings"
    assert settings.embedding_model == "text-embedding-3-small"


def test_sanitize_redacts_secrets(monkeypatch):
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-super-secret-12345")
    settings = load_settings(load_dotenv_file=False)
    sanitized = settings.sanitize("Upstream failed for key sk-super-secret-12345")
    assert "sk-super-secret-12345" not in sanitized
    assert "[REDACTED]" in sanitized
