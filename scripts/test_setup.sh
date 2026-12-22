#!/usr/bin/env bash
# Tests for scripts/setup.sh. Uses only temporary env files and a stub docker.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SETUP="$SCRIPT_DIR/setup.sh"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT

BIN_DIR="$TMP_ROOT/bin"
mkdir -p "$BIN_DIR"
cat > "$BIN_DIR/docker" <<'STUB'
#!/usr/bin/env bash
if [ "${DOCKER_STUB_FAIL_COMPOSE_VERSION:-0}" = "1" ] && [ "${1:-}" = "compose" ] && [ "${2:-}" = "version" ]; then
  exit 1
fi
if [ "${1:-}" = "compose" ] && [ "${2:-}" = "version" ]; then
  exit 0
fi
if [ "${1:-}" = "info" ]; then
  if [ "${DOCKER_STUB_FAIL_DAEMON:-0}" = "1" ]; then exit 1; fi
  exit 0
fi
if [ -n "${DOCKER_STUB_LOG:-}" ]; then
  printf '%s\n' "$*" >> "$DOCKER_STUB_LOG"
fi
if [ -n "${DOCKER_STUB_ENV_LOG:-}" ]; then
  printf 'AI_MODE=%s\nEMBEDDING_PROVIDER=%s\nLLM_PROVIDER=%s\n' \
    "${AI_MODE-}" "${EMBEDDING_PROVIDER-}" "${LLM_PROVIDER-}" >> "$DOCKER_STUB_ENV_LOG"
fi
if [ -n "${DOCKER_STUB_ENVFILE_LOG:-}" ]; then
  envfile=""
  prev=""
  for arg in "$@"; do
    if [ "$prev" = "--env-file" ]; then envfile="$arg"; fi
    prev="$arg"
  done
  if [ -n "$envfile" ] && [ -f "$envfile" ]; then
    size="$(wc -c < "$envfile" | tr -d ' ')"
    printf 'ENVFILE_EXISTS=1 SIZE=%s PATH=%s\n' "$size" "$envfile" >> "$DOCKER_STUB_ENVFILE_LOG"
  else
    printf 'ENVFILE_EXISTS=0\n' >> "$DOCKER_STUB_ENVFILE_LOG"
  fi
fi
exit 0
STUB
chmod +x "$BIN_DIR/docker"

PASS=0
FAIL=0
CASE_NUM=0

ok() {
  PASS=$((PASS + 1))
  printf 'ok - %s\n' "$1"
}

not_ok() {
  FAIL=$((FAIL + 1))
  printf 'not ok - %s\n' "$1" >&2
}

check_eq() {
  local label="$1" actual="$2" expected="$3"
  if [ "$actual" = "$expected" ]; then
    ok "$label"
  else
    not_ok "$label (expected '$expected', got '$actual')"
  fi
}

check_true() {
  local label="$1"
  shift
  if "$@"; then
    ok "$label"
  else
    not_ok "$label"
  fi
}

check_contains() {
  local label="$1" file="$2" pattern="$3"
  if [ -f "$file" ] && grep -Fq -- "$pattern" "$file"; then
    ok "$label"
  else
    not_ok "$label (missing '$pattern')"
  fi
}

check_not_contains() {
  local label="$1" file="$2" pattern="$3"
  if [ -f "$file" ] && grep -Fq -- "$pattern" "$file"; then
    not_ok "$label (unexpected '$pattern')"
  else
    ok "$label"
  fi
}

new_case() {
  CASE_NUM=$((CASE_NUM + 1))
  CASE_DIR="$TMP_ROOT/case$CASE_NUM"
  mkdir -p "$CASE_DIR"
  ENV_FILE="$CASE_DIR/.env"
  DOCKER_LOG="$CASE_DIR/docker.log"
  DOCKER_ENV_LOG="$CASE_DIR/docker-env.log"
  DOCKER_ENVFILE_LOG="$CASE_DIR/docker-envfile.log"
  OUT_FILE="$CASE_DIR/output.txt"
}

new_demo_repo_case() {
  CASE_NUM=$((CASE_NUM + 1))
  CASE_DIR="$TMP_ROOT/case$CASE_NUM"
  local repo="$CASE_DIR/repo"
  mkdir -p "$repo/scripts"
  cp "$SETUP" "$repo/scripts/setup.sh"
  cp "$REPO_ROOT/.env.example" "$repo/.env.example"
  cp "$REPO_ROOT/compose.yaml" "$repo/compose.yaml"
  cp "$REPO_ROOT/compose.dev.yaml" "$repo/compose.dev.yaml"
  ENV_FILE="$repo/.env"
  DOCKER_LOG="$CASE_DIR/docker.log"
  DOCKER_ENV_LOG="$CASE_DIR/docker-env.log"
  DOCKER_ENVFILE_LOG="$CASE_DIR/docker-envfile.log"
  OUT_FILE="$CASE_DIR/output.txt"
  DEMO_SETUP="$repo/scripts/setup.sh"
}

# Run setup in a clean environment (no inherited AI provider variables).
run_clean_setup() {
  local rc=0
  (
    for var in \
      AI_MODE EMBEDDING_PROVIDER LLM_PROVIDER OLLAMA_BASE_URL OLLAMA_EMBEDDING_MODEL \
      OPENCODE_GO_KEY LLM_API_KEY EMBEDDING_API_KEY LLM_CHAT_URL LLM_MODEL \
      EMBEDDING_URL EMBEDDING_MODEL GATEWAY_PORT GATEWAY_BIND GATEWAY_HOST \
      RAG_API_KEY RAG_AUTH_MODE; do
      unset "$var" 2>/dev/null || true
    done
    export PATH="$BIN_DIR:$PATH"
    export DOCKER_STUB_LOG="$DOCKER_LOG"
    export DOCKER_STUB_ENV_LOG="$DOCKER_ENV_LOG"
    export DOCKER_STUB_ENVFILE_LOG="$DOCKER_ENVFILE_LOG"
    "$@"
  ) >"$OUT_FILE" 2>&1 </dev/null || rc=$?
  return "$rc"
}

env_file_get() {
  local file="$1" key="$2" raw line value=""
  [ -f "$file" ] || return 0
  while IFS= read -r raw || [ -n "$raw" ]; do
    line="${raw%$'\r'}"
    case "$line" in
      "$key="*) value="${line#"$key="}" ;;
    esac
  done < "$file"
  printf '%s' "$value"
}

env_active_count() {
  local file="$1" key="$2" count
  count="$(grep -c "^${key}=" "$file" 2>/dev/null || true)"
  printf '%s' "${count:-0}"
}

check_env_value() {
  local label="$1" file="$2" key="$3" expected="$4" actual
  actual="$(env_file_get "$file" "$key")"
  if [ "$actual" = "$expected" ]; then
    ok "$label"
  else
    not_ok "$label (value mismatch for $key)"
  fi
}

check_no_secret_in_output() {
  local label="$1" secret="$2"
  if grep -Fq -- "$secret" "$OUT_FILE"; then
    not_ok "$label"
  else
    ok "$label"
  fi
}

docker_call_count() {
  local count
  [ -f "$DOCKER_LOG" ] || { printf '0'; return 0; }
  count="$(grep -c '' "$DOCKER_LOG" 2>/dev/null || true)"
  printf '%s' "${count:-0}"
}

docker_call_line() {
  local n="$1"
  [ -f "$DOCKER_LOG" ] || { printf ''; return 0; }
  sed -n "${n}p" "$DOCKER_LOG"
}

line_has() {
  case "$1" in
    *"$2"*) return 0 ;;
    *) return 1 ;;
  esac
}

line_lacks() {
  case "$1" in
    *"$2"*) return 1 ;;
    *) return 0 ;;
  esac
}

check_backup_matches() {
  local label="$1" original="$2" env_file="$3"
  local backups=() b
  for b in "$env_file".bak.*; do
    [ -e "$b" ] || continue
    backups+=("$b")
  done
  if [ "${#backups[@]}" -ne 1 ]; then
    not_ok "$label (expected 1 backup, found ${#backups[@]})"
    return
  fi
  case "${backups[0]}" in
    "$env_file".bak.*) ;;
    *) not_ok "$label (unexpected backup name)"; return ;;
  esac
  if cmp -s "$original" "${backups[0]}"; then
    ok "$label"
  else
    not_ok "$label (backup content differs from original)"
  fi
}

check_no_backups() {
  local label="$1" env_file="$2" b found=0
  for b in "$env_file".bak.*; do
    [ -e "$b" ] || continue
    found=1
  done
  check_eq "$label" "$found" "0"
}

file_mode() {
  local file="$1" mode=""
  if mode="$(stat -c %a "$file" 2>/dev/null)"; then
    printf '%s' "$mode"
  else
    stat -f %Lp "$file" 2>/dev/null || true
  fi
}

MODE_PROBE="$TMP_ROOT/mode-probe"
(umask 077; : > "$MODE_PROBE")
if [ "$(file_mode "$MODE_PROBE")" = "600" ]; then
  POSIX_MODES=1
else
  POSIX_MODES=0
fi

# ---------------------------------------------------------------------------
# 1. local + demo against an existing .env with unrelated settings and old cloud keys
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
# User-managed settings (must stay byte-for-byte)
RAG_API_KEY=rag-existing-secret-key-0123456789abcdef
GATEWAY_BIND=127.0.0.1
GATEWAY_PORT=9090
RAG_AUTH_MODE=api_key
RAG_MAX_FILE_BYTES=123456
CHUNK_SIZE=500

# Old cloud settings left over from an earlier attempt
AI_MODE=external
EMBEDDING_PROVIDER=cloud
LLM_PROVIDER=cloud
LLM_API_KEY=sk-old-llm-secret-value
LLM_CHAT_URL=https://old.example.invalid/v1/chat/completions
LLM_MODEL=old-chat-model
EMBEDDING_API_KEY=sk-old-embedding-secret
EMBEDDING_URL=https://old.example.invalid/v1/embeddings
EMBEDDING_MODEL=old-embedding-model
OPENCODE_GO_KEY=sk-old-opencode-secret
OLLAMA_BASE_URL=http://host.docker.internal:11434
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --embedding-tier 0.6b --generation demo || rc=$?
check_eq "1: local+demo exits 0" "$rc" "0"
check_backup_matches "1: backup preserves original content" "$CASE_DIR/original.env" "$ENV_FILE"
backup_files=("$ENV_FILE".bak.*)
if [ "$POSIX_MODES" -eq 1 ]; then
  check_eq "1: backup mode is 600" "$(file_mode "${backup_files[0]}")" "600"
else
  ok "1: backup mode check skipped (filesystem does not report POSIX modes)"
fi
check_env_value "1: AI_MODE=auto" "$ENV_FILE" AI_MODE auto
check_env_value "1: EMBEDDING_PROVIDER=ollama" "$ENV_FILE" EMBEDDING_PROVIDER ollama
check_env_value "1: LLM_PROVIDER=demo" "$ENV_FILE" LLM_PROVIDER demo
check_env_value "1: OLLAMA_BASE_URL" "$ENV_FILE" OLLAMA_BASE_URL http://ollama:11434
check_env_value "1: OLLAMA_EMBEDDING_MODEL" "$ENV_FILE" OLLAMA_EMBEDDING_MODEL qwen3-embedding:0.6b
check_eq "1: managed keys appear once" "$(env_active_count "$ENV_FILE" AI_MODE)$(env_active_count "$ENV_FILE" EMBEDDING_PROVIDER)$(env_active_count "$ENV_FILE" LLM_PROVIDER)$(env_active_count "$ENV_FILE" OLLAMA_BASE_URL)$(env_active_count "$ENV_FILE" OLLAMA_EMBEDDING_MODEL)" "11111"
grep -vE '^(AI_MODE|EMBEDDING_PROVIDER|LLM_PROVIDER|OLLAMA_BASE_URL|OLLAMA_EMBEDDING_MODEL)=' "$CASE_DIR/original.env" > "$CASE_DIR/unmanaged.orig"
grep -vE '^(AI_MODE|EMBEDDING_PROVIDER|LLM_PROVIDER|OLLAMA_BASE_URL|OLLAMA_EMBEDDING_MODEL)=' "$ENV_FILE" > "$CASE_DIR/unmanaged.new"
check_true "1: unrelated lines/comments kept in order byte-for-byte" cmp -s "$CASE_DIR/unmanaged.orig" "$CASE_DIR/unmanaged.new"
check_contains "1: old cloud keys preserved (LLM)" "$ENV_FILE" "LLM_API_KEY=sk-old-llm-secret-value"
check_contains "1: old cloud keys preserved (embedding)" "$ENV_FILE" "EMBEDDING_API_KEY=sk-old-embedding-secret"
check_contains "1: old opencode key preserved" "$ENV_FILE" "OPENCODE_GO_KEY=sk-old-opencode-secret"
check_eq "1: two docker calls" "$(docker_call_count)" "2"
line1="$(docker_call_line 1)"
line2="$(docker_call_line 2)"
check_true "1: pull call uses compose.ollama" line_has "$line1" "-f compose.ollama.yaml"
check_true "1: pull call uses --profile pull run --rm ollama-pull" line_has "$line1" "--profile pull run --rm ollama-pull"
check_true "1: pull call has --env-file" line_has "$line1" "--env-file $ENV_FILE"
check_true "1: pull call lacks up" line_lacks "$line1" "up -d"
check_true "1: up call uses compose.ollama" line_has "$line2" "-f compose.ollama.yaml"
check_true "1: up call uses up -d --wait" line_has "$line2" "up -d --wait"
check_true "1: up call lacks ollama-pull" line_lacks "$line2" "ollama-pull"
check_true "1: no dev overlay by default" line_lacks "$line1" "compose.dev.yaml"
check_not_contains "1: no volume deletion invoked" "$DOCKER_LOG" " down"
check_contains "1: embedding switch warning mentions incompatible" "$OUT_FILE" "incompatible"
check_contains "1: warning mentions docker compose down -v" "$OUT_FILE" "docker compose down -v"
check_contains "1: warning mentions re-ingest" "$OUT_FILE" "re-ingest"
check_contains "1: output prints active model" "$OUT_FILE" "qwen3-embedding:0.6b"
check_contains "1: output prints UI URL with preserved port" "$OUT_FILE" "http://localhost:9090"
secret_index=0
for secret in \
  rag-existing-secret-key-0123456789abcdef sk-old-llm-secret-value \
  sk-old-embedding-secret sk-old-opencode-secret; do
  secret_index=$((secret_index + 1))
  check_no_secret_in_output "1: output hides secret #$secret_index" "$secret"
done

# ---------------------------------------------------------------------------
# 2. missing .env copies .env.example then applies managed keys
# ---------------------------------------------------------------------------
new_case
ENV_FILE="$CASE_DIR/new.env"
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local || rc=$?
check_eq "2: missing env file exits 0" "$rc" "0"
check_true "2: env file created" test -f "$ENV_FILE"
if [ "$POSIX_MODES" -eq 1 ]; then
  check_eq "2: created env file mode is 600" "$(file_mode "$ENV_FILE")" "600"
else
  ok "2: created env file mode check skipped (filesystem does not report POSIX modes)"
fi
check_no_backups "2: no backup when env absent" "$ENV_FILE"
check_contains "2: template starter header preserved" "$ENV_FILE" "# Hybrid RAG Engine v2 - Minimal Environment Starter"
check_contains "2: template provider comments preserved" "$ENV_FILE" "# --- Option 2: Generic OpenAI-compatible provider"
check_env_value "2: AI_MODE=auto" "$ENV_FILE" AI_MODE auto
check_eq "2: AI_MODE single active line" "$(env_active_count "$ENV_FILE" AI_MODE)" "1"
check_env_value "2: EMBEDDING_PROVIDER=ollama" "$ENV_FILE" EMBEDDING_PROVIDER ollama
check_env_value "2: LLM_PROVIDER=demo default" "$ENV_FILE" LLM_PROVIDER demo
check_env_value "2: OLLAMA_BASE_URL" "$ENV_FILE" OLLAMA_BASE_URL http://ollama:11434
check_env_value "2: default model tier 0.6b" "$ENV_FILE" OLLAMA_EMBEDDING_MODEL qwen3-embedding:0.6b
check_not_contains "2: fresh env has no switch warning" "$OUT_FILE" "incompatible existing vectors"
check_eq "2: local runs pull then up" "$(docker_call_count)" "2"
check_true "2: pull call present" line_has "$(docker_call_line 1)" "--profile pull run --rm ollama-pull"
check_true "2: up call present" line_has "$(docker_call_line 2)" "up -d --wait"

# ---------------------------------------------------------------------------
# 3. model tier switch warns, never deletes volumes, writes 4b tag
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
AI_MODE=auto
EMBEDDING_PROVIDER=ollama
LLM_PROVIDER=demo
OLLAMA_BASE_URL=http://ollama:11434
OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --embedding-tier 4b --generation demo || rc=$?
check_eq "3: tier change exits 0" "$rc" "0"
check_env_value "3: new 4b model tag written" "$ENV_FILE" OLLAMA_EMBEDDING_MODEL qwen3-embedding:4b
check_backup_matches "3: backup preserves original" "$CASE_DIR/original.env" "$ENV_FILE"
check_contains "3: warning mentions old model" "$OUT_FILE" "qwen3-embedding:0.6b"
check_contains "3: warning mentions new model" "$OUT_FILE" "qwen3-embedding:4b"
check_contains "3: warning mentions incompatible vectors" "$OUT_FILE" "incompatible"
check_contains "3: warning mentions docker compose down -v" "$OUT_FILE" "docker compose down -v"
check_contains "3: warning mentions re-ingest" "$OUT_FILE" "re-ingest"
if grep -Eq '(^| )(down|volume|rm)( |$)|(^| )-v( |$)' "$DOCKER_LOG" 2>/dev/null; then
  not_ok "3: docker never runs down/volume deletion"
else
  ok "3: docker never runs down/volume deletion"
fi
check_eq "3: only pull and up executed" "$(docker_call_count)" "2"

# ---------------------------------------------------------------------------
# 4. local embeddings + cloud generic generation (no embedding key required)
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
RAG_API_KEY=rag-keep-secret-local-cloud
AI_MODE=auto
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env LLM_API_KEY=sk-local-cloud-secret-123 "$SETUP" \
  --env-file "$ENV_FILE" --mode local --embedding-tier 0.6b \
  --generation cloud --provider generic || rc=$?
check_eq "4: local+cloud generic exits 0" "$rc" "0"
check_env_value "4: AI_MODE=auto" "$ENV_FILE" AI_MODE auto
check_env_value "4: EMBEDDING_PROVIDER=ollama" "$ENV_FILE" EMBEDDING_PROVIDER ollama
check_env_value "4: LLM_PROVIDER=cloud" "$ENV_FILE" LLM_PROVIDER cloud
check_env_value "4: model tier" "$ENV_FILE" OLLAMA_EMBEDDING_MODEL qwen3-embedding:0.6b
check_env_value "4: LLM_API_KEY written" "$ENV_FILE" LLM_API_KEY sk-local-cloud-secret-123
check_env_value "4: generic LLM_CHAT_URL default" "$ENV_FILE" LLM_CHAT_URL "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
check_env_value "4: generic LLM_MODEL default" "$ENV_FILE" LLM_MODEL "gemini-2.5-flash"
check_eq "4: no embedding key written" "$(env_active_count "$ENV_FILE" EMBEDDING_API_KEY)" "0"
check_eq "4: no embedding URL written" "$(env_active_count "$ENV_FILE" EMBEDDING_URL)" "0"
check_eq "4: no embedding model written" "$(env_active_count "$ENV_FILE" EMBEDDING_MODEL)" "0"
check_env_value "4: RAG_API_KEY preserved" "$ENV_FILE" RAG_API_KEY rag-keep-secret-local-cloud
check_eq "4: local docker calls include pull" "$(docker_call_count)" "2"
check_true "4: pull has compose.ollama" line_has "$(docker_call_line 1)" "-f compose.ollama.yaml"
check_true "4: pull uses profile" line_has "$(docker_call_line 1)" "--profile pull run --rm ollama-pull"
check_true "4: up waits" line_has "$(docker_call_line 2)" "up -d --wait"
check_no_secret_in_output "4: output hides LLM key" "sk-local-cloud-secret-123"
check_no_secret_in_output "4: output hides RAG key" "rag-keep-secret-local-cloud"

# ---------------------------------------------------------------------------
# 5. cloud OpenCode via OPENCODE_GO_KEY, then fallback via LLM_API_KEY
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
RAG_API_KEY=rag-keep-secret-cloud-opencode
GATEWAY_PORT=8088
AI_MODE=auto
EMBEDDING_PROVIDER=ollama
LLM_PROVIDER=demo
OLLAMA_BASE_URL=http://ollama:11434
OLLAMA_EMBEDDING_MODEL=qwen3-embedding:0.6b
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env OPENCODE_GO_KEY=sk-opencode-secret-123 "$SETUP" \
  --env-file "$ENV_FILE" --mode cloud --provider opencode || rc=$?
check_eq "5: cloud opencode exits 0" "$rc" "0"
check_env_value "5: AI_MODE=external" "$ENV_FILE" AI_MODE external
check_env_value "5: EMBEDDING_PROVIDER=cloud" "$ENV_FILE" EMBEDDING_PROVIDER cloud
check_env_value "5: LLM_PROVIDER=cloud" "$ENV_FILE" LLM_PROVIDER cloud
check_env_value "5: OLLAMA_BASE_URL managed" "$ENV_FILE" OLLAMA_BASE_URL http://ollama:11434
check_env_value "5: LLM_API_KEY written" "$ENV_FILE" LLM_API_KEY sk-opencode-secret-123
check_env_value "5: LLM_CHAT_URL OpenCode default" "$ENV_FILE" LLM_CHAT_URL "https://opencode.ai/inference/go/openai/v1/chat/completions"
check_env_value "5: LLM_MODEL OpenCode default" "$ENV_FILE" LLM_MODEL "deepseek-v4.1-flash"
check_env_value "5: EMBEDDING_API_KEY left empty for same-origin reuse" "$ENV_FILE" EMBEDDING_API_KEY ""
check_env_value "5: EMBEDDING_URL OpenCode default" "$ENV_FILE" EMBEDDING_URL "https://opencode.ai/inference/go/openai/v1/embeddings"
check_env_value "5: EMBEDDING_MODEL OpenCode default" "$ENV_FILE" EMBEDDING_MODEL "gemini-embedding-2"
check_env_value "5: RAG_API_KEY preserved" "$ENV_FILE" RAG_API_KEY rag-keep-secret-cloud-opencode
check_env_value "5: GATEWAY_PORT preserved" "$ENV_FILE" GATEWAY_PORT 8088
check_backup_matches "5: backup preserves original" "$CASE_DIR/original.env" "$ENV_FILE"
check_eq "5: cloud runs single up" "$(docker_call_count)" "1"
cloud_line="$(docker_call_line 1)"
check_true "5: cloud up has env-file" line_has "$cloud_line" "--env-file $ENV_FILE"
check_true "5: cloud up uses compose.yaml" line_has "$cloud_line" "-f compose.yaml"
check_true "5: cloud up waits" line_has "$cloud_line" "up -d --wait"
check_true "5: cloud up excludes ollama overlay" line_lacks "$cloud_line" "compose.ollama.yaml"
check_true "5: cloud up excludes pull" line_lacks "$cloud_line" "ollama-pull"
check_true "5: cloud up excludes pull profile" line_lacks "$cloud_line" "--profile"
check_no_secret_in_output "5: output hides OpenCode key" "sk-opencode-secret-123"
check_no_secret_in_output "5: output hides RAG key" "rag-keep-secret-cloud-opencode"
check_contains "5: switch warning mentions down -v" "$OUT_FILE" "docker compose down -v"
check_contains "5: output prints gateway URL" "$OUT_FILE" "http://localhost:8088"

# 5b: OpenCode cloud accepts LLM_API_KEY as the source key
ENV_FILE="$CASE_DIR/fallback.env"
DOCKER_LOG="$CASE_DIR/docker-fallback.log"
OUT_FILE="$CASE_DIR/output-fallback.txt"
rc=0
run_clean_setup env LLM_API_KEY=sk-opencode-fallback-secret "$SETUP" \
  --env-file "$ENV_FILE" --mode cloud --provider opencode || rc=$?
check_eq "5b: cloud opencode with LLM_API_KEY exits 0" "$rc" "0"
check_env_value "5b: LLM_API_KEY written" "$ENV_FILE" LLM_API_KEY sk-opencode-fallback-secret
check_env_value "5b: EMBEDDING_API_KEY left empty for same-origin reuse" "$ENV_FILE" EMBEDDING_API_KEY ""
check_env_value "5b: LLM_CHAT_URL OpenCode default" "$ENV_FILE" LLM_CHAT_URL "https://opencode.ai/inference/go/openai/v1/chat/completions"
check_env_value "5b: LLM_MODEL OpenCode default" "$ENV_FILE" LLM_MODEL "deepseek-v4.1-flash"
check_env_value "5b: EMBEDDING_MODEL OpenCode default" "$ENV_FILE" EMBEDDING_MODEL "gemini-embedding-2"
check_eq "5b: cloud runs single up" "$(docker_call_count)" "1"
check_true "5b: no ollama overlay" line_lacks "$(docker_call_line 1)" "compose.ollama.yaml"
check_no_secret_in_output "5b: output hides key" "sk-opencode-fallback-secret"

# ---------------------------------------------------------------------------
# 6. invalid arguments and missing cloud key leave .env unchanged
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
# keep me untouched
AI_MODE=auto
RAG_API_KEY=rag-secret-unchanged-0123456789
RAG_AUTH_MODE=auto
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"

assert_unchanged_after_failure() {
  local label="$1"
  check_true "$label: env unchanged" cmp -s "$CASE_DIR/original.env" "$ENV_FILE"
  check_no_backups "$label: no backup created" "$ENV_FILE"
  check_eq "$label: no docker calls" "$(docker_call_count)" "0"
}

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode banana || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: invalid --mode exits nonzero"; else not_ok "6: invalid --mode exits nonzero"; fi
assert_unchanged_after_failure "6 invalid mode"

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --embedding-tier 9b || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: invalid --embedding-tier exits nonzero"; else not_ok "6: invalid --embedding-tier exits nonzero"; fi
assert_unchanged_after_failure "6 invalid tier"

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --generation sometimes || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: invalid --generation exits nonzero"; else not_ok "6: invalid --generation exits nonzero"; fi
assert_unchanged_after_failure "6 invalid generation"

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider generic || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: missing cloud key (generic) exits nonzero"; else not_ok "6: missing cloud key (generic) exits nonzero"; fi
assert_unchanged_after_failure "6 missing generic key"
check_contains "6: missing generic key explains requirement" "$OUT_FILE" "LLM_API_KEY"
check_not_contains "6: error does not leak RAG key" "$OUT_FILE" "rag-secret-unchanged-0123456789"

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider opencode || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: missing cloud key (opencode) exits nonzero"; else not_ok "6: missing cloud key (opencode) exits nonzero"; fi
assert_unchanged_after_failure "6 missing opencode key"
check_contains "6: missing opencode key explains requirement" "$OUT_FILE" "OPENCODE_GO_KEY"
check_not_contains "6: missing opencode error hides RAG key" "$OUT_FILE" "rag-secret-unchanged-0123456789"

rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --unknown-flag || rc=$?
if [ "$rc" -ne 0 ]; then ok "6: unknown flag exits nonzero"; else not_ok "6: unknown flag exits nonzero"; fi
assert_unchanged_after_failure "6 unknown flag"

# ---------------------------------------------------------------------------
# 7. --dry-run updates env and prints commands without calling docker
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
RAG_API_KEY=rag-keep-secret-dry-run
AI_MODE=auto
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --embedding-tier 0.6b --generation demo --dry-run || rc=$?
check_eq "7: dry-run exits 0" "$rc" "0"
check_env_value "7: dry-run still updates env" "$ENV_FILE" EMBEDDING_PROVIDER ollama
check_env_value "7: dry-run writes model" "$ENV_FILE" OLLAMA_EMBEDDING_MODEL qwen3-embedding:0.6b
check_env_value "7: dry-run preserves RAG key" "$ENV_FILE" RAG_API_KEY rag-keep-secret-dry-run
check_backup_matches "7: dry-run still backs up" "$CASE_DIR/original.env" "$ENV_FILE"
check_eq "7: dry-run executes no docker" "$(docker_call_count)" "0"
check_contains "7: dry-run prints pull command" "$OUT_FILE" "--profile pull run --rm ollama-pull"
check_contains "7: dry-run prints up command" "$OUT_FILE" "up -d --wait"
check_contains "7: dry-run mentions docker compose" "$OUT_FILE" "docker compose"
check_contains "7: dry-run prints env-file path" "$OUT_FILE" "--env-file $ENV_FILE"
check_no_secret_in_output "7: dry-run output hides secret" "rag-keep-secret-dry-run"

# ---------------------------------------------------------------------------
# 8. --dev includes compose.dev.yaml in both local commands
# ---------------------------------------------------------------------------
new_case
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --mode local --dev --embedding-tier 0.6b --generation demo || rc=$?
check_eq "8: local --dev exits 0" "$rc" "0"
check_eq "8: two docker calls" "$(docker_call_count)" "2"
dev_pull="$(docker_call_line 1)"
dev_up="$(docker_call_line 2)"
check_true "8: pull includes dev overlay" line_has "$dev_pull" "-f compose.dev.yaml"
check_true "8: pull includes ollama overlay" line_has "$dev_pull" "-f compose.ollama.yaml"
check_true "8: pull includes profile" line_has "$dev_pull" "--profile pull run --rm ollama-pull"
check_true "8: up includes dev overlay" line_has "$dev_up" "-f compose.dev.yaml"
check_true "8: up includes ollama overlay" line_has "$dev_up" "-f compose.ollama.yaml"
check_true "8: up waits" line_has "$dev_up" "up -d --wait"

# ---------------------------------------------------------------------------
# 9. noninteractive cloud preserves env-file URLs/models and applies precedence
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
RAG_API_KEY=rag-keep-custom-cloud
LLM_API_KEY=sk-existing-file-key-123
LLM_CHAT_URL=https://custom.example/chat
LLM_MODEL=custom-model
EMBEDDING_API_KEY=sk-existing-embed-key-456
EMBEDDING_URL=https://custom.example/embed
EMBEDDING_MODEL=custom-embed
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$SETUP" --mode cloud --yes --env-file "$ENV_FILE" --dry-run || rc=$?
check_eq "9: cloud preserve exits 0" "$rc" "0"
check_env_value "9: existing LLM_CHAT_URL preserved" "$ENV_FILE" LLM_CHAT_URL "https://custom.example/chat"
check_env_value "9: existing LLM_MODEL preserved" "$ENV_FILE" LLM_MODEL "custom-model"
check_env_value "9: existing EMBEDDING_URL preserved" "$ENV_FILE" EMBEDDING_URL "https://custom.example/embed"
check_env_value "9: existing EMBEDDING_MODEL preserved" "$ENV_FILE" EMBEDDING_MODEL "custom-embed"
check_env_value "9: RAG_API_KEY preserved" "$ENV_FILE" RAG_API_KEY "rag-keep-custom-cloud"
check_backup_matches "9: backup preserves original" "$CASE_DIR/original.env" "$ENV_FILE"
check_no_secret_in_output "9: output hides existing key" "sk-existing-file-key-123"
check_no_secret_in_output "9: output hides RAG key" "rag-keep-custom-cloud"

# 9b. process environment overrides existing env-file values
new_case
cat > "$ENV_FILE" <<'EOF'
LLM_API_KEY=sk-existing-file-key-123
LLM_CHAT_URL=https://custom.example/chat
LLM_MODEL=custom-model
EMBEDDING_URL=https://custom.example/embed
EMBEDDING_MODEL=custom-embed
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env \
  LLM_CHAT_URL=https://env.example/chat \
  LLM_MODEL=env-model \
  EMBEDDING_URL=https://env.example/embed \
  EMBEDDING_MODEL=env-embed \
  "$SETUP" --mode cloud --yes --env-file "$ENV_FILE" --dry-run || rc=$?
check_eq "9b: cloud env override exits 0" "$rc" "0"
check_env_value "9b: process LLM_CHAT_URL wins" "$ENV_FILE" LLM_CHAT_URL "https://env.example/chat"
check_env_value "9b: process LLM_MODEL wins" "$ENV_FILE" LLM_MODEL "env-model"
check_env_value "9b: process EMBEDDING_URL wins" "$ENV_FILE" EMBEDDING_URL "https://env.example/embed"
check_env_value "9b: process EMBEDDING_MODEL wins" "$ENV_FILE" EMBEDDING_MODEL "env-embed"

# 9c. defaults apply when neither process env nor env file provide values
new_case
ENV_FILE="$CASE_DIR/fresh.env"
rc=0
run_clean_setup env LLM_API_KEY=sk-fresh-cloud-key "$SETUP" --mode cloud --yes --env-file "$ENV_FILE" --dry-run || rc=$?
check_eq "9c: cloud defaults exit 0" "$rc" "0"
check_env_value "9c: OpenCode LLM_CHAT_URL default" "$ENV_FILE" LLM_CHAT_URL "https://opencode.ai/inference/go/openai/v1/chat/completions"
check_env_value "9c: OpenCode LLM_MODEL default" "$ENV_FILE" LLM_MODEL "deepseek-v4.1-flash"
check_env_value "9c: OpenCode EMBEDDING_URL default" "$ENV_FILE" EMBEDDING_URL "https://opencode.ai/inference/go/openai/v1/embeddings"
check_env_value "9c: OpenCode EMBEDDING_MODEL default" "$ENV_FILE" EMBEDDING_MODEL "gemini-embedding-2"

# 9d. existing RAG_API_KEYS line is preserved untouched by setup updates
new_case
cat > "$ENV_FILE" <<'EOF'
RAG_API_KEY=rag-keep-multikey-case
RAG_API_KEYS=[{"name":"alpha","key":"multi-key-0123456789abcdef0123456789","tenant":"tenant-a","roles":["admin"]}]
AI_MODE=auto
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$SETUP" --mode local --yes --env-file "$ENV_FILE" --dry-run || rc=$?
check_eq "9d: multikey preserve exits 0" "$rc" "0"
check_env_value "9d: RAG_API_KEYS preserved" "$ENV_FILE" RAG_API_KEYS '[{"name":"alpha","key":"multi-key-0123456789abcdef0123456789","tenant":"tenant-a","roles":["admin"]}]'
check_env_value "9d: RAG_API_KEY preserved" "$ENV_FILE" RAG_API_KEY "rag-keep-multikey-case"
check_backup_matches "9d: backup preserves original" "$CASE_DIR/original.env" "$ENV_FILE"
check_no_secret_in_output "9d: output hides multi-key material" "multi-key-0123456789abcdef0123456789"

# ---------------------------------------------------------------------------
# 10. Compose plugin preflight fails before touching an existing env file
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
# keep me untouched
RAG_API_KEY=rag-keep-preflight-secret
AI_MODE=auto
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env DOCKER_STUB_FAIL_COMPOSE_VERSION=1 "$SETUP" \
  --env-file "$ENV_FILE" --mode local --yes --embedding-tier 0.6b --generation demo || rc=$?
if [ "$rc" -ne 0 ]; then ok "10: missing Compose plugin exits nonzero"; else not_ok "10: missing Compose plugin exits nonzero"; fi
check_true "10: env file unchanged" cmp -s "$CASE_DIR/original.env" "$ENV_FILE"
check_no_backups "10: no backup created" "$ENV_FILE"
check_contains "10: error mentions Docker Compose plugin" "$OUT_FILE" "Docker Compose plugin is not available. Install Docker Compose v2 or use --dry-run."
check_no_secret_in_output "10: output hides RAG key" "rag-keep-preflight-secret"

# ---------------------------------------------------------------------------
# 11. empty option values match omitted-value errors
# ---------------------------------------------------------------------------
assert_empty_flag_rejected() {
  local flag="$1" expected="$2" label="$3"
  new_case
  rc=0
  run_clean_setup "$SETUP" "$flag" || rc=$?
  if [ "$rc" -ne 0 ]; then ok "$label omitted exits nonzero"; else not_ok "$label omitted exits nonzero"; fi
  check_contains "$label omitted explains requirement" "$OUT_FILE" "$expected"
  OMITTED_OUT="$CASE_DIR/omitted-output.txt"
  cp "$OUT_FILE" "$OMITTED_OUT"

  new_case
  rc=0
  run_clean_setup "$SETUP" "${flag}=" --dry-run || rc=$?
  if [ "$rc" -ne 0 ]; then ok "$label empty exits nonzero"; else not_ok "$label empty exits nonzero"; fi
  check_contains "$label empty explains requirement" "$OUT_FILE" "$expected"
  check_true "$label empty matches omitted message" cmp -s "$OMITTED_OUT" "$OUT_FILE"
  check_no_backups "$label empty creates no backup" "$ENV_FILE"
}

assert_empty_flag_rejected "--mode" "Option --mode requires a value (demo, cloud, or local)." "empty --mode"
assert_empty_flag_rejected "--embedding-tier" "Option --embedding-tier requires a value (0.6b, 4b, or 8b)." "empty --embedding-tier"
assert_empty_flag_rejected "--generation" "Option --generation requires a value (demo or cloud)." "empty --generation"
assert_empty_flag_rejected "--provider" "Option --provider requires a value (opencode or generic)." "empty --provider"
assert_empty_flag_rejected "--env-file" "Option --env-file requires a path." "empty --env-file"
new_case
rc=0
run_clean_setup "$SETUP" --env-file= --dry-run || rc=$?
check_eq "empty --env-file= creates no file at default path" "$([ -e "$CASE_DIR/.env" ] && printf yes || printf no)" "no"

# ---------------------------------------------------------------------------
# 12. --yes requires an explicit mode and help wording is aligned
# ---------------------------------------------------------------------------
new_case
rc=0
run_clean_setup "$SETUP" --env-file "$ENV_FILE" --yes || rc=$?
if [ "$rc" -ne 0 ]; then ok "12: --yes without mode fails"; else not_ok "12: --yes without mode fails"; fi
check_contains "12: --yes without mode message" "$OUT_FILE" "No --mode provided; pass --mode demo, --mode cloud, or --mode local when using --yes."
check_true "12: --yes without mode creates no env file" test ! -e "$ENV_FILE"
check_no_backups "12: --yes without mode creates no backup" "$ENV_FILE"

new_case
rc=0
run_clean_setup "$SETUP" --help || rc=$?
check_eq "12: --help exits 0" "$rc" "0"
check_contains "12: help states --yes requires --mode" "$OUT_FILE" "Do not prompt; requires --mode"
check_not_contains "12: help drops accept-defaults wording" "$OUT_FILE" "Accept defaults"

# ---------------------------------------------------------------------------
# 13. demo mode isolation, dry-run, overrides, cleanup, and option rejection
# ---------------------------------------------------------------------------
new_demo_repo_case
cat > "$ENV_FILE" <<'EOF'
AI_MODE=external
EMBEDDING_PROVIDER=cloud
LLM_PROVIDER=cloud
GATEWAY_PORT=9090
RAG_API_KEY=rag-demo-secret-key-0123456789abcdef
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env GATEWAY_PORT=9191 "$DEMO_SETUP" --mode demo --dry-run || rc=$?
check_eq "13: demo dry-run exits 0" "$rc" "0"
check_true "13: demo dry-run env unchanged" cmp -s "$CASE_DIR/original.env" "$ENV_FILE"
check_no_backups "13: demo dry-run no backup" "$ENV_FILE"
check_eq "13: demo dry-run no docker calls" "$(docker_call_count)" "0"
check_contains "13: demo dry-run overrides" "$OUT_FILE" "AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo"
check_contains "13: demo dry-run placeholder" "$OUT_FILE" "--env-file <temporary-empty-env-file>"
check_contains "13: demo dry-run process port" "$OUT_FILE" "http://localhost:9191"
check_not_contains "13: demo dry-run ignores env-file port" "$OUT_FILE" "http://localhost:9090"
check_contains "13: demo dry-run message" "$OUT_FILE" "Dry run: no .env was modified and no Docker commands were executed."

rc=0
run_clean_setup "$DEMO_SETUP" --mode demo --dry-run || rc=$?
check_eq "13: demo dry-run default port exits 0" "$rc" "0"
check_contains "13: demo dry-run default port 8080" "$OUT_FILE" "http://localhost:8080"
check_not_contains "13: demo dry-run default port ignores env-file" "$OUT_FILE" "http://localhost:9090"

new_demo_repo_case
cat > "$ENV_FILE" <<'EOF'
AI_MODE=external
EMBEDDING_PROVIDER=cloud
LLM_PROVIDER=cloud
GATEWAY_PORT=9090
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup "$DEMO_SETUP" --mode demo || rc=$?
check_eq "13: demo real run exits 0" "$rc" "0"
check_true "13: demo real run env unchanged" cmp -s "$CASE_DIR/original.env" "$ENV_FILE"
check_no_backups "13: demo real run no backup" "$ENV_FILE"
check_eq "13: demo real run calls docker once" "$(docker_call_count)" "1"
check_contains "13: demo compose uses --env-file" "$DOCKER_LOG" "compose --env-file"
check_contains "13: demo compose uses release stack" "$DOCKER_LOG" "-f compose.yaml up -d --wait"
check_contains "13: child AI_MODE demo" "$DOCKER_ENV_LOG" "AI_MODE=demo"
check_contains "13: child EMBEDDING_PROVIDER demo" "$DOCKER_ENV_LOG" "EMBEDDING_PROVIDER=demo"
check_contains "13: child LLM_PROVIDER demo" "$DOCKER_ENV_LOG" "LLM_PROVIDER=demo"
check_contains "13: temp env file existed" "$DOCKER_ENVFILE_LOG" "ENVFILE_EXISTS=1"
check_contains "13: temp env file was empty" "$DOCKER_ENVFILE_LOG" "SIZE=0"
temp_path="$(sed -n 's/.*PATH=//p' "$DOCKER_ENVFILE_LOG" | head -n 1)"
check_true "13: temp env file removed after run" test -z "$temp_path" -o ! -e "$temp_path"
check_contains "13: summary modes demo" "$OUT_FILE" "Modes: EMBEDDING_PROVIDER=demo, LLM_PROVIDER=demo"

new_demo_repo_case
rc=0
run_clean_setup "$DEMO_SETUP" --mode demo --dev --dry-run || rc=$?
check_eq "13: demo --dev dry-run exits 0" "$rc" "0"
check_contains "13: demo --dev includes compose.dev.yaml" "$OUT_FILE" "-f compose.dev.yaml"
check_eq "13: demo --dev dry-run no docker calls" "$(docker_call_count)" "0"

reject_demo_case() {
  local label="$1"; shift
  new_demo_repo_case
  rc=0
  run_clean_setup "$DEMO_SETUP" "$@" || rc=$?
  if [ "$rc" -ne 0 ]; then ok "13: demo rejects $label"; else not_ok "13: demo rejects $label"; fi
  check_contains "13: $label rejection message" "$OUT_FILE" "not allowed with --mode demo"
  check_eq "13: $label no docker call" "$(docker_call_count)" "0"
  check_true "13: $label no env file created" test ! -e "$ENV_FILE"
  check_no_backups "13: $label no backup" "$ENV_FILE"
}
reject_demo_case "provider" --mode demo --provider opencode
reject_demo_case "embedding-tier" --mode demo --embedding-tier 0.6b
reject_demo_case "generation" --mode demo --generation cloud
reject_demo_case "env-file" --mode demo --env-file ignored.env

# ---------------------------------------------------------------------------
# 14. Docker daemon preflight is actionable and leaves env untouched
# ---------------------------------------------------------------------------
new_case
cat > "$ENV_FILE" <<'EOF'
AI_MODE=external
EMBEDDING_PROVIDER=cloud
LLM_PROVIDER=cloud
EOF
cp "$ENV_FILE" "$CASE_DIR/original.env"
rc=0
run_clean_setup env DOCKER_STUB_FAIL_DAEMON=1 "$SETUP" \
  --env-file "$ENV_FILE" --mode local --embedding-tier 0.6b --generation demo --yes || rc=$?
if [ "$rc" -ne 0 ]; then ok "14: daemon failure exits nonzero"; else not_ok "14: daemon failure exits nonzero"; fi
check_contains "14: daemon failure message" "$OUT_FILE" "Docker daemon is not reachable"
check_true "14: daemon failure env unchanged" cmp -s "$CASE_DIR/original.env" "$ENV_FILE"
check_no_backups "14: daemon failure no backup" "$ENV_FILE"
check_eq "14: daemon failure no compose call" "$(docker_call_count)" "0"

new_demo_repo_case
rc=0
run_clean_setup env DOCKER_STUB_FAIL_DAEMON=1 "$DEMO_SETUP" --mode demo --dry-run || rc=$?
check_eq "14: dry-run skips daemon check" "$rc" "0"

# ---------------------------------------------------------------------------
# 15. Credential/endpoint pairing validation
# ---------------------------------------------------------------------------
new_case
rc=0
run_clean_setup env \
  LLM_API_KEY=sk-generic-llm \
  LLM_CHAT_URL=https://openrouter.ai/api/v1/chat/completions \
  EMBEDDING_URL=https://generativelanguage.googleapis.com/v1beta/openai/embeddings \
  "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider generic --yes || rc=$?
if [ "$rc" -ne 0 ]; then ok "15: generic blank embed key different origins rejected"; else not_ok "15: generic blank embed key different origins rejected"; fi
check_contains "15: generic different-origin message" "$OUT_FILE" "Embedding URL origin must match LLM_CHAT_URL"
check_true "15: generic different-origin no env file" test ! -e "$ENV_FILE"
check_no_backups "15: generic different-origin no backup" "$ENV_FILE"
check_eq "15: generic different-origin no docker call" "$(docker_call_count)" "0"

new_case
rc=0
run_clean_setup env \
  LLM_API_KEY=sk-generic-llm \
  LLM_CHAT_URL=https://openrouter.ai/api/v1/chat/completions \
  EMBEDDING_URL=https://openrouter.ai/api/v1/embeddings \
  "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider generic --yes || rc=$?
check_eq "15: generic same-origin blank embed key exits 0" "$rc" "0"
check_env_value "15: generic same-origin blank embed key" "$ENV_FILE" EMBEDDING_API_KEY ""
check_env_value "15: generic same-origin LLM key written" "$ENV_FILE" LLM_API_KEY sk-generic-llm

new_case
rc=0
run_clean_setup env \
  OPENCODE_GO_KEY=sk-opencode-key \
  LLM_CHAT_URL=https://openrouter.ai/api/v1/chat/completions \
  "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider opencode --yes || rc=$?
if [ "$rc" -ne 0 ]; then ok "15: opencode key custom origin rejected"; else not_ok "15: opencode key custom origin rejected"; fi
check_contains "15: opencode custom origin message" "$OUT_FILE" "OPENCODE_GO_KEY cannot be used with a custom URL"
check_true "15: opencode custom origin no env file" test ! -e "$ENV_FILE"
check_no_backups "15: opencode custom origin no backup" "$ENV_FILE"
check_eq "15: opencode custom origin no docker call" "$(docker_call_count)" "0"

new_case
rc=0
run_clean_setup env \
  LLM_API_KEY=sk-explicit-generic \
  LLM_CHAT_URL=https://custom.example.test/v1/chat/completions \
  EMBEDDING_URL=https://custom.example.test/v1/embeddings \
  "$SETUP" --env-file "$ENV_FILE" --mode cloud --provider opencode --yes || rc=$?
check_eq "15: explicit LLM key custom same-origin URLs exits 0" "$rc" "0"
check_env_value "15: explicit key written" "$ENV_FILE" LLM_API_KEY sk-explicit-generic
check_env_value "15: custom URLs embedding key blank" "$ENV_FILE" EMBEDDING_API_KEY ""

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
