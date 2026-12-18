# RAGv2 — Hybrid 3-Service RAG (Java + Python + Rust)

Sistema RAG poliglota construído do zero (sem frameworks caixa-preta) onde cada linguagem faz o papel em que brilha:

```text
Browser / REST Client
        │
        ▼ (HTTP :8080)
┌─────────────────────────────────────────────────┐
│  gateway-java  (Java 21/25 + Spring Boot + H2)  │
│  - REST API + UI Web embutida (/)               │
│  - Metadados em H2 (arquivo)                    │
│  - Orquestração + telemetria de latência        │
└───────────┬─────────────────────────┬───────────┘
            │ HTTP/JSON               │ HTTP/JSON
            ▼ (:8001)                 ▼ (:8002)
┌───────────────────────────┐  ┌──────────────────────────────┐
│  ai-python (FastAPI + uv) │  │  engine-rust (Rust + Axum)   │
│  - Parsing PDF / MD / TXT │  │  - Chunker Unicode com       │
│  - Embeddings em lote     │  │    overlap e quebra natural  │
│  - Geração com citações   │  │  - Cosseno exato + BM25 +    │
│    [1], [2] via API       │  │    RRF + persistência em     │
└───────────────────────────┘  │    disco (atomic snapshot)   │
                               └──────────────────────────────┘
```

## Configuração (`.env`)

O serviço `ai-python` lê nativamente o `.env` na raiz do projeto (nunca comitado):

- Variáveis OpenCode: `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`
- Overrides genéricos (OpenAI, Gemini OpenAI-compat, OpenRouter, Groq, Ollama): `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL`
- Ajuste opcional: `EMBED_BATCH_SIZE` (padrão `32`)

Veja [.env.example](.env.example) para exemplos prontos.

## Como rodar com Docker Compose (recomendado)

1. Inicie o **Docker Desktop**.
2. Na raiz do projeto, execute:

```powershell
docker compose up --build
```

3. Acesse a interface web em: **http://localhost:8080**

## Rodando testes

### Python (`ai-python`)
```powershell
cd ai-python
uv run pytest -v
```

### Java (`gateway-java`)
```powershell
cd gateway-java
.\mvnw.cmd test
```

### Rust (`engine-rust`)
Com `cargo` instalado localmente:
```powershell
cd engine-rust
cargo test
```
Ou via Docker (sem instalar Rust localmente):
```powershell
docker run --rm -v "${PWD}\engine-rust:/app" -w /app rust:1.85-slim cargo test
```

## Exemplos via `curl`

```powershell
# Health agregado dos 3 serviços
curl http://localhost:8080/api/health

# Upload de documento (.pdf, .md, .txt)
curl -X POST http://localhost:8080/api/documents -F "file=@README.md"

# Consulta híbrida (Cosine + BM25 + RRF)
curl -X POST http://localhost:8080/api/query `
  -H "Content-Type: application/json" `
  -d '{"question":"Qual o papel do Rust nessa arquitetura?","top_k":5,"mode":"hybrid"}'
```

## Licença

Distribuído sob a licença MIT. Veja [LICENSE](LICENSE).
