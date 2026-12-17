from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv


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

    @property
    def api_key_configured(self) -> bool:
        return bool(self.llm_api_key.strip() and self.embedding_api_key.strip())

    def sanitize(self, text: str) -> str:
        cleaned = text
        for secret in (self.llm_api_key, self.embedding_api_key):
            if secret:
                cleaned = cleaned.replace(secret, "[REDACTED]")
        return cleaned


def _env(name: str, default: str = "") -> str:
    return os.getenv(name, default).strip()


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
    batch_size = int(batch_size_raw) if batch_size_raw.isdigit() and int(batch_size_raw) > 0 else 32

    return Settings(
        llm_api_key=llm_api_key,
        embedding_api_key=embedding_api_key,
        chat_url=chat_url,
        embedding_url=embedding_url,
        text_model=text_model,
        embedding_model=embedding_model,
        embed_batch_size=batch_size,
    )
