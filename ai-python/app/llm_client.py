from __future__ import annotations

import base64
import os
import uuid
from dataclasses import dataclass
from typing import Any

import httpx

from app.config import Settings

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


@dataclass(frozen=True)
class GenerateResult:
    answer: str
    model: str
    usage: dict[str, Any] | None


class LlmClient:
    def __init__(self, settings: Settings, session_id: str | None = None) -> None:
        self._settings = settings
        self._session_id = (
            session_id
            or os.getenv("OPENCODE_SESSION_ID", "").strip()
            or f"ragv2-{uuid.uuid4().hex[:12]}"
        )

    async def embed(self, texts: list[str]) -> EmbedResult:
        if not self._settings.embedding_api_key:
            raise MissingApiKeyError(
                "Embedding API key is not configured. Set OPENCODE_GO_KEY or EMBEDDING_API_KEY in .env."
            )
        if not texts:
            return EmbedResult(vectors=[], model=self._settings.embedding_model, dim=0)

        all_vectors: list[list[float]] = []
        resolved_model = self._settings.embedding_model
        batch_size = max(1, self._settings.embed_batch_size)

        async with httpx.AsyncClient(timeout=self._settings.timeout_seconds) as client:
            for start in range(0, len(texts), batch_size):
                batch = texts[start : start + batch_size]
                payload = {
                    "model": self._settings.embedding_model,
                    "input": batch,
                }
                data = await self._post_json(
                    client,
                    self._settings.embedding_url,
                    self._settings.embedding_api_key,
                    payload,
                )
                resolved_model = str(data.get("model") or resolved_model)
                items = sorted(data.get("data", []), key=lambda item: item.get("index", 0))
                if len(items) != len(batch):
                    raise UpstreamApiError(
                        502,
                        f"Embedding API returned {len(items)} vectors for {len(batch)} inputs.",
                    )
                for item in items:
                    all_vectors.append([float(v) for v in item["embedding"]])

        dim = len(all_vectors[0]) if all_vectors else 0
        return EmbedResult(vectors=all_vectors, model=resolved_model, dim=dim)

    async def generate(self, question: str, chunks: list[ChunkInput]) -> GenerateResult:
        if not self._settings.llm_api_key:
            raise MissingApiKeyError(
                "LLM API key is not configured. Set OPENCODE_GO_KEY or LLM_API_KEY in .env."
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

        async with httpx.AsyncClient(timeout=self._settings.timeout_seconds) as client:
            data = await self._post_json(
                client,
                self._settings.chat_url,
                self._settings.llm_api_key,
                payload,
            )

        choices = data.get("choices") or []
        if not choices:
            raise UpstreamApiError(502, "Chat completion API returned no choices.")
        content = (choices[0].get("message") or {}).get("content") or ""
        return GenerateResult(
            answer=str(content).strip(),
            model=str(data.get("model") or self._settings.text_model),
            usage=data.get("usage"),
        )

    async def describe_image(self, filename: str, content: bytes, mime_type: str) -> str:
        if not self._settings.llm_api_key:
            raise MissingApiKeyError(
                "LLM API key is not configured. Set OPENCODE_GO_KEY or LLM_API_KEY in .env."
            )

        b64 = base64.b64encode(content).decode("ascii")
        data_uri = f"data:{mime_type};base64,{b64}"
        prompt = (
            f"Analyze the image '{filename}' thoroughly for a Retrieval-Augmented Generation knowledge base. "
            "Provide a rich, factual description in Portuguese covering: "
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

        async with httpx.AsyncClient(timeout=self._settings.timeout_seconds) as client:
            data = await self._post_json(
                client,
                self._settings.chat_url,
                self._settings.llm_api_key,
                payload,
            )

        choices = data.get("choices") or []
        if not choices:
            raise UpstreamApiError(502, "Vision API returned no choices.")
        text = str((choices[0].get("message") or {}).get("content") or "").strip()
        if not text:
            raise UpstreamApiError(502, "Vision API returned an empty image description.")
        return text

    async def _post_json(
        self,
        client: httpx.AsyncClient,
        url: str,
        api_key: str,
        payload: dict[str, Any],
    ) -> dict[str, Any]:
        headers = {
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "User-Agent": "hybrid-rag-ai-python/0.1",
            "x-opencode-session": self._session_id,
        }
        try:
            response = await client.post(url, headers=headers, json=payload)
        except httpx.HTTPError as exc:
            raise UpstreamApiError(502, self._settings.sanitize(f"Upstream request failed: {exc}")) from exc

        if response.status_code >= 400:
            detail = self._extract_error_detail(response)
            raise UpstreamApiError(response.status_code, self._settings.sanitize(detail))

        try:
            return response.json()
        except ValueError as exc:
            raise UpstreamApiError(502, "Upstream API returned invalid JSON.") from exc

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
