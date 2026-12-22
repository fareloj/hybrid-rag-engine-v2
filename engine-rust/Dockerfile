# syntax=docker/dockerfile:1.7
FROM rust:1.85-slim AS builder

ARG TARGETARCH

WORKDIR /app

COPY Cargo.toml Cargo.lock ./
RUN --mount=type=cache,id=cargo-registry-${TARGETARCH},target=/usr/local/cargo/registry \
    --mount=type=cache,id=cargo-target-${TARGETARCH},target=/cache/target \
    mkdir src \
    && echo "pub fn _stub() {}" > src/lib.rs \
    && echo "fn main() {}" > src/main.rs \
    && CARGO_TARGET_DIR=/cache/target cargo build --release --locked \
    && rm -rf src

COPY src ./src
RUN --mount=type=cache,id=cargo-registry-${TARGETARCH},target=/usr/local/cargo/registry \
    --mount=type=cache,id=cargo-target-${TARGETARCH},target=/cache/target \
    touch src/lib.rs src/main.rs \
    && CARGO_TARGET_DIR=/cache/target cargo build --release --locked \
    && cp /cache/target/release/engine-rust /app/engine-rust-bin

FROM debian:bookworm-slim

ARG RAGV2_VERSION=0.3.1
ARG RAGV2_SOURCE_URL=https://github.com/fareloj/hybrid-rag-engine-v2

LABEL org.opencontainers.image.title="hybrid-rag-engine-v2-engine-rust" \
      org.opencontainers.image.description="Hybrid RAG Engine v2 Rust engine: Unicode chunker and hybrid Cosine + BM25 + RRF search service (Axum)" \
      org.opencontainers.image.source="${RAGV2_SOURCE_URL}" \
      org.opencontainers.image.version="${RAGV2_VERSION}" \
      org.opencontainers.image.licenses="MIT"

RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl tar \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 ragv2 \
    && useradd --uid 10001 --gid 10001 --home-dir /app --no-create-home --shell /usr/sbin/nologin ragv2 \
    && mkdir -p /app /data \
    && chown -R 10001:10001 /app /data
WORKDIR /app

COPY --from=builder --chown=10001:10001 /app/engine-rust-bin /usr/local/bin/engine-rust

ENV PORT=8002
ENV INDEX_STORAGE_PATH=/data/index.json
EXPOSE 8002

USER 10001:10001
CMD ["engine-rust"]
