# AGENTS.md — Hybrid RAG Engine v2

Working rules for AI agents and coordinators contributing to this repository.

## Project context

- Hybrid RAG Engine v2 is a polyglot RAG stack: `gateway-java` (Spring Boot API/UI), `ai-python` (FastAPI parsing/embeddings/generation), and `engine-rust` (Unicode chunker, Cosine + BM25 + RRF index).
- Repository content (code, docs, UI, comments, commits) is in English. License is MIT.
- Authoritative docs: [README](README.md), [docs/USAGE.md](docs/USAGE.md), [docs/BENCHMARKS.md](docs/BENCHMARKS.md), and the design/plan docs under `docs/superpowers/`.

## Current workstream (as of 2026-12-19)

Prioritized improvement fronts (local chat/LLM generation and reindex work are out of scope for now):

1. **Robustness/release quick wins:** Maven retry/backoff and build caching, setup-script/review minors, CI hardening, non-root/read-only containers, SBOM/Trivy, Dependabot/CodeQL.
3. **Product/API phase 2:** asynchronous ingest jobs/polling/idempotency, OpenAI-compatible endpoints or signed webhooks, multi-key/tenant/RBAC, configurable CORS/streaming, search improvements (reranker, weights, metadata filters, pagination).
4. **Observability/operations:** `/metrics`, structured logs with `request_id`, tracing/alerts, automated backup/restore, load/soak tests, Linux/Windows test matrix.

Update this section when the active workstream changes.

## Cross-model workflow (mandatory)

### Models and effort

- Model families: **Muse Ember 1.1** and **DeepSeek V4.1 Flash 1214**.
- Every subagent/agent invocation (design/plan reviewer, implementer, reviewer, fixer) must run on one of these models at **maximum reasoning effort**.
- Before dispatching, verify the exact provider/model IDs and the max-effort variant available in the OpenCode model catalog. Never silently fall back to another model or lower effort; stop and report if the requested configuration is unavailable.

### Agent count and assignment

- The coordinator chooses the number of agents and roles that make sense for each task.
- A 4-agent split (2 DeepSeek + 2 Ember) is only an illustrative example, not a fixed quota. Split work between the two families when parallelism or independence helps; use one family when simpler, while still applying the cross-family review rules below.
- Agents must not dispatch their own subagents/reviewers. The coordinator owns dispatch, evidence collection, and integration.

### Design and plan review (simpler single-reviewer flow)

- Design documents and implementation plans are authored by the coordinator (DeepSeek V4.1 Flash 1214) and reviewed by **one Ember reviewer** (Muse Ember 1.1). A second DeepSeek reviewer is not required for coordinator-authored design/plan text.
- If an Ember agent drafts a design/plan or other artifact, a DeepSeek reviewer reviews it instead.
- User approval of the design/plan is still required before implementation begins.

### Implementation review (mandatory cross-family review)

- **DeepSeek-authored work** (code, scripts, config, docs, tests, or coordinator-authored fixes) must be reviewed by an **Ember reviewer**.
- **Ember-authored work** must be reviewed by a **DeepSeek reviewer**.
- A reviewer must never review or approve work authored by the same model family as itself; authors must never self-approve. Reviewers are independent of implementers.
- Use one or more reviewers per task as the task warrants.
- **Fix loop:** findings go back to the original author, or another implementer of the same model family, and the fix is re-reviewed by the opposite family. Scoped re-reviews verify the findings and check the fix diff for new breakage.
- Final branch validation must cover both families' contributions with cross-family review; the coordinator runs the full validation commands, adjudicates/park rulings explicitly, and records them.

## Repository guardrails

- **Never read, print, or commit the real `.env`.** Use `.env.example`, shell env vars, or an empty env file for Compose checks.
- **Do not push, merge, tag, publish releases/images, or delete branches/volumes** without explicit user approval.
- **SemVer releases:** existing release tags are immutable — never move or overwrite them (including `v0.1.0`, `v0.2.0`). Backwards-compatible features get a new minor tag; fixes get a new patch tag. Update version defaults, package metadata, OpenAPI version, and docs together.
- Preserve `/v1` and legacy `/api` contracts, existing tests, and demo mode unless a task explicitly changes them. Keep images generic: no model weights in Git/images, no Docker socket mounts, and `RAG_API_KEY` never reaches `ai-python`/Ollama.
- Follow TDD for code/script behavior changes; run the relevant full suites and `git diff --check` before reporting completion.
- Keep task briefs, reports, review packages, and rulings in the git-ignored `.superpowers/` scratch area when using the SDD workflow; do not commit scratch artifacts or secrets.
