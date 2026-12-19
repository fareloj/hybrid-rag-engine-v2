# Front 1 — Robustness and Release Quick Wins Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Harden builds, guided setup, containers, CI, and supply chain without changing normal runtime behavior.

**Architecture:** Small reusable shell retry wrapper and static UI helper; paired Bash/PowerShell setup fixes with stub-docker tests; hardened non-root/read-only runtime images and Compose settings; CI/security workflows (Maven retry, Windows setup tests, Trivy/SBOM, CodeQL, Dependabot).

**Tech Stack:** Docker/Buildx, Bash, PowerShell 5.1/7, Spring Boot (Java 21), FastAPI (Python 3.12), Node (static JS test), GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-12-19-improvement-fronts-1-3-4-design.md` (sections 3 and 10)

## Global Constraints

- Repo content, UI, comments, and docs in English. Do not read/print/commit the real `.env`; tests use temporary env files and stub docker.
- Never push, merge, tag, publish images/releases, or delete branches/volumes. Commit locally only until user approves.
- Preserve `/v1` and legacy `/api` contracts, existing tests, demo mode, and RAG_API_KEY isolation (never passed to ai-python/Ollama).
- Do not pull Ollama images/models locally (disk constrained); Ollama hardened-container validation is via CI `ollama-smoke`.
- Follow TDD for script/behavior changes; run focused tests and `git diff --check` per task.
- Cross-model workflow: coordinator owns dispatch; implementers/reviewers must not dispatch subagents; every agent runs Muse Ember 1.1 or DeepSeek V4.1 Flash 1214 at max effort; DeepSeek-authored work reviewed by Ember and Ember-authored work by DeepSeek per `AGENTS.md`.

## Review Focus

- Empty option values (`--mode=`, PowerShell `-Mode " "`) and noninteractive cloud re-runs must never overwrite custom URLs/models or blank env values.
- Missing `docker compose` plugin must fail before any `.env` backup/update; backup files must not be permissive even briefly.
- Existing root-owned named volumes from ≤0.2.0 must have a documented migration path; fresh read-only containers must still write H2/index data and multipart `/tmp`.
- Maven retry script must fail on genuine build errors after exactly the configured attempts and forward arguments/exit status.
- UI health labels must cover all mixed mode pairs (especially Ollama embeddings + cloud generation).

---

### Task 1: Maven retry wrapper and build caches

**Files:**
- Create: `gateway-java/mvn-retry.sh`
- Create: `scripts/test_mvn_retry.sh`
- Modify: `gateway-java/Dockerfile`
- Modify: `ai-python/Dockerfile`
- Modify: `engine-rust/Dockerfile`
- Modify: `.github/workflows/ci.yml` (Java test step only)

**Interfaces:**
- Consumes: existing Maven wrapper-less test commands.
- Produces: `sh gateway-java/mvn-retry.sh <maven args...>` honoring `MVN_RETRY_ATTEMPTS` (default 5, positive integer) and `MVN_RETRY_BASE_DELAY` (default 2 seconds, non-negative integer; reject fractional/negative values, `0` allowed for tests); exits with last Maven status.

- [ ] **Step 1: Write the failing test** `scripts/test_mvn_retry.sh` with a temporary fake `mvn` on `PATH` that records calls and fails until `FAIL_COUNT`:
  - `first_attempt_succeeds`: `FAIL_COUNT=0 sh gateway-java/mvn-retry.sh -q test` exits 0, fake log has 1 line containing `-B -q test`.
  - `third_attempt_succeeds`: `FAIL_COUNT=2 MVN_RETRY_ATTEMPTS=4 MVN_RETRY_BASE_DELAY=0` exits 0, 3 calls.
  - `exhausted_attempts_fail`: `FAIL_COUNT=9 MVN_RETRY_ATTEMPTS=3 MVN_RETRY_BASE_DELAY=0` exits non-zero, 3 calls.
- [ ] **Step 2: Run test to verify it fails:** `bash scripts/test_mvn_retry.sh` → fails because `gateway-java/mvn-retry.sh` is missing.
- [ ] **Step 3: Implement** `gateway-java/mvn-retry.sh` (`#!/bin/sh`, `set -u`; validate positive integer attempts, non-negative integer delay; loop `attempt=1..attempts`, run `mvn -B "$@"`, on failure print attempt/status to stderr, if last attempt exit status, sleep `delay` then integer-double). Make it executable.
- [ ] **Step 4: Update Dockerfiles and CI:**
  - `gateway-java/Dockerfile`: `# syntax=docker/dockerfile:1.7`; `ARG TARGETARCH` in builder stage; `COPY pom.xml mvn-retry.sh ./`; `RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q dependency:go-offline`; `RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q package -DskipTests`.
  - `ai-python/Dockerfile`: add `ARG TARGETARCH` in build stage and cache mount `--mount=type=cache,id=uv-${TARGETARCH},target=/root/.cache/uv` on `uv sync`.
  - `engine-rust/Dockerfile`: `ARG TARGETARCH` in builder; cache mounts `id=cargo-registry-${TARGETARCH},target=/usr/local/cargo/registry` and `id=cargo-target-${TARGETARCH},target=/cache/target`; set `CARGO_TARGET_DIR=/cache/target` on both cargo build steps; after the release build, within the same `RUN`, copy `/cache/target/release/engine-rust` to `/app/engine-rust-bin` (outside the cache mount); runtime `COPY --from=builder /app/engine-rust-bin /usr/local/bin/engine-rust`. (Mounting `/app/target` directly loses the binary because BuildKit cache mounts are not committed into the layer.)
  - `.github/workflows/ci.yml` Java job runs `sh ./mvn-retry.sh test` from `gateway-java` (replace direct `mvn -B test`; keep `mvnw` fallback not needed).
- [ ] **Step 5: Verify:** `bash scripts/test_mvn_retry.sh`, `git diff --check`; in `gateway-java`: `sh ./mvn-retry.sh test` if Maven/network available (or rely on CI; record result).
- [ ] **Step 6: Commit:** `git add gateway-java/mvn-retry.sh gateway-java/Dockerfile ai-python/Dockerfile engine-rust/Dockerfile scripts/test_mvn_retry.sh .github/workflows/ci.yml && git commit -m "build: add Maven retry wrapper and BuildKit caches"`.

---

### Task 2: Bash setup script minor fixes

**Files:**
- Modify: `scripts/setup.sh`
- Modify: `scripts/test_setup.sh`

**Interfaces:**
- Consumes: existing setup options and stub docker harness in `test_setup.sh`.
- Produces: same CLI; new behaviors in design §3.2 (1–5) for Bash.

- [ ] **Step 1: Add failing assertions/cases** in `scripts/test_setup.sh`:
  - Empty `--mode=`, `--embedding-tier=`, `--generation=`, `--provider=`, `--env-file=` fail with the same "requires a value" message as omitted values; empty env file path is not created.
  - Noninteractive cloud preservation: pre-create env with custom `LLM_CHAT_URL=https://custom.example/chat`, `LLM_MODEL=custom-model`, `EMBEDDING_URL=https://custom.example/embed`, `EMBEDDING_MODEL=custom-embed`, key `LLM_API_KEY=...`; run `setup.sh --mode cloud --yes --env-file ... --dry-run`; assert all four custom values preserved. Also test process env overrides existing file and defaults apply when absent.
  - Compose plugin preflight: stub docker returns non-zero for `compose version` (add `DOCKER_STUB_FAIL_COMPOSE_VERSION=1` to stub), run `--mode local --yes --env-file <existing>` without dry-run; exits non-zero, env file bytes unchanged, no `.env.bak.*` created, error mentions Docker Compose plugin.
  - Backup permission: after updating existing env, backup file mode is `600` (`stat -c %a` or `stat -f %Lp` fallback); ideally assert creation under umask (test can only check final mode).
  - `--yes` without mode error matches `No --mode provided; pass --mode cloud or --mode local when using --yes.`; `--help` contains `Do not prompt; requires --mode` wording.
- [ ] **Step 2: Run failing test:** `bash scripts/test_setup.sh` → new assertions fail.
- [ ] **Step 3: Implement** in `scripts/setup.sh`:
  - In `parse_args` after each `--flag=*` assignment, reject empty value with `die "Option --flag requires ..."`.
  - In `configure_cloud` noninteractive branches for `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_URL`, `EMBEDDING_MODEL`: precedence process env → `env_get "$ENV_FILE"` → default (mirror interactive shown values). Keep interactive logic unchanged.
  - In `check_prerequisites` when `DRY_RUN=0`: require `docker compose version >/dev/null 2>&1` else die the exact message in design.
  - In `backup_env`: `(umask 077; cp -- "$file" "$backup")` before optional chmod; ensure backup name chosen before copy.
  - In `usage`: update `--yes` line to `Do not prompt; requires --mode (non-interactive)`; in `main` no-mode+`ASSUME_YES` die with aligned message.
- [ ] **Step 4: Verify:** `bash scripts/test_setup.sh` (record assertion count) and `git diff --check`.
- [ ] **Step 5: Commit:** `git add scripts/setup.sh scripts/test_setup.sh && git commit -m "fix(setup): harden Bash setup options, backups and cloud preservation"`.

---

### Task 3: PowerShell setup script minor fixes and ACLs

**Files:**
- Modify: `scripts/setup.ps1`
- Modify: `scripts/test_setup.ps1`

**Interfaces:**
- Consumes: existing `$script:IsUnix`, stub docker harness, `Set-RestrictedPermissions`.
- Produces: same CLI behavior as Task 2 on PowerShell 5.1/7, plus Windows ACL restriction.

- [ ] **Step 1: Add failing assertions/cases** matching Task 2 semantics:
  - Empty/whitespace `-Mode ""`, `-Generation ""`, `-Provider ""`, `-EnvFile ""` error as missing value (existing mostly present; add regression assertions).
  - Noninteractive cloud preserves existing env custom URLs/models using process env → env file → preset precedence.
  - Stub docker failure for `compose version` causes failure before env creation/backup/update; verify env bytes unchanged and no backup files.
  - Permission assertions: on Unix `(Get-Item $backup).UnixMode`/mode is 600 (guard platform); on Windows `Get-Acl` on new `.env`, backup, and temp update target shows inheritance disabled and only the current user SID allowed (run only on Windows; skip on Unix).
  - `-Yes` without `-Mode` message unchanged/aligned; help usage includes aligned `-Yes` wording.
- [ ] **Step 2: Run failing test:** `pwsh -NoProfile -File scripts/test_setup.ps1` (and `powershell` on Windows if available).
- [ ] **Step 3: Implement** in `scripts/setup.ps1`:
  - Noninteractive cloud precedence identical to Bash (for `LLM_CHAT_URL`, `LLM_MODEL`, `EMBEDDING_URL`, `EMBEDDING_MODEL`).
  - `Test-Prerequisites` when not dry-run runs `docker compose version` (capture exit; `Die` exact message).
  - `New-RestrictedCopy`/`Set-RestrictedPermissions`: on Unix use `sh -c 'umask 077; cp -- "$1" "$2"'` for backups and temp files (or create destination via restricted `sh` then write/copy with mode 600), keeping chmod; on Windows use `[System.IO.File]::GetAccessControl` / `FileSecurity`: `SetAccessRuleProtection($true, $false)`, remove explicit rules, add `FileSystemAccessRule` for `[System.Security.Principal.WindowsIdentity]::GetCurrent().User` with `FullControl`; apply to `.env`, backup, and temp file before writing content where possible (create restricted target, then write).
  - Update usage/help and no-mode `-Yes` wording.
- [ ] **Step 4: Verify:** `pwsh -NoProfile -File scripts/test_setup.ps1`; run Windows PowerShell 5.1 if available; `git diff --check`.
- [ ] **Step 5: Commit:** `git add scripts/setup.ps1 scripts/test_setup.ps1 && git commit -m "fix(setup): harden PowerShell setup options, backups and ACLs"`.

---

### Task 4: Mixed-mode UI labels and health key flags

**Files:**
- Modify: `ai-python/app/config.py`, `ai-python/app/main.py`, `ai-python/tests/test_api.py` (or `test_config.py`)
- Modify: `gateway-java/src/main/java/com/ragv2/gateway/service/RagOrchestrator.java` (`sanitizeAiPythonHealth`)
- Modify: `gateway-java/src/test/java/com/ragv2/gateway/HealthSanitizationTest.java`
- Modify: `gateway-java/src/main/resources/static/app.js`
- Create: `gateway-java/src/main/resources/static/ui-status.js`
- Modify: `gateway-java/src/main/resources/static/index.html` (load `ui-status.js` before `app.js`)
- Create: `scripts/test_ui_status.mjs`
- Modify: `.github/workflows/ci.yml` (run node test in compose-config or java job)

**Interfaces:**
- `Settings` adds properties `llm_api_key_configured -> bool(self.llm_api_key.strip())`, `embedding_api_key_configured -> bool(self.embedding_api_key.strip())`; existing `api_key_configured` remains both.
- `/health` JSON adds `llm_api_key_configured`, `embedding_api_key_configured`; gateway sanitize copies both booleans.
- `ui-status.js` exposes pure `aiStatusLabel({status, mode, embedding_mode, generation_mode, api_key_configured, llm_api_key_configured, embedding_api_key_configured}) -> {label, className}` (`pill-ok|pill-warn|pill-err`); CommonJS export guarded.

- [ ] **Step 1: Write failing tests:**
  - Python test asserts separate key flags for only-LLM-key, only-embedding-key, both, none; `/health` includes fields.
  - Java `HealthSanitizationTest` asserts fields passed/booleans default false.
  - `scripts/test_ui_status.mjs` table-driven Node assertions for all six mode pairs in design §3.2 (correct label + ok/warn class based on relevant key flag), unreachable → offline, fallback behavior; uses `node:assert`.
- [ ] **Step 2: Run failing tests:** `uv run --frozen pytest tests/test_api.py tests/test_config.py -v` from `ai-python`; `mvn -B test -Dtest=HealthSanitizationTest` in `gateway-java` (or `sh ./mvn-retry.sh test -Dtest=HealthSanitizationTest`); `node scripts/test_ui_status.mjs` → new failures.
- [ ] **Step 3: Implement** Python properties/health fields, gateway sanitize fields, `ui-status.js`; replace `app.js` health label branch with `RagUiStatus.aiStatusLabel` using fields (fallback `api_key_configured`/mode when flags missing); add `<script src="ui-status.js"></script>` before `app.js`; add CI node test step.
- [ ] **Step 4: Verify** above commands + `node --check gateway-java/src/main/resources/static/app.js gateway-java/src/main/resources/static/ui-status.js` + `git diff --check`.
- [ ] **Step 5: Commit:** `git add ... && git commit -m "fix(ui): label mixed AI provider modes accurately"`.

---

### Task 5: Hardened non-root/read-only containers

**Files:**
- Modify: `gateway-java/Dockerfile`, `ai-python/Dockerfile`, `engine-rust/Dockerfile`
- Modify: `compose.yaml`, `compose.ollama.yaml`
- Modify: `.github/workflows/ci.yml` (smoke/ollama assertions)
- Modify: `docs/USAGE.md` (upgrade ownership note + container hardening)

**Interfaces:**
- Consumes: existing Compose services, volumes, healthchecks, smoke scripts.
- Produces: all app images run uid/gid 10001; Compose services read-only with tmpfs `/tmp`; migration instructions.

- [ ] **Step 1: Write failing CI assertions** in `.github/workflows/ci.yml` smoke job (before cleanup) for non-root/read-only:
  - `docker compose ... exec -T gateway-java id -u` equals `10001`; same for `ai-python`, `engine-rust`.
  - `docker inspect -f '{{.HostConfig.ReadonlyRootfs}}' "$(docker compose ... ps -q <svc>)"` equals `true` for three services.
  - Existing smoke already verifies ingest/query/documents writes; keep after assertions.
  - Add ollama-smoke sanity that the ollama container is read-only and `ollama-pull` profile still succeeds under hardening (CI is validation gate; do not run locally).
- [ ] **Step 2: Run compose config locally:** `docker compose -f compose.yaml config -q`, `-f compose.ollama.yaml config -q`, `--profile pull config -q` (use temp empty env or no `.env` access; never read real `.env`). The new assertions cannot pass until implementation.
- [ ] **Step 3: Implement Dockerfile/compose changes** exactly per design §3.4:
  - gateway alpine: add group/user 10001, `/app` and `/data` ownership, `USER 10001:10001`.
  - ai-python: create user 10001, chown `/app`, `ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PYTHONPATH=/app`, `CMD ["/app/.venv/bin/uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8001"]`, `USER 10001:10001`.
  - engine-rust runtime: install `ca-certificates curl tar`, create user/group 10001 and own `/app`/`/data`, `USER 10001:10001`.
  - Compose app services add `read_only: true`, `tmpfs: ["/tmp:rw,noexec,nosuid,size=128m"]`, `cap_drop: ["ALL"]`; Ollama overlay hardening per design incl. `ollama-pull` tmpfs `/tmp` and `/root/.ollama`.
  - Document one-time ownership fix for ≤0.2.0 volumes in `docs/USAGE.md` (without `down -v`) and read-only/non-root notes.
- [ ] **Step 4: Verify:** Compose configs; build/test via existing smoke if Docker/disk allow, otherwise CI (record); `git diff --check`.
- [ ] **Step 5: Commit:** `git add ... && git commit -m "fix(containers): run services non-root with read-only rootfs"`.

---

### Task 6: CI hardening, Ollama timeout test, Windows setup job

**Files:**
- Modify: `.github/workflows/ci.yml`
- Modify: `ai-python/tests/test_ollama_embeddings.py`

**Interfaces:**
- Consumes: existing jobs and setup tests.
- Produces: `ReadTimeout` test; compose `--services` assertions; `setup-windows` job; CI concurrency/timeouts; node UI test.

- [ ] **Step 1: Add failing tests/checks:**
  - Python test `test_ollama_read_timeout_returns_503`: mock httpx transport raises `httpx.ReadTimeout("timed out")`; assert `UpstreamApiError.status_code == 503` and message `"Ollama embedding service is unavailable."` and no raw URL/key.
  - CI compose-config steps:
    `services="$(docker compose -f compose.yaml -f compose.ollama.yaml config --services)"`; assert contains `gateway-java`, `ai-python`, `engine-rust`, `ollama`; `grep -qx ollama-pull` must fail.
    `docker compose -f compose.yaml -f compose.ollama.yaml --profile pull config --services | grep -qx ollama-pull`.
  - Add `setup-windows` job on `windows-latest` running `pwsh -NoProfile -File scripts/test_setup.ps1`; ensure test harness paths work on Windows.
  - Add `concurrency: {group: ci-${{ github.ref }}, cancel-in-progress: true}` (only cancel PRs or all CI; do not affect release workflow), `timeout-minutes: 20` per unit job/30 for smoke.
- [ ] **Step 2: Run Python test** from `ai-python`: `uv run --frozen pytest tests/test_ollama_embeddings.py -v`; new test should pass if adapter already catches HTTPError (ReadTimeout is HTTPError subclass) — if it passes, keep it as regression pin; verify status/message exact.
- [ ] **Step 3: Update ci.yml** with assertions/job/concurrency/timeouts and include `bash scripts/test_mvn_retry.sh` and `node scripts/test_ui_status.mjs` in compose-config job.
- [ ] **Step 4: Verify:** run relevant local tests; validate YAML syntax (`python -c` or actionlint if available); note Windows job runs in CI; `git diff --check`.
- [ ] **Step 5: Commit:** `git add .github/workflows/ci.yml ai-python/tests/test_ollama_embeddings.py && git commit -m "ci: harden setup checks and add Windows setup verification"`.

---

### Task 7: SBOM, Trivy, CodeQL, Dependabot

**Files:**
- Modify: `.github/workflows/release.yml`
- Create: `.github/workflows/security.yml`
- Create: `.github/workflows/codeql.yml`
- Create: `.github/dependabot.yml`
- Modify: `docs/USAGE.md` (security/attestations/upgrade notes small section) and `.gitignore` if needed (do not ignore workflow files)

**Interfaces:**
- Consumes: release build-push-action; lockfiles (`uv.lock`, `Cargo.lock`, `pom.xml`).
- Produces: SBOM/provenance attestations on release images; scheduled security/CodeQL workflows; Dependabot config.

- [ ] **Step 0: Trivy rollout inventory (local/CI dry inventory):** before finalizing ignore policy, run Trivy config + vuln scans against the repo (locally if Trivy is available, otherwise via a throwaway `workflow_dispatch`/first CI run) and enumerate the day-one findings in the task report. Fix all actionable findings in Dockerfiles/Compose; any accepted finding must have an exact narrow Trivy ID (e.g., `DS002` or `AVD-H2-0001`) added to `.trivyignore` with a one-line justification committed in the same change and acknowledged by cross-family review; never glob-ignore a severity/scanner. Record the inventory in the task report (`.superpowers/` scratch, not committed).
- [ ] **Step 1: Update release workflow** `build-push-action` with `sbom: true` and `provenance: mode=max`; keep all tags/build args/labels/cache.
- [ ] **Step 2: Add `security.yml`:**
  - on push/pull_request/schedule (weekly cron)/workflow_dispatch; permissions `contents: read`, `security-events: write`.
  - checkout; Trivy FS vuln scan (`aquasecurity/trivy-action` pinned version, `scan-type: fs`, `scanners: vuln`, `severity: CRITICAL,HIGH`, `ignore-unfixed: true`, `format: sarif`, `output: trivy-fs.sarif`, `exit-code: 1`); upload-sarif `github/codeql-action/upload-sarif@v3`.
  - Trivy config scan (`scanners: misconfig`, severity CRITICAL,HIGH, sarif upload, fail on findings); apply only the pre-approved narrow ignore IDs from Step 0 if any, otherwise fix findings.
  - CycloneDX SBOM generation (`trivy-action` or `trivy fs --format cyclonedx --output ragv2-sbom.cdx.json .`) and `actions/upload-artifact@v4` (name `ragv2-sbom`, path file, retention 30 days). Ensure `.env`/`.superpowers` not included (not in checkout).
  - Pin actions to major versions used in repo (`@v3` etc.) consistent with existing; avoid unpinned `main`.
- [ ] **Step 3: Add `codeql.yml`:**
  - triggers push/PR + weekly schedule; permissions `contents: read`, `security-events: write`, `actions: read`.
  - matrix job for `python` and `javascript-typescript` with `github/codeql-action/init@v3` `build-mode: none`, `autobuild` omitted, `analyze@v3`; separate `java-kotlin` job: checkout, setup-java 21 temurin, init build-mode manual, run `sh ./mvn-retry.sh -DskipTests package` from `gateway-java` (reuses Task 1 retry wrapper), analyze.
- [ ] **Step 4: Add `.github/dependabot.yml`:** version 2; weekly Monday updates; groups minor/patch; ecosystems: `github-actions` `/`, `docker` `/gateway-java`, `/ai-python`, `/engine-rust`, `maven` `/gateway-java`, `uv` `/ai-python` (if invalid use pip), `cargo` `/engine-rust`; open-pull-requests-limit 5.
- [ ] **Step 5: Docs:** USAGE security section mentions Trivy/CodeQL/Dependabot, how to inspect image SBOM/provenance with `docker buildx imagetools inspect`, and read-only container/volume ownership migration from Task 5 if not already.
- [ ] **Step 6: Verify:** parse YAML locally (e.g., Python `yaml.safe_load` if available or Ruby/Node; note result); `git diff --check`; do not push/trigger.
- [ ] **Step 7: Commit:** `git add .github/workflows/release.yml .github/workflows/security.yml .github/workflows/codeql.yml .github/dependabot.yml docs/USAGE.md && git commit -m "ci: add SBOM attestations, Trivy, CodeQL and Dependabot"`.
