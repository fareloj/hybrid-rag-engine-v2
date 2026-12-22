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

## Agent and review workflow (mandatory)

This section supersedes the previous bidirectional cross-model review workflow
(2026-12-22 user direction).

### Models, effort, and invocation routes

- **Implementers / fixers:** **DeepSeek V4.1 Flash** subagents
  (`opencode-go/deepseek-v4.1-flash`, reasoning effort `max`) dispatched via the
  session's native subagent tool. The coordinator (DeepSeek) owns dispatch,
  integration, and validation.
- **Reviewers:** **Muse Ember 1.1** (`opencode-go/muse-ember-1.1#max`) invoked via
  the OpenCode CLI (`opencode run -m "opencode-go/muse-ember-1.1#max" --format json`),
  because native session subagent routing currently only allows DeepSeek.
  Reviewers run read-only (no `--auto`); reuse `--session <id>` / `--continue` for
  scoped re-reviews.
- Never silently fall back to another model or lower reasoning effort. Stop and
  report if `opencode-go/deepseek-v4.1-flash` (`max`) or
  `opencode-go/muse-ember-1.1#max` is unavailable.
- Agents must not dispatch their own subagents/reviewers; tell subagents this
  explicitly in their briefs. The coordinator owns dispatch and evidence.

### Review and adjudication flow

1. **Design and plan review:** coordinator-authored designs/plans are reviewed by
   Muse Ember 1.1 before being presented for implementation. User approval of
   the design/plan is still required before implementation begins.
2. **Implementation review:** DeepSeek-authored work (code, scripts, config,
   docs, tests, fixes) is reviewed by Muse Ember 1.1. Authors never self-approve.
3. **Coordinator adjudicates Ember's review (meta-review):** the coordinator
   reads and verifies every Ember finding against the code, API contracts, and
   tests — filtering false positives and overruling/parking non-material items
   with explicit recorded rulings. Real material findings go back to a DeepSeek
   subagent (original implementer or same-family fixer) for fixes, followed by a
   scoped Ember re-review of the fix diff. Loop until coordinator confirms it
   passes, or escalate unresolved blockers to the user.
4. **Local commit on `main` without push once passed:** when coordinator
   adjudication passes, the relevant full test/validation suites pass, and
   `git diff --check` is clean, the coordinator makes a **local commit directly
   on `main` without asking for per-commit confirmation and without pushing**.
   **Never `git push`**, merge, tag, or publish releases/images without explicit
   user approval. Keep review reports, packages, and rulings in the git-ignored
   `.superpowers/` scratch area.

## Repository guardrails

- **Never read, print, or commit the real `.env`.** Use `.env.example`, shell env vars, or an empty env file for Compose checks.
- **Do not push, merge, tag, publish releases/images, or delete branches/volumes** without explicit user approval.
- **SemVer releases:** existing release tags are immutable — never move or overwrite them (including `v0.1.0`, `v0.2.0`). Backwards-compatible features get a new minor tag; fixes get a new patch tag. Update version defaults, package metadata, OpenAPI version, and docs together.
- Preserve `/v1` and legacy `/api` contracts, existing tests, and demo mode unless a task explicitly changes them. Keep images generic: no model weights in Git/images, no Docker socket mounts, and `RAG_API_KEY` never reaches `ai-python`/Ollama.
- Follow TDD for code/script behavior changes; run the relevant full suites and `git diff --check` before reporting completion.
- Keep task briefs, reports, review packages, and rulings in the git-ignored `.superpowers/` scratch area when using the SDD workflow; do not commit scratch artifacts or secrets.
