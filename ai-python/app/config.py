from __future__ import annotations

import math
import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv


VALID_AI_MODES = ("auto", "demo", "external")
VALID_EMBEDDING_PROVIDERS = ("auto", "demo", "cloud", "ollama")
VALID_LLM_PROVIDERS = ("auto", "demo", "cloud")


@dataclass(frozen=True)
class Settings:
    llm_api_key: str
    embedding_api_key: str
    chat_url: str
    embedding_url: str
    text_model: str
    embedding_model: str
    embed_batch_size: int = 32
    timeout_seconds: float = 60.0
    llm_timeout_seconds: float = 60.0
    embedding_timeout_seconds: float = 60.0
    ai_mode: str = "external"
    embedding_provider: str = "auto"
    llm_provider: str = "auto"
    ollama_base_url: str = "http://localhost:11434"
    ollama_embedding_model: str = "qwen3-embedding:0.6b"

    def __post_init__(self) -> None:
        for field_name in ("timeout_seconds", "llm_timeout_seconds", "embedding_timeout_seconds"):
            value = getattr(self, field_name)
            if not isinstance(value, (int, float)) or isinstance(value, bool) or not math.isfinite(value) or value <= 0:
                raise ValueError(f"{field_name} must be a positive finite number.")
        if self.ai_mode not in VALID_AI_MODES:
            raise ValueError(
                f"Invalid AI_MODE {self.ai_mode!r}; expected one of: {', '.join(VALID_AI_MODES)}."
            )
        if self.embedding_provider not in VALID_EMBEDDING_PROVIDERS:
            raise ValueError(
                f"Invalid EMBEDDING_PROVIDER {self.embedding_provider!r}; expected one of: "
                f"{', '.join(VALID_EMBEDDING_PROVIDERS)}."
            )
        if self.llm_provider not in VALID_LLM_PROVIDERS:
            raise ValueError(
                f"Invalid LLM_PROVIDER {self.llm_provider!r}; expected one of: "
                f"{', '.join(VALID_LLM_PROVIDERS)}."
            )

    @property
    def llm_api_key_configured(self) -> bool:
        return bool(self.llm_api_key.strip())

    @property
    def embedding_api_key_configured(self) -> bool:
        return bool(self.embedding_api_key.strip())

    @property
    def api_key_configured(self) -> bool:
        return self.llm_api_key_configured and self.embedding_api_key_configured

    @property
    def effective_mode(self) -> str:
        if self.ai_mode == "demo":
            return "demo"
        if self.ai_mode == "external":
            return "external"
        if self.llm_api_key.strip() or self.embedding_api_key.strip():
            return "external"
        return "demo"

    def _legacy_mode(self) -> str:
        if self.ai_mode == "demo":
            return "demo"
        if self.ai_mode == "external":
            return "cloud"
        if self.llm_api_key.strip() or self.embedding_api_key.strip():
            return "cloud"
        return "demo"

    @property
    def embedding_mode(self) -> str:
        if self.embedding_provider != "auto":
            return self.embedding_provider
        return self._legacy_mode()

    @property
    def generation_mode(self) -> str:
        if self.llm_provider != "auto":
            return self.llm_provider
        return self._legacy_mode()

    def sanitize(self, text: str) -> str:
        cleaned = text
        for secret in (self.llm_api_key, self.embedding_api_key):
            if secret:
                cleaned = cleaned.replace(secret, "[REDACTED]")
        return cleaned


def _env(name: str, default: str = "") -> str:
    return os.getenv(name, default).strip()


def _positive_float_env(name: str, default: float) -> float:
    raw = _env(name)
    if not raw:
        return default
    try:
        value = float(raw)
    except ValueError as exc:
        raise ValueError(f"Invalid {name} {raw!r}; expected a positive finite number.") from exc
    if not math.isfinite(value) or value <= 0:
        raise ValueError(f"Invalid {name} {raw!r}; expected a positive finite number.")
    return value


def load_settings(load_dotenv_file: bool = True) -> Settings:
    if load_dotenv_file:
        for candidate in (Path(".env"), Path("..") / ".env"):
            if candidate.is_file():
                load_dotenv(candidate, override=False)
                break

    opencode_key = _env("OPENCODE_GO_KEY")
    llm_api_key = _env("LLM_API_KEY") or opencode_key
    embedding_api_key = _env("EMBEDDING_API_KEY") or llm_api_key

    chat_url = (
        _env("LLM_CHAT_URL")
        or _env("ENDPOINT_TEXT_OPENCODE")
        or "https://opencode.ai/inference/go/openai/v1/chat/completions"
    )
    embedding_url = (
        _env("EMBEDDING_URL")
        or _env("ENDPOINT_OPENCODE")
        or "https://opencode.ai/inference/go/openai/v1/embeddings"
    )
    text_model = _env("LLM_MODEL") or _env("TEXT_MODEL") or "deepseek-v4.1-flash"
    embedding_model = _env("EMBEDDING_MODEL") or _env("EMBEDDING") or "gemini-embedding-2"

    batch_size_raw = _env("EMBED_BATCH_SIZE")
    if not batch_size_raw:
        batch_size = 32
    else:
        try:
            batch_size = int(batch_size_raw)
        except ValueError as exc:
            raise ValueError(
                f"Invalid EMBED_BATCH_SIZE {batch_size_raw!r}; expected an integer between 1 and 256."
            ) from exc
        if batch_size < 1 or batch_size > 256:
            raise ValueError(
                f"Invalid EMBED_BATCH_SIZE {batch_size_raw!r}; expected an integer between 1 and 256."
            )

    ai_mode = _env("AI_MODE") or "auto"
    if ai_mode not in VALID_AI_MODES:
        raise ValueError(
            f"Invalid AI_MODE {ai_mode!r}; expected one of: {', '.join(VALID_AI_MODES)}."
        )

    embedding_provider = _env("EMBEDDING_PROVIDER") or "auto"
    llm_provider = _env("LLM_PROVIDER") or "auto"
    ollama_base_url = _env("OLLAMA_BASE_URL") or "http://localhost:11434"
    ollama_embedding_model = _env("OLLAMA_EMBEDDING_MODEL") or "qwen3-embedding:0.6b"
    llm_timeout_seconds = _positive_float_env("LLM_TIMEOUT_SECONDS", 60.0)
    embedding_timeout_seconds = _positive_float_env("EMBEDDING_TIMEOUT_SECONDS", 60.0)

    return Settings(
        llm_api_key=llm_api_key,
        embedding_api_key=embedding_api_key,
        chat_url=chat_url,
        embedding_url=embedding_url,
        text_model=text_model,
        embedding_model=embedding_model,
        embed_batch_size=batch_size,
        llm_timeout_seconds=llm_timeout_seconds,
        embedding_timeout_seconds=embedding_timeout_seconds,
        ai_mode=ai_mode,
        embedding_provider=embedding_provider,
        llm_provider=llm_provider,
        ollama_base_url=ollama_base_url,
        ollama_embedding_model=ollama_embedding_model,
    )
