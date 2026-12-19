from __future__ import annotations

import hashlib
import math
import re
from collections.abc import Mapping, Sequence
from typing import Any

DEMO_EMBEDDING_DIM = 384
DEMO_EMBEDDING_MODEL = "demo-embedding-384"
DEMO_TEXT_MODEL = "demo-extractive"

DEMO_ANSWER_PREFIX = "[DEMO extrativo, sem LLM] "

_TOKEN_RE = re.compile(r"\w+", re.UNICODE)
_SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?])\s+|\n+")
_MAX_DEMO_CHUNKS = 4
_MAX_SNIPPET_CHARS = 320


def _tokenize(text: str) -> list[str]:
    return _TOKEN_RE.findall(text.lower())


def _token_slot(token: str) -> tuple[int, float]:
    digest = hashlib.blake2b(token.encode("utf-8"), digest_size=8).digest()
    index = int.from_bytes(digest[:4], "big") % DEMO_EMBEDDING_DIM
    sign = 1.0 if digest[4] & 1 else -1.0
    return index, sign


def _embed_one(text: str) -> list[float]:
    vector = [0.0] * DEMO_EMBEDDING_DIM
    tokens = _tokenize(text)
    if tokens:
        counts: dict[str, int] = {}
        for token in tokens:
            counts[token] = counts.get(token, 0) + 1
        for token, count in counts.items():
            index, sign = _token_slot(token)
            vector[index] += sign * (1.0 + math.log(count))

    if not any(vector):
        index, sign = _token_slot(f"\x00{text}")
        vector[index] = sign

    norm = math.sqrt(sum(value * value for value in vector))
    if norm == 0.0:
        vector[0] = 1.0
        norm = 1.0
    return [value / norm for value in vector]


def demo_embed(texts: Sequence[str]) -> list[list[float]]:
    return [_embed_one(text) for text in texts]


def _field(chunk: Any, name: str, default: Any = None) -> Any:
    if isinstance(chunk, Mapping):
        return chunk.get(name, default)
    return getattr(chunk, name, default)


def _split_segments(text: str) -> list[str]:
    return [
        segment.strip()
        for segment in _SENTENCE_SPLIT_RE.split(text)
        if segment and segment.strip()
    ]


def _overlap_score(segment: str, question_tokens: set[str]) -> int:
    if not question_tokens:
        return 0
    return sum(1 for token in _tokenize(segment) if token in question_tokens)


def _clean_snippet(text: str) -> str:
    cleaned = re.sub(r"\s+", " ", text).strip()
    if len(cleaned) > _MAX_SNIPPET_CHARS:
        cleaned = cleaned[: _MAX_SNIPPET_CHARS - 1].rstrip() + "…"
    return cleaned


def _best_snippet(text: str, question_tokens: set[str]) -> str:
    segments = _split_segments(text)
    if not segments:
        return _clean_snippet(text)
    best_index = 0
    best_score = -1
    for index, segment in enumerate(segments):
        score = _overlap_score(segment, question_tokens)
        if score > best_score:
            best_index = index
            best_score = score
    return _clean_snippet(segments[best_index])


def demo_generate(question: str, chunks: Sequence[Any]) -> str:
    question_tokens = set(_tokenize(question))
    indexed_chunks = list(enumerate(chunks))
    if not indexed_chunks:
        return DEMO_ANSWER_PREFIX + "Nenhum trecho disponível."

    scored: list[tuple[int, int, str, Any]] = []
    for position, chunk in indexed_chunks:
        text = str(_field(chunk, "text", "") or "")
        snippet = _best_snippet(text, question_tokens)
        score = _overlap_score(snippet, question_tokens)
        scored.append((score, position, snippet, chunk))

    if len(scored) > _MAX_DEMO_CHUNKS:
        top = sorted(scored, key=lambda item: (-item[0], item[1]))[:_MAX_DEMO_CHUNKS]
        scored = sorted(top, key=lambda item: item[1])

    parts: list[str] = []
    for _, position, snippet, chunk in scored:
        if not snippet:
            continue
        citation_id = _field(chunk, "citation_id", position + 1)
        parts.append(f"{snippet} [{citation_id}]")

    if not parts:
        return DEMO_ANSWER_PREFIX + "Nenhum trecho disponível."
    return DEMO_ANSWER_PREFIX + " ".join(parts)
