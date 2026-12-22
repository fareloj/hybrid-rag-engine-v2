from __future__ import annotations

import asyncio
import base64
import json
import math
import os
import time
import uuid
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any

import httpx

from app import metrics as app_metrics
from app.config import Settings
from app.demo_mode import (
    DEMO_EMBEDDING_DIM,
    DEMO_EMBEDDING_MODEL,
    DEMO_TEXT_MODEL,
    demo_embed,
    demo_generate,
)

SYSTEM_PROMPT = (
    "You are a precise Retrieval-Augmented Generation assistant. "
    "Answer the user's question using ONLY the provided context snippets. "
    "Cite supporting snippets inline with square brackets like [1] or [2]. "
    "If the context does not contain enough information to answer, state that clearly "
    "instead of guessing or inventing facts. Reply in the same language as the user's question."
)


class MissingApiKeyError(Exception):
    pass


class UpstreamApiError(Exception):
    def __init__(self, status_code: int, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.message = message


class DemoModeUnsupportedError(Exception):
    status_code = 501

    def __init__(self, message: str) -> None:
        super().__init__(message)
        self.message = message


def _is_token_count(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


def _is_valid_stream_usage(value: Any) -> bool:
    if not isinstance(value, dict):
        return False
    return all(
        _is_token_count(value.get(key))
        for key in ("prompt_tokens", "completion_tokens", "total_tokens")
    )


@dataclass(frozen=True)
class ChunkInput:
    citation_id: int
    filename: str
    text: str


@dataclass(frozen=True)
class EmbedResult:
    vectors: list[list[float]]
    model: str
    dim: int
    usage: dict[str, int] | None = None


@dataclass(frozen=True)
class GenerateResult:
    answer: str
    model: str
    usage: dict[str, Any] | None


@dataclass(frozen=True)
class StreamEvent:
    kind: str
    text: str = ""
    model: str | None = None
    usage: dict[str, Any] | None = None
    status: int | None = None
    message: str | None = None


class LlmClient:
    def __init__(self, settings: Settings, session_id: str | None = None) -> None:
        self._settings = settings
        self._session_id = (
            session_id
            or os.getenv("OPENCODE_SESSION_ID", "").strip()
            or f"ragv2-{uuid.uuid4().hex[:12]}"
        )
        self._client: httpx.AsyncClient | None = None
        self._client_loop: asyncio.AbstractEventLoop | None = None

    @asynccontextmanager
    async def _client_scope(self) -> AsyncIterator[httpx.AsyncClient]:
        loop = asyncio.get_running_loop()
        client = self._client
        if client is None or client.is_closed or self._client_loop is not loop:
            client = httpx.AsyncClient(timeout=self._settings.timeout_seconds)
            self._client = client
            self._client_loop = loop
        yield client

    async def aclose(self) -> None:
        client = self._client
        loop = self._client_loop
        self._client = None
        self._client_loop = None
        if client is None or client.is_closed:
            return
        if loop is not None and loop is not asyncio.get_running_loop():
            return
        await client.aclose()

    async def embed(self, texts: list[str]) -> EmbedResult:
        mode = self._settings.embedding_mode
        if mode == "demo":
            return EmbedResult(
                vectors=demo_embed(texts),
                model=DEMO_EMBEDDING_MODEL,
                dim=DEMO_EMBEDDING_DIM,
                usage=None,
            )
        if mode == "ollama":
            return await self._embed_ollama(texts)
        if not self._settings.embedding_api_key:
            raise MissingApiKeyError(
                "Embedding API key is not configured. Set EMBEDDING_API_KEY (or OPENCODE_GO_KEY for OpenCode endpoints, or LLM_API_KEY with an explicit same-origin EMBEDDING_URL)."
            )
        if not texts:
            return EmbedResult(vectors=[], model=self._settings.embedding_model, dim=0, usage=None)

        all_vectors: list[list[float]] = []
        resolved_model = self._settings.embedding_model
        batch_size = max(1, self._settings.embed_batch_size)
        expected_dim: int | None = None
        usage_prompt = 0
        usage_total = 0
        usage_found = False

        async with self._client_scope() as client:
            for start in range(0, len(texts), batch_size):
                batch = texts[start : start + batch_size]
                payload = {
                    "model": self._settings.embedding_model,
                    "input": batch,
                }
                batch_start = time.perf_counter()
                try:
                    data = await self._post_json(
                        client,
                        self._settings.embedding_url,
                        self._settings.embedding_api_key,
                        payload,
                        timeout=self._settings.embedding_timeout_seconds,
                    )
                    usage = data.get("usage")
                    if isinstance(usage, dict):
                        prompt_tokens = usage.get("prompt_tokens")
                        total_tokens = usage.get("total_tokens")
                        if _is_token_count(prompt_tokens) and _is_token_count(total_tokens):
                            usage_prompt += prompt_tokens
                            usage_total += total_tokens
                            usage_found = True
                    model = data.get("model")
                    if model is not None and not isinstance(model, str):
                        raise UpstreamApiError(502, "Embedding API returned an invalid model field.")
                    resolved_model = str(model or resolved_model)
                    raw_items = data.get("data")
                    if not isinstance(raw_items, list):
                        raise UpstreamApiError(502, "Embedding API returned an invalid data field.")
                    try:
                        items = sorted(raw_items, key=lambda item: item.get("index", 0))
                    except (AttributeError, TypeError) as exc:
                        raise UpstreamApiError(502, "Embedding API returned malformed embedding entries.") from exc
                    if len(items) != len(batch):
                        raise UpstreamApiError(
                            502,
                            f"Embedding API returned {len(items)} vectors for {len(batch)} inputs.",
                        )
                    for item in items:
                        embedding = item.get("embedding")
                        if not isinstance(embedding, list) or not embedding:
                            raise UpstreamApiError(502, "Embedding API returned an empty or invalid embedding vector.")
                        types = set(map(type, embedding))
                        if not all(t is not bool and issubclass(t, (int, float)) for t in types):
                            raise UpstreamApiError(502, "Embedding API returned a non-numeric embedding value.")
                        try:
                            vector = list(map(float, embedding))
                        except (OverflowError, ValueError) as exc:
                            raise UpstreamApiError(502, "Embedding API returned an invalid embedding value.") from exc
                        if not all(map(math.isfinite, vector)):
                            raise UpstreamApiError(502, "Embedding API returned a non-finite embedding value.")
                        if expected_dim is None:
                            expected_dim = len(vector)
                        elif len(vector) != expected_dim:
                            raise UpstreamApiError(
                                502,
                                f"Embedding API returned inconsistent vector dimensions: expected {expected_dim}, got {len(vector)}.",
                            )
                        all_vectors.append(vector)

                except UpstreamApiError:
                    app_metrics.observe_upstream(
                        "embed", "error", time.perf_counter() - batch_start
                    )
                    raise
                app_metrics.observe_upstream(
                    "embed", "success", time.perf_counter() - batch_start
                )
        dim = expected_dim if expected_dim is not None else 0
        usage = (
            {"prompt_tokens": usage_prompt, "total_tokens": usage_total}
            if usage_found
            else None
        )
        return EmbedResult(vectors=all_vectors, model=resolved_model, dim=dim, usage=usage)

    async def _embed_ollama(self, texts: list[str]) -> EmbedResult:
        configured_model = self._settings.ollama_embedding_model
        if not texts:
            return EmbedResult(vectors=[], model=configured_model, dim=0, usage=None)

        all_vectors: list[list[float]] = []
        resolved_model = configured_model
        batch_size = max(1, self._settings.embed_batch_size)
        expected_dim: int | None = None
        usage_prompt = 0
        usage_total = 0
        usage_found = False

        async with self._client_scope() as client:
            for start in range(0, len(texts), batch_size):
                batch = texts[start : start + batch_size]
                payload = {
                    "model": configured_model,
                    "input": batch,
                }
                batch_start = time.perf_counter()
                try:
                    data = await self._post_ollama_embed(client, payload)
                    prompt_eval_count = data.get("prompt_eval_count")
                    if _is_token_count(prompt_eval_count):
                        usage_prompt += prompt_eval_count
                        usage_total += prompt_eval_count
                        usage_found = True
                    model = data.get("model")
                    if model is not None and not isinstance(model, str):
                        raise UpstreamApiError(502, "Ollama embedding API returned an invalid model field.")
                    resolved_model = str(model or resolved_model)
                    raw_embeddings = data.get("embeddings")
                    if not isinstance(raw_embeddings, list) or not raw_embeddings:
                        raise UpstreamApiError(502, "Ollama embedding API returned an invalid embeddings field.")
                    if len(raw_embeddings) != len(batch):
                        raise UpstreamApiError(
                            502,
                            f"Ollama embedding API returned {len(raw_embeddings)} vectors for {len(batch)} inputs.",
                        )
                    for embedding in raw_embeddings:
                        if not isinstance(embedding, list) or not embedding:
                            raise UpstreamApiError(
                                502,
                                "Ollama embedding API returned an empty or invalid embedding vector.",
                            )
                        types = set(map(type, embedding))
                        if not all(t is not bool and issubclass(t, (int, float)) for t in types):
                            raise UpstreamApiError(502, "Ollama embedding API returned a non-numeric embedding value.")
                        try:
                            vector = list(map(float, embedding))
                        except (OverflowError, ValueError) as exc:
                            raise UpstreamApiError(
                                502,
                                "Ollama embedding API returned an invalid embedding value.",
                            ) from exc
                        if not all(map(math.isfinite, vector)):
                            raise UpstreamApiError(502, "Ollama embedding API returned a non-finite embedding value.")
                        if expected_dim is None:
                            expected_dim = len(vector)
                        elif len(vector) != expected_dim:
                            raise UpstreamApiError(
                                502,
                                "Ollama embedding API returned inconsistent vector dimensions: "
                                f"expected {expected_dim}, got {len(vector)}.",
                            )
                        all_vectors.append(vector)

                except UpstreamApiError:
                    app_metrics.observe_upstream(
                        "embed", "error", time.perf_counter() - batch_start
                    )
                    raise
                app_metrics.observe_upstream(
                    "embed", "success", time.perf_counter() - batch_start
                )
        dim = expected_dim if expected_dim is not None else 0
        usage = (
            {"prompt_tokens": usage_prompt, "total_tokens": usage_total}
            if usage_found
            else None
        )
        return EmbedResult(vectors=all_vectors, model=resolved_model, dim=dim, usage=usage)

    async def _post_ollama_embed(
        self,
        client: httpx.AsyncClient,
        payload: dict[str, Any],
    ) -> dict[str, Any]:
        url = f"{self._settings.ollama_base_url.rstrip('/')}/api/embed"
        headers = {
            "Content-Type": "application/json",
            "User-Agent": "hybrid-rag-ai-python/0.1",
            "x-opencode-session": self._session_id,
        }
        try:
            response = await client.post(
                url,
                headers=headers,
                json=payload,
                timeout=self._settings.embedding_timeout_seconds,
            )
        except httpx.HTTPError as exc:
            raise UpstreamApiError(503, "Ollama embedding service is unavailable.") from exc

        if response.status_code == 404:
            app_metrics.observe_ollama_model_missing()
            model = str(payload.get("model") or self._settings.ollama_embedding_model)
            raise UpstreamApiError(
                404,
                f"Ollama embedding model '{model}' is not available. Run: ollama pull {model}",
            )
        if response.status_code >= 400:
            raise UpstreamApiError(
                502,
                f"Ollama embedding request failed (HTTP {response.status_code}).",
            )

        try:
            data = response.json()
        except ValueError as exc:
            raise UpstreamApiError(502, "Ollama embedding API returned invalid JSON.") from exc
        if not isinstance(data, dict):
            raise UpstreamApiError(502, "Ollama embedding API returned a non-object JSON response.")
        return data

    async def generate(self, question: str, chunks: list[ChunkInput]) -> GenerateResult:
        if self._settings.generation_mode == "demo":
            return GenerateResult(
                answer=demo_generate(question, chunks),
                model=DEMO_TEXT_MODEL,
                usage=None,
            )
        if not self._settings.llm_api_key:
            raise MissingApiKeyError(
                "LLM API key is not configured. Set LLM_API_KEY with LLM_CHAT_URL or OPENCODE_GO_KEY for OpenCode endpoints."
            )

        context_lines = [
            f"[{c.citation_id}] ({c.filename})\n{c.text}" for c in chunks
        ]
        user_prompt = (
            "Context:\n"
            + "\n\n".join(context_lines)
            + f"\n\nQuestion: {question}\n\nAnswer:"
        )
        payload = {
            "model": self._settings.text_model,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": 0.2,
        }

        generate_start = time.perf_counter()
        try:
            async with self._client_scope() as client:
                data = await self._post_json(
                    client,
                    self._settings.chat_url,
                    self._settings.llm_api_key,
                    payload,
                    timeout=self._settings.llm_timeout_seconds,
                )

            choices = data.get("choices")
            if not isinstance(choices, list) or not choices:
                raise UpstreamApiError(502, "Chat completion API returned no choices.")
            first = choices[0]
            if not isinstance(first, dict) or not isinstance(first.get("message"), dict):
                raise UpstreamApiError(502, "Chat completion API returned a malformed choice.")
            content = first["message"].get("content")
            if not isinstance(content, str) or not content.strip():
                raise UpstreamApiError(502, "Chat completion API returned an empty answer.")
            usage = data.get("usage")
            if usage is not None and not isinstance(usage, dict):
                raise UpstreamApiError(502, "Chat completion API returned a malformed usage field.")
            model = data.get("model")
            if model is not None and not isinstance(model, str):
                raise UpstreamApiError(502, "Chat completion API returned an invalid model field.")
        except UpstreamApiError:
            app_metrics.observe_upstream(
                "generate", "error", time.perf_counter() - generate_start
            )
            raise
        app_metrics.observe_upstream(
            "generate", "success", time.perf_counter() - generate_start
        )
        return GenerateResult(
            answer=content.strip(),
            model=str(model or self._settings.text_model),
            usage=usage,
        )

    def check_generate_ready(self) -> None:
        if self._settings.generation_mode == "demo":
            return
        if not self._settings.llm_api_key:
            raise MissingApiKeyError(
                "LLM API key is not configured. Set LLM_API_KEY with LLM_CHAT_URL or OPENCODE_GO_KEY for OpenCode endpoints."
            )

    async def generate_stream(
        self, question: str, chunks: list[ChunkInput]
    ) -> AsyncIterator[StreamEvent]:
        if self._settings.generation_mode == "demo":
            answer = demo_generate(question, chunks)
            for start in range(0, len(answer), 32):
                piece = answer[start : start + 32]
                if piece:
                    yield StreamEvent(kind="delta", text=piece)
            yield StreamEvent(kind="done", model=DEMO_TEXT_MODEL, usage=None)
            return

        self.check_generate_ready()
        context_lines = [
            f"[{c.citation_id}] ({c.filename})\n{c.text}" for c in chunks
        ]
        user_prompt = (
            "Context:\n"
            + "\n\n".join(context_lines)
            + f"\n\nQuestion: {question}\n\nAnswer:"
        )
        payload = {
            "model": self._settings.text_model,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": 0.2,
            "stream": True,
            "stream_options": {"include_usage": True},
        }
        headers = {
            "Authorization": f"Bearer {self._settings.llm_api_key}",
            "Content-Type": "application/json",
            "User-Agent": "hybrid-rag-ai-python/0.1",
            "x-opencode-session": self._session_id,
        }
        resolved_model = self._settings.text_model
        captured_usage: dict[str, Any] | None = None
        saw_done = False

        stream_start = time.perf_counter()
        stream_attempted = False
        stream_recorded = False
        stream_cancelled = False
        stream_upstream_error = False
        try:
            try:
                async with self._client_scope() as client:
                    stream_attempted = True
                    async with client.stream(
                        "POST",
                        self._settings.chat_url,
                        headers=headers,
                        json=payload,
                        timeout=self._settings.llm_timeout_seconds,
                    ) as response:
                        if response.status_code >= 400:
                            await response.aread()
                            detail = self._extract_error_detail(response)
                            stream_upstream_error = True
                            yield StreamEvent(
                                kind="error",
                                status=response.status_code,
                                message=self._settings.sanitize(detail),
                            )
                            return
                        async for raw_line in response.aiter_lines():
                            line = raw_line.rstrip("\r")
                            if not line or line.startswith(":") or line.startswith("event:"):
                                continue
                            if not line.startswith("data:"):
                                continue
                            data_text = line[5:].strip()
                            if data_text == "[DONE]":
                                saw_done = True
                                break
                            try:
                                data = json.loads(data_text)
                            except ValueError:
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return
                            if not isinstance(data, dict):
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return

                            model = data.get("model")
                            if model is not None:
                                if not isinstance(model, str):
                                    stream_upstream_error = True
                                    yield StreamEvent(
                                        kind="error",
                                        status=502,
                                        message="Chat completion streaming API returned malformed data.",
                                    )
                                    return
                                if model:
                                    resolved_model = model

                            usage = data.get("usage")
                            usage_valid = _is_valid_stream_usage(usage)
                            choices = data.get("choices")
                            if not isinstance(choices, list):
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return
                            if not choices:
                                if not usage_valid:
                                    stream_upstream_error = True
                                    yield StreamEvent(
                                        kind="error",
                                        status=502,
                                        message="Chat completion streaming API returned malformed data.",
                                    )
                                    return
                                captured_usage = dict(usage)
                                continue
                            first = choices[0]
                            if not isinstance(first, dict):
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return
                            delta = first.get("delta")
                            if delta is None:
                                delta = {}
                            elif not isinstance(delta, dict):
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return
                            if usage_valid:
                                captured_usage = dict(usage)
                            content = delta.get("content")
                            if content is None:
                                continue
                            if not isinstance(content, str):
                                stream_upstream_error = True
                                yield StreamEvent(
                                    kind="error",
                                    status=502,
                                    message="Chat completion streaming API returned malformed data.",
                                )
                                return
                            if content:
                                yield StreamEvent(kind="delta", text=content)
            except httpx.HTTPError:
                stream_upstream_error = True
                yield StreamEvent(
                    kind="error",
                    status=503,
                    message="Chat completion streaming service is unavailable.",
                )
                return

            if not saw_done:
                stream_upstream_error = True
                yield StreamEvent(
                    kind="error",
                    status=502,
                    message="Chat completion streaming API ended unexpectedly.",
                )
                return
            app_metrics.observe_upstream(
                "generate_stream", "success", time.perf_counter() - stream_start
            )
            stream_recorded = True
            yield StreamEvent(kind="done", model=resolved_model, usage=captured_usage)
        except (asyncio.CancelledError, GeneratorExit):
            # Consumer cancellation / early close is neither an upstream
            # success nor an upstream error: record nothing for this attempt.
            stream_cancelled = True
            raise
        finally:
            if stream_attempted and not stream_recorded and (
                not stream_cancelled or stream_upstream_error
            ):
                app_metrics.observe_upstream(
                    "generate_stream", "error", time.perf_counter() - stream_start
                )

    async def describe_image(self, filename: str, content: bytes, mime_type: str) -> str:
        if self._settings.generation_mode == "demo":
            raise DemoModeUnsupportedError(
                "Image description is not available in demo mode. "
                "Upload text documents or configure an LLM API key."
            )
        if not self._settings.llm_api_key:
            raise MissingApiKeyError(
                "LLM API key is not configured. Set LLM_API_KEY with LLM_CHAT_URL or OPENCODE_GO_KEY for OpenCode endpoints."
            )

        b64 = base64.b64encode(content).decode("ascii")
        data_uri = f"data:{mime_type};base64,{b64}"
        prompt = (
            f"Analyze the image '{filename}' thoroughly for a Retrieval-Augmented Generation knowledge base. "
            "Provide a rich, factual description in English covering: "
            "1) Main subjects, people, animals, characters, or landmarks; "
            "2) Expressions, actions, composition, colors, and setting; "
            "3) Exact verbatim transcription of ALL visible text, labels, watermarks, or captions (if any). "
            "Be concise, objective, and do not invent details not present in the image."
        )
        payload = {
            "model": self._settings.text_model,
            "messages": [
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": prompt},
                        {"type": "image_url", "image_url": {"url": data_uri}},
                    ],
                }
            ],
            "temperature": 0.1,
        }

        describe_start = time.perf_counter()
        try:
            async with self._client_scope() as client:
                data = await self._post_json(
                    client,
                    self._settings.chat_url,
                    self._settings.llm_api_key,
                    payload,
                    timeout=self._settings.llm_timeout_seconds,
                )

            choices = data.get("choices")
            if not isinstance(choices, list) or not choices:
                raise UpstreamApiError(502, "Vision API returned no choices.")
            first = choices[0]
            if not isinstance(first, dict) or not isinstance(first.get("message"), dict):
                raise UpstreamApiError(502, "Vision API returned a malformed choice.")
            content = first["message"].get("content")
            if not isinstance(content, str) or not content.strip():
                raise UpstreamApiError(502, "Vision API returned an empty image description.")
        except UpstreamApiError:
            app_metrics.observe_upstream(
                "image_describe", "error", time.perf_counter() - describe_start
            )
            raise
        app_metrics.observe_upstream(
            "image_describe", "success", time.perf_counter() - describe_start
        )
        return content.strip()

    async def _post_json(
        self,
        client: httpx.AsyncClient,
        url: str,
        api_key: str,
        payload: dict[str, Any],
        timeout: float,
    ) -> dict[str, Any]:
        headers = {
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "User-Agent": "hybrid-rag-ai-python/0.1",
            "x-opencode-session": self._session_id,
        }
        try:
            response = await client.post(url, headers=headers, json=payload, timeout=timeout)
        except httpx.HTTPError as exc:
            raise UpstreamApiError(502, self._settings.sanitize(f"Upstream request failed: {exc}")) from exc

        if response.status_code >= 400:
            detail = self._extract_error_detail(response)
            raise UpstreamApiError(response.status_code, self._settings.sanitize(detail))

        try:
            data = response.json()
        except ValueError as exc:
            raise UpstreamApiError(502, "Upstream API returned invalid JSON.") from exc
        if not isinstance(data, dict):
            raise UpstreamApiError(502, "Upstream API returned a non-object JSON response.")
        return data

    @staticmethod
    def _extract_error_detail(response: httpx.Response) -> str:
        try:
            body = response.json()
            if isinstance(body, dict):
                err = body.get("error")
                if isinstance(err, dict) and err.get("message"):
                    return str(err["message"])
                if isinstance(err, str):
                    return err
                if body.get("detail"):
                    return str(body["detail"])
        except ValueError:
            pass
        return response.text[:400] or f"Upstream API error (HTTP {response.status_code})"
