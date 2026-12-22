from __future__ import annotations

import math
import os
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

from dotenv import load_dotenv


VALID_AI_MODES = ("auto", "demo", "external")
VALID_EMBEDDING_PROVIDERS = ("auto", "demo", "cloud", "ollama")
VALID_LLM_PROVIDERS = ("auto", "demo", "cloud")
DEFAULT_OPENCODE_CHAT_URL = "https://opencode.ai/inference/go/openai/v1/chat/completions"
DEFAULT_OPENCODE_EMBEDDING_URL = "https://opencode.ai/inference/go/openai/v1/embeddings"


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


def _origin(url: str | None) -> tuple[str, str, int] | None:
    if not url:
        return None
    try:
        parsed = urlsplit(url.strip())
        scheme = parsed.scheme.lower()
        if scheme not in ("http", "https"):
            return None
        hostname = parsed.hostname
        if not hostname:
            return None
        port = parsed.port
    except ValueError:
        return None
    if port is None:
        port = 443 if scheme == "https" else 80
    return (scheme, hostname.lower(), port)


OPENCODE_ORIGIN = _origin(DEFAULT_OPENCODE_CHAT_URL)


def _opencode_endpoint_allowed(generic_url: str, effective_origin: tuple[str, str, int] | None) -> bool:
    if generic_url:
        return _origin(generic_url) == OPENCODE_ORIGIN
    return effective_origin is not None


def load_settings(load_dotenv_file: bool = True) -> Settings:
    if load_dotenv_file:
        for candidate in (Path(".env"), Path("..") / ".env"):
            if candidate.is_file():
                load_dotenv(candidate, override=False)
                break

    opencode_key = _env("OPENCODE_GO_KEY")
    generic_llm_key = _env("LLM_API_KEY")
    generic_embedding_key = _env("EMBEDDING_API_KEY")
    llm_chat_env = _env("LLM_CHAT_URL")
    endpoint_text_opencode = _env("ENDPOINT_TEXT_OPENCODE")
    embedding_url_env = _env("EMBEDDING_URL")
    endpoint_opencode = _env("ENDPOINT_OPENCODE")

    chat_url = llm_chat_env or endpoint_text_opencode or DEFAULT_OPENCODE_CHAT_URL
    embedding_url = embedding_url_env or endpoint_opencode or DEFAULT_OPENCODE_EMBEDDING_URL
    chat_origin = _origin(chat_url)
    embedding_origin = _origin(embedding_url)
    generic_chat_explicit = bool(llm_chat_env or endpoint_text_opencode)
    generic_embedding_explicit = bool(embedding_url_env or endpoint_opencode)

    ai_mode = _env("AI_MODE") or "auto"
    if ai_mode not in VALID_AI_MODES:
        raise ValueError(
            f"Invalid AI_MODE {ai_mode!r}; expected one of: {', '.join(VALID_AI_MODES)}."
        )
    embedding_provider = _env("EMBEDDING_PROVIDER") or "auto"
    if embedding_provider not in VALID_EMBEDDING_PROVIDERS:
        raise ValueError(
            f"Invalid EMBEDDING_PROVIDER {embedding_provider!r}; expected one of: "
            f"{', '.join(VALID_EMBEDDING_PROVIDERS)}."
        )
    llm_provider = _env("LLM_PROVIDER") or "auto"
    if llm_provider not in VALID_LLM_PROVIDERS:
        raise ValueError(
            f"Invalid LLM_PROVIDER {llm_provider!r}; expected one of: "
            f"{', '.join(VALID_LLM_PROVIDERS)}."
        )

    any_configured_key = bool(opencode_key or generic_llm_key or generic_embedding_key)
    if ai_mode == "demo":
        legacy_mode = "demo"
    elif ai_mode == "external":
        legacy_mode = "cloud"
    else:
        legacy_mode = "cloud" if any_configured_key else "demo"
    embedding_mode_intended = embedding_provider if embedding_provider != "auto" else legacy_mode
    generation_mode_intended = llm_provider if llm_provider != "auto" else legacy_mode

    resolved_llm_key = ""
    if generic_llm_key:
        if generic_chat_explicit:
            if chat_origin is None:
                if generation_mode_intended == "cloud":
                    raise ValueError(
                        "Invalid LLM_CHAT_URL/ENDPOINT_TEXT_OPENCODE URL; expected an http/https URL."
                    )
            else:
                resolved_llm_key = generic_llm_key
        elif generation_mode_intended == "cloud":
            raise ValueError(
                "LLM_API_KEY requires LLM_CHAT_URL (or ENDPOINT_TEXT_OPENCODE) so the key is not "
                "sent to the default OpenCode endpoint."
            )
    elif opencode_key:
        if generation_mode_intended == "cloud" and chat_origin is None:
            raise ValueError(
                "Invalid LLM_CHAT_URL/ENDPOINT_TEXT_OPENCODE URL; expected an http/https URL."
            )
        if _opencode_endpoint_allowed(llm_chat_env, chat_origin):
            resolved_llm_key = opencode_key
        elif generation_mode_intended == "cloud":
            raise ValueError(
                "OPENCODE_GO_KEY cannot be used with LLM_CHAT_URL on a different origin; set "
                "LLM_API_KEY for that endpoint or use an OpenCode endpoint."
            )

    resolved_embedding_key = ""
    if generic_embedding_key:
        if generic_embedding_explicit:
            if embedding_origin is None:
                if embedding_mode_intended == "cloud":
                    raise ValueError(
                        "Invalid EMBEDDING_URL/ENDPOINT_OPENCODE URL; expected an http/https URL."
                    )
            else:
                resolved_embedding_key = generic_embedding_key
        elif embedding_mode_intended == "cloud":
            raise ValueError(
                "EMBEDDING_API_KEY requires EMBEDDING_URL (or ENDPOINT_OPENCODE) so the key is not "
                "sent to the default OpenCode endpoint."
            )
    elif generic_llm_key:
        can_reuse = (
            generic_chat_explicit
            and generic_embedding_explicit
            and chat_origin is not None
            and embedding_origin is not None
            and chat_origin == embedding_origin
        )
        if can_reuse:
            resolved_embedding_key = generic_llm_key
        elif embedding_mode_intended == "cloud":
            raise ValueError(
                "Embedding credentials cannot be inferred from LLM_API_KEY without an explicit "
                "EMBEDDING_URL (or ENDPOINT_OPENCODE) matching LLM_CHAT_URL origin; set "
                "EMBEDDING_API_KEY or configure same-origin URLs."
            )
    elif opencode_key:
        if embedding_mode_intended == "cloud" and embedding_origin is None:
            raise ValueError(
                "Invalid EMBEDDING_URL/ENDPOINT_OPENCODE URL; expected an http/https URL."
            )
        if _opencode_endpoint_allowed(embedding_url_env, embedding_origin):
            resolved_embedding_key = opencode_key
        elif embedding_mode_intended == "cloud":
            raise ValueError(
                "OPENCODE_GO_KEY cannot be used with EMBEDDING_URL on a different origin; set "
                "EMBEDDING_API_KEY or use an OpenCode endpoint."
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

    ollama_base_url = _env("OLLAMA_BASE_URL") or "http://localhost:11434"
    ollama_embedding_model = _env("OLLAMA_EMBEDDING_MODEL") or "qwen3-embedding:0.6b"
    llm_timeout_seconds = _positive_float_env("LLM_TIMEOUT_SECONDS", 60.0)
    embedding_timeout_seconds = _positive_float_env("EMBEDDING_TIMEOUT_SECONDS", 60.0)

    return Settings(
        llm_api_key=resolved_llm_key,
        embedding_api_key=resolved_embedding_key,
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
