FROM rust:1.85-slim AS builder

WORKDIR /app

COPY Cargo.toml ./
RUN mkdir src \
    && echo "pub fn _stub() {}" > src/lib.rs \
    && echo "fn main() {}" > src/main.rs \
    && cargo build --release \
    && rm -rf src

COPY src ./src
COPY tests ./tests
RUN touch src/lib.rs src/main.rs && cargo build --release

FROM debian:bookworm-slim

RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app

COPY --from=builder /app/target/release/engine-rust /usr/local/bin/engine-rust

ENV PORT=8002
ENV INDEX_STORAGE_PATH=/data/index.json
EXPOSE 8002

CMD ["engine-rust"]
