# syntax=docker/dockerfile:1.7
FROM python:3.12-slim

ARG TARGETARCH
ARG RAGV2_VERSION=0.3.0
ARG RAGV2_SOURCE_URL=https://github.com/fareloj/hybrid-rag-engine-v2

LABEL org.opencontainers.image.title="hybrid-rag-engine-v2-ai-python" \
      org.opencontainers.image.description="Hybrid RAG Engine v2 AI service: document parsing, embeddings and grounded answer generation (FastAPI)" \
      org.opencontainers.image.source="${RAGV2_SOURCE_URL}" \
      org.opencontainers.image.version="${RAGV2_VERSION}" \
      org.opencontainers.image.licenses="MIT"

WORKDIR /app

COPY --from=ghcr.io/astral-sh/uv:0.13.10 /uv /usr/local/bin/uv

COPY pyproject.toml uv.lock ./
RUN --mount=type=cache,id=uv-${TARGETARCH},target=/root/.cache/uv uv sync --frozen --no-dev --no-install-project

COPY app ./app

RUN groupadd --gid 10001 ragv2 \
    && useradd --uid 10001 --gid 10001 --home-dir /app --no-create-home --shell /usr/sbin/nologin ragv2 \
    && chown -R 10001:10001 /app

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PYTHONPATH=/app
EXPOSE 8001

USER 10001:10001
CMD ["/app/.venv/bin/uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8001", "--no-access-log"]
