# RAGv2 — Hybrid 3-Service RAG (Java + Python + Rust)

Sistema RAG poliglota construído do zero (sem frameworks caixa-preta) onde cada linguagem faz o papel em que brilha:

```text
Browser / REST Client
        │
        ▼ (HTTP :8080, apenas gateway publicado)
┌─────────────────────────────────────────────────┐
│  gateway-java  (Java 21/25 + Spring Boot + H2)  │
│  - API /v1 + API legada /api + UI Web (/)       │
│  - Metadados em H2 (volume gateway_data)        │
│  - Orquestração, auth, limites e Problem Details│
└───────────┬─────────────────────────┬───────────┘
            │ HTTP/JSON (rede interna)│ HTTP/JSON (rede interna)
            ▼ (:8001)                 ▼ (:8002)
┌───────────────────────────┐  ┌──────────────────────────────┐
│  ai-python (FastAPI + uv) │  │  engine-rust (Rust + Axum)   │
│  - Parsing PDF / MD / TXT │  │  - Chunker Unicode com       │
│    e imagens (externo)    │  │    overlap e quebra natural  │
│  - Embeddings em lote     │  │  - Cosseno exato + BM25 +    │
│  - Demo offline (384d +   │  │    RRF + persistência em     │
│    resposta extrativa)    │  │    disco (volume rust_index) │
│  - Geração com citações   │  └──────────────────────────────┘
│    [1], [2] via API       │
└───────────────────────────┘
```

## Quickstart em 5 minutos (Docker, sem `.env`)

Pré-requisito: Docker Desktop/Engine com Docker Compose v2.

### 1. Suba a stack

**Opção A — imagens de release do GHCR (requer imagens publicadas).** O workflow [`.github/workflows/release.yml`](.github/workflows/release.yml) publica as 3 imagens multi-arch (`linux/amd64` e `linux/arm64`) em `ghcr.io/<owner>/ragv2-{gateway-java,ai-python,engine-rust}` a cada tag `v*`, usando o owner em minúsculas (como o GHCR exige) e as tags `<versão sem v>` e `sha-<7>`. Não há imagens pré-publicadas neste repositório: publique uma tag no seu fork/repo e torne os packages públicos no GHCR para pull anônimo (se ficarem privados, faça `docker login ghcr.io` antes).

O [`compose.yaml`](compose.yaml) usa `image: ${RAGV2_IMAGE_PREFIX:-ghcr.io/OWNER}/ragv2-...`: `OWNER` é um placeholder e o valor padrão **não** puxa imagens. Informe seu owner via `RAGV2_IMAGE_PREFIX=ghcr.io/<seu-owner>` (e `RAGV2_VERSION=<versão sem v>` se a tag não for `v0.1.0`):

```bash
# Bash/Linux/macOS/Git Bash
RAGV2_IMAGE_PREFIX=ghcr.io/alice docker compose up -d --wait
```

```powershell
# PowerShell
$env:RAGV2_IMAGE_PREFIX='ghcr.io/alice'; docker compose up -d --wait
```

**Opção B — fallback dev local (sem registry, sempre disponível).** Enquanto não houver imagens publicadas no seu owner, o caminho garantido é compilar o código localmente, sem `.env`:

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d --build --wait
```

Sem `.env` e sem chaves, `AI_MODE=auto` sobe em **modo demo** (embedding determinístico de 384 dimensões + resposta extrativa, sem rede). Somente o `gateway-java` publica porta, em `127.0.0.1:8080` por padrão; `ai-python` (`8001`) e `engine-rust` (`8002`) ficam apenas na rede interna.

### 2. Verifique a saúde

```bash
curl http://localhost:8080/healthz
# {"status":"ok"}

curl http://localhost:8080/v1/health
# {"status":"ok","documents":0,"chunks":0}
```

- Interface web: **http://localhost:8080**
- Contrato OpenAPI 3.1.1: **http://localhost:8080/v1/openapi.yaml**

### 3. Ingira texto via JSON

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -H "Content-Type: application/json" \
  -d '{"text":"Garantia: 12 meses para todos os produtos.","filename":"faq.md","doc_id":"faq"}'
# 201 {"doc_id":"faq","filename":"faq.md","status":"ready","chunks":1,"created":true}
```

Repetir com o mesmo `doc_id` faz upsert seguro (`200`, `created:false`); se o novo conteúdo falhar no meio do pipeline, o documento READY anterior é preservado. Também é possível ingerir arquivo via multipart (`.pdf`, `.md`, `.txt`, `.png`, `.jpg`, `.jpeg`, `.webp`):

```bash
curl -X POST http://localhost:8080/v1/ingest \
  -F "file=@README.md" \
  -F "doc_id=readme"
```

### 4. Consulte

```bash
curl -X POST http://localhost:8080/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question":"Qual o prazo de garantia?","top_k":5,"mode":"hybrid"}'
```

Resposta: `{answer, model, mode, sources:[{citation_id, doc_id, filename, chunk_index, snippet, score}]}`. Sem documentos ou zero hits retorna `200` com resposta de fallback e `sources: []`.

Gerencie documentos em `GET /v1/documents`, `GET /v1/documents/{doc_id}` e `DELETE /v1/documents/{doc_id}` (`204`; `404` se não existir).

> **Windows/PowerShell:** no PowerShell 5.1 `curl` é alias de `Invoke-WebRequest`; use `curl.exe` ou `Invoke-RestMethod`. Os scripts `scripts/smoke.ps1` (Windows) e `scripts/smoke.sh` (Linux/macOS/Git Bash) testam o fluxo completo de ingestão, consulta e remoção.

## Modo demo vs IA real (`.env`)

O `.env` é **opcional**. O [`compose.yaml`](compose.yaml) interpola explicitamente as variáveis de provedor, então copiar [`.env.example`](.env.example) para `.env` sem alterar nada mantém a configuração da aplicação em modo demo pronto. Isso **não** define o prefixo das imagens de release: `RAGV2_IMAGE_PREFIX` fica independente do `.env.example` copiado e o padrão do compose continua sendo o placeholder `ghcr.io/OWNER`; para puxar imagens do GHCR defina `RAGV2_IMAGE_PREFIX=ghcr.io/<seu-owner>` no shell ou descomente essa variável no `.env`, ou use o fallback dev com `compose.dev.yaml`.

- **Demo (`AI_MODE=auto` sem chaves, ou `AI_MODE=demo`):** embeddings determinísticos normalizados de 384 dimensões (`demo-embedding-384`) e resposta extrativa citando trechos com `[n]`, prefixada por `[DEMO extrativo, sem LLM]`, modelo `demo-extractive`. Nenhuma chamada de rede é feita. Imagens não são suportadas no demo: o `ai-python` (`/parse`) responde `501` explícito, o que no `/v1/ingest` do gateway aparece como `502 upstream_unavailable` (a API legada preserva o `501`). A UI mostra a pill `Python AI: DEMO (extrativo)`.
- **IA real (`AI_MODE=auto` com alguma chave, ou `AI_MODE=external`):** `auto` escolhe `external` assim que qualquer chave de provedor estiver definida; `external` sem chave retorna `503` (não há fallback silencioso). Copie `.env.example` para `.env`, descomente **um** bloco de provedor e reinicie com o mesmo comando de subida usado (incluindo `-f compose.dev.yaml` se optou pelo fallback dev):
  - **OpenCode Go:** `OPENCODE_GO_KEY`, `ENDPOINT_OPENCODE`, `ENDPOINT_TEXT_OPENCODE`, `EMBEDDING`, `TEXT_MODEL`
  - **Genérico OpenAI-compatible (OpenAI, Gemini, OpenRouter, Groq):** `LLM_API_KEY`, `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_API_KEY`, `EMBEDDING_URL`, `EMBEDDING_MODEL` (variáveis genéricas têm precedência sobre `OPENCODE_*`)
  - **Ollama local:** não vem embutido; rode separadamente e aponte `LLM_CHAT_URL`/`EMBEDDING_URL` (ex.: `http://host.docker.internal:11434/v1/...`). O cliente exige um `LLM_API_KEY` não vazio (ex.: `ollama`) para selecionar o modo externo.

Ajustes opcionais: `EMBED_BATCH_SIZE` (padrão `32`), `CHUNK_SIZE` (`800`), `CHUNK_OVERLAP` (`120`).

## Expor e proteger (auth)

Por padrão tudo fica em loopback (`GATEWAY_BIND=127.0.0.1`, `RAG_EXPOSURE` recebe esse valor no compose). Para expor em outra interface, use uma chave válida (32–256 caracteres, sem espaços/controle):

```bash
GATEWAY_BIND=0.0.0.0 RAG_API_KEY=$(openssl rand -hex 32) docker compose up -d --wait
```

No PowerShell, defina `$env:GATEWAY_BIND="0.0.0.0"` e `$env:RAG_API_KEY="..."` antes de subir, ou coloque as variáveis no `.env` (nunca comite `.env`). Com a chave configurada, envie `Authorization: Bearer <chave>` (principal) ou `X-API-Key: <chave>`:

```bash
curl -H "Authorization: Bearer $RAG_API_KEY" http://localhost:8080/v1/documents
```

Regras de segurança (fail-closed):

- `RAG_AUTH_MODE=auto` (padrão): em loopback, sem chave não exige auth; havendo qualquer chave, exige; exposição não-loopback (ex.: `GATEWAY_BIND=0.0.0.0`) **sem chave válida falha no startup**. `api_key` exige sempre; `off` desabilita explicitamente (apenas dev confiável).
- `RAG_API_KEY_PREVIOUS` aceita a chave anterior durante rotação; remova-a depois de migrar os clientes.
- Em exposição local, o gateway valida `Host` contra `RAG_ALLOWED_HOSTS` (padrão `localhost,127.0.0.1,[::1],gateway-java,host.docker.internal`) e `Origin` (quando presente) contra a mesma origem; não há headers CORS. Exposição pública deve ficar atrás de proxy reverso com TLS.
- Chaves nunca são aceitas em query string; respostas de erro e `/api/health` são sanitizadas (sem URLs internas, stack traces ou modelos). Endpoints públicos: `/healthz`, `/v1/health`, `/v1/openapi.yaml`, `/api/health` e a UI estática (`/`, `/app.js`, `/styles.css`).
- `RAG_API_KEY` é injetada apenas no `gateway-java`, nunca no `ai-python`.
- A UI guarda a chave apenas em `sessionStorage` da aba e a envia no header `Authorization: Bearer`; ela não aparece em URL nem em logs.

## Endpoints `/v1` vs `/api` legado/UI

| Área | Endpoints | Observações |
| --- | --- | --- |
| **`/v1` (novo contrato público)** | `GET /v1/health`, `POST /v1/ingest` (JSON ou multipart), `POST /v1/query`, `GET /v1/documents`, `GET/DELETE /v1/documents/{doc_id}`, `GET /v1/openapi.yaml` | JSON `snake_case`, validação estrita (campos desconhecidos, incluindo `url`/`callback_url`, retornam `400`), erros RFC 9457 `application/problem+json` (`type/title/status/detail/code/request_id/instance`), `X-Request-Id` ecoado, headers `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`. Contrato completo em `/v1/openapi.yaml`. |
| **`/api` (legado/UI)** | `GET /api/health`, `GET /api/documents`, `POST /api/documents` (multipart), `DELETE /api/documents/{docId}` (sempre `204`), `POST /api/query` | Mantido por compatibilidade e usado pela UI web. Status em maiúsculas, `error_message` exposto, respostas de erro preservam `detail`/`service`. Para novas integrações, prefira `/v1`. |

Códigos de erro de `/v1`: `400 validation_error`, `401 unauthorized` (com `WWW-Authenticate: Bearer realm="ragv2"`), `403 forbidden_host`/`forbidden_origin`, `404 not_found`, `405 method_not_allowed`, `409 conflict` (dimensão de embedding divergente), `413 payload_too_large`, `415 unsupported_media_type`, `422 unprocessable_entity`, `429 rate_limited` (+`Retry-After`), `502 upstream_unavailable`, `503 service_unavailable` (+`Retry-After`). Detalhes de provedor, stack traces, SQL e URLs internos não são expostos.

## Limitações do modo demo e limites

- **Embeddings demo têm 384 dimensões** (hash determinístico de tokens), não são um modelo semântico de produção; as respostas são extrativas (recortes dos trechos mais relevantes), não geradas por LLM. Imagens exigem provedor externo (no demo o `ai-python` retorna `501`; via `/v1/ingest` aparece `502 upstream_unavailable`).
- O índice persiste a dimensão do embedding no volume `rust_index_data` (e os metadados em `gateway_data`). Trocar demo ↔ externo, trocar de provedor com dimensão diferente (ex.: Gemini) ou reutilizar volumes antigos resulta em `409 conflict` (`Embedding dimension mismatch`). Para recomeçar do zero, remova os dois volumes com `docker compose down -v` (isso apaga documentos e índice) e suba de novo.
- **Limites:** arquivo/texto ≤ 20 MiB (multipart ≤ 25 MiB; JSON de ingestão ≤ 21 MiB), ≤ 1000 chunks por documento (`RAG_MAX_CHUNKS_PER_DOC`, excedente → `413`), `question` ≤ 4000 caracteres, JSON de consulta/controle ≤ 64 KiB, `doc_ids` ≤ 100 (cada ≤ 64 chars), `doc_id` `^[A-Za-z0-9._-]{1,64}$` (rejeita `.`/`..`), `top_k` limitado a `1..20` (clamp, não erro). Extensões/tipos validados por extensão + magic bytes (PDF, PNG, JPEG, WebP) e texto UTF-8 sem NUL.
- **Concorrência e rate limits:** 1 ingestão simultânea por padrão (`RAG_MAX_CONCURRENT_INGESTS`; ocupado → `503` + `Retry-After: 1`); token buckets em memória por cliente: query 60/min, ingestão 10/min, falhas de auth 30/min (`RAG_RATE_LIMIT_*_PER_MINUTE`). Todos os limites são configuráveis via variáveis em `.env.example`.
- **Single-tenant:** uma única `RAG_API_KEY` dá acesso a todos os documentos; `doc_ids` é apenas filtro de busca, não autorização. Não há isolamento multi-usuário no MVP.
- Sem busca por URL, webhook ou callback nesta versão (campos desconhecidos são rejeitados).

## Backup e restore dos volumes

Os dados ficam em dois volumes nomeados que precisam ser **backupados e restaurados juntos** (metadados H2 + índice Rust):

- `gateway_data` → `/data` no `gateway-java` (H2)
- `rust_index_data` → `/data` no `engine-rust` (`index.json`)

Com o projeto `ragv2` na pasta atual, os nomes usuais são `ragv2_gateway_data` e `ragv2_rust_index_data` (o Compose prefixa os volumes lógicos `gateway_data`/`rust_index_data` com o project name). Confirme com `docker volume ls --filter name=ragv2`; se mudar o project name (ex.: `-p` ou `COMPOSE_PROJECT_NAME`), o prefixo muda junto (`docker compose config --volumes` lista apenas os nomes lógicos, sem o prefixo).

Backup consistente (com a stack parada):

```bash
docker compose stop

docker run --rm \
  -v ragv2_gateway_data:/data \
  -v "$PWD":/backup \
  alpine tar czf /backup/ragv2-gateway-data.tgz -C /data .

docker run --rm \
  -v ragv2_rust_index_data:/data \
  -v "$PWD":/backup \
  alpine tar czf /backup/ragv2-rust-index-data.tgz -C /data .

docker compose start
```

Restore (substitui o conteúdo atual dos volumes):

```bash
docker compose stop

docker run --rm -v ragv2_gateway_data:/data -v "$PWD":/backup \
  alpine sh -c "tar xzf /backup/ragv2-gateway-data.tgz -C /data"

docker run --rm -v ragv2_rust_index_data:/data -v "$PWD":/backup \
  alpine sh -c "tar xzf /backup/ragv2-rust-index-data.tgz -C /data"

docker compose start
```

No PowerShell, troque `"$PWD"` por `"${PWD}"` (e ajuste os nomes dos volumes se usou outro project name). Guarde os backups fora do repositório e nunca copie `.env` para lugares públicos.

## Segurança e operação

- Nunca comite `.env` (já ignorado pelo `.gitignore`); use `RAG_API_KEY` forte e exclusiva, e remova chaves antigas de `RAG_API_KEY_PREVIOUS` após a rotação.
- Apenas o gateway publica porta; `ai-python` e `engine-rust` usam `expose` interno. Containers rodam com `restart: unless-stopped`, `pull_policy: missing`, `security_opt: [no-new-privileges:true]`, healthchecks com `start_period`, logs rotacionados (`json-file`, 10 MB × 3) e limites de CPU/memória configuráveis (`*_CPUS`, `*_MEMORY_LIMIT`).
- Não há CORS; para exposição pública, use proxy reverso com TLS e mantenha o gateway protegido por chave. O gateway falha fechado ao iniciar exposto sem chave válida.

## Rodando testes e desenvolvimento

```bash
# Python (ai-python)
cd ai-python
OPENCODE_SESSION_ID= UV_OFFLINE=1 uv run --frozen pytest -v

# Java (gateway-java) — no Windows:
cd gateway-java
.\mvnw.cmd test
# Em Linux/macOS (runner de CI com Maven instalado):
mvn -B test

# Rust (engine-rust)
cd engine-rust
cargo test --locked
```

Sem Rust local, o fallback via Docker é (baixa os crates a cada execução, a menos que você monte um cache ou use `--offline`):

```bash
# Bash/Linux/macOS/Git Bash
docker run --rm -v "$PWD/engine-rust:/app" -w /app rust:1.85-slim cargo test --locked
```

```powershell
# PowerShell
docker run --rm -v "${PWD}\engine-rust:/app" -w /app rust:1.85-slim cargo test --locked
```

O workflow `.github/workflows/ci.yml` roda as três suítes, valida `compose.yaml`/`compose.dev.yaml` sem `.env` e executa um smoke E2E com build local em modo demo. Tags `v*` disparam `.github/workflows/release.yml`, que publica as três imagens multi-arch no GHCR.

### API legada `/api` (UI e compatibilidade)

```bash
# Health agregado (sanitizado)
curl http://localhost:8080/api/health

# Upload de documento (.pdf, .md, .txt, .png, .jpg, .jpeg, .webp)
curl -X POST http://localhost:8080/api/documents -F "file=@README.md"

# Consulta híbrida (Cosine + BM25 + RRF)
curl -X POST http://localhost:8080/api/query \
  -H "Content-Type: application/json" \
  -d '{"question":"Qual o papel do Rust nessa arquitetura?","top_k":5,"mode":"hybrid"}'
```

Quando `RAG_API_KEY` estiver configurada, adicione `-H "Authorization: Bearer $RAG_API_KEY"` (ou informe a chave no campo **API key** da UI).

## Licença

Distribuído sob a licença MIT. Veja [LICENSE](LICENSE).
