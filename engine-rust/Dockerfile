FROM rust:1.85-slim AS builder

WORKDIR /app

COPY Cargo.toml Cargo.lock ./
RUN mkdir src \
    && echo "pub fn _stub() {}" > src/lib.rs \
    && echo "fn main() {}" > src/main.rs \
    && cargo build --release --locked \
    && rm -rf src

COPY src ./src
RUN touch src/lib.rs src/main.rs && cargo build --release --locked

FROM debian:bookworm-slim

ARG RAGV2_VERSION=0.2.0
ARG RAGV2_SOURCE_URL=https://github.com/fareloj/hybrid-rag-engine-v2

LABEL org.opencontainers.image.title="hybrid-rag-engine-v2-engine-rust" \
      org.opencontainers.image.description="Hybrid RAG Engine v2 Rust engine: Unicode chunker and hybrid Cosine + BM25 + RRF search service (Axum)" \
      org.opencontainers.image.source="${RAGV2_SOURCE_URL}" \
      org.opencontainers.image.version="${RAGV2_VERSION}" \
      org.opencontainers.image.licenses="MIT"

RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app

COPY --from=builder /app/target/release/engine-rust /usr/local/bin/engine-rust

ENV PORT=8002
ENV INDEX_STORAGE_PATH=/data/index.json
EXPOSE 8002

CMD ["engine-rust"]
