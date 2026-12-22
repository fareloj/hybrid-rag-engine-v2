import pytest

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


def test_timeout_env_defaults_and_overrides(monkeypatch):
    for var in ("LLM_TIMEOUT_SECONDS", "EMBEDDING_TIMEOUT_SECONDS"):
        monkeypatch.delenv(var, raising=False)
    defaults = load_settings(load_dotenv_file=False)
    assert defaults.llm_timeout_seconds == 60.0
    assert defaults.embedding_timeout_seconds == 60.0

    monkeypatch.setenv("LLM_TIMEOUT_SECONDS", "12.5")
    monkeypatch.setenv("EMBEDDING_TIMEOUT_SECONDS", "7")
    settings = load_settings(load_dotenv_file=False)
    assert settings.llm_timeout_seconds == 12.5
    assert settings.embedding_timeout_seconds == 7.0


@pytest.mark.parametrize("value", ["0", "-1", "nan", "inf", "abc"])
@pytest.mark.parametrize("name", ["LLM_TIMEOUT_SECONDS", "EMBEDDING_TIMEOUT_SECONDS"])
def test_invalid_timeout_env_raises(monkeypatch, name, value):
    monkeypatch.setenv(name, value)
    with pytest.raises(ValueError):
        load_settings(load_dotenv_file=False)


@pytest.mark.parametrize("field", ["llm_timeout_seconds", "embedding_timeout_seconds"])
@pytest.mark.parametrize("value", [0.0, -1.0, float("nan"), float("inf")])
def test_invalid_timeout_settings_raise(field, value):
    with pytest.raises(ValueError):
        Settings(
            llm_api_key="sk-test",
            embedding_api_key="sk-test",
            chat_url="https://api.example.test/v1/chat/completions",
            embedding_url="https://api.example.test/v1/embeddings",
            text_model="deepseek-v4.1-flash",
            embedding_model="gemini-embedding-2",
            **{field: value},
        )


def test_embed_batch_size_validation(monkeypatch):
    monkeypatch.delenv("EMBED_BATCH_SIZE", raising=False)
    assert load_settings(load_dotenv_file=False).embed_batch_size == 32
    for value in ("1", "256"):
        monkeypatch.setenv("EMBED_BATCH_SIZE", value)
        assert load_settings(load_dotenv_file=False).embed_batch_size == int(value)
    for value in ("0", "-1", "257", "abc"):
        monkeypatch.setenv("EMBED_BATCH_SIZE", value)
        with pytest.raises(ValueError):
            load_settings(load_dotenv_file=False)


def test_sanitize_redacts_secrets(monkeypatch):
    monkeypatch.setenv("OPENCODE_GO_KEY", "sk-super-secret-12345")
    settings = load_settings(load_dotenv_file=False)
    sanitized = settings.sanitize("Upstream failed for key sk-super-secret-12345")
    assert "sk-super-secret-12345" not in sanitized
    assert "[REDACTED]" in sanitized


def _key_settings(llm_key: str, embedding_key: str) -> Settings:
    return Settings(
        llm_api_key=llm_key,
        embedding_api_key=embedding_key,
        chat_url="https://api.example.test/v1/chat/completions",
        embedding_url="https://api.example.test/v1/embeddings",
        text_model="deepseek-v4.1-flash",
        embedding_model="gemini-embedding-2",
    )


def test_key_configuration_flags_are_independent():
    only_llm = _key_settings("sk-llm-only", "")
    assert only_llm.llm_api_key_configured is True
    assert only_llm.embedding_api_key_configured is False
    assert only_llm.api_key_configured is False

    only_embedding = _key_settings("", "sk-embedding-only")
    assert only_embedding.llm_api_key_configured is False
    assert only_embedding.embedding_api_key_configured is True
    assert only_embedding.api_key_configured is False

    both = _key_settings("sk-both-llm", "sk-both-embedding")
    assert both.llm_api_key_configured is True
    assert both.embedding_api_key_configured is True
    assert both.api_key_configured is True

    none = _key_settings("", "")
    assert none.llm_api_key_configured is False
    assert none.embedding_api_key_configured is False
    assert none.api_key_configured is False

    whitespace = _key_settings("   ", " \t ")
    assert whitespace.llm_api_key_configured is False
    assert whitespace.embedding_api_key_configured is False
    assert whitespace.api_key_configured is False
