#!/usr/bin/env bash
# Tests for scripts/backup.sh and scripts/restore.sh using a stub docker.
# No real containers, volumes, or .env files are touched.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BACKUP_SH="$SCRIPT_DIR/backup.sh"
RESTORE_SH="$SCRIPT_DIR/restore.sh"

PY_PROBE='import sys; raise SystemExit(0 if sys.version_info >= (3, 6) else 1)'
if command -v python3 >/dev/null 2>&1 && python3 -c "$PY_PROBE" >/dev/null 2>&1; then
  PYTHON_BIN="python3"
elif command -v python >/dev/null 2>&1 && python -c "$PY_PROBE" >/dev/null 2>&1; then
  PYTHON_BIN="python"
else
  printf 'python3 (or python) is required for these tests\n' >&2
  exit 1
fi

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT
BIN_DIR="$TMP_ROOT/bin"
mkdir -p "$BIN_DIR"

cat > "$BIN_DIR/docker" <<'STUB'
#!/usr/bin/env bash
if [ -n "${DOCKER_STUB_LOG:-}" ]; then
  printf '%s\n' "$*" >> "$DOCKER_STUB_LOG"
fi
last_arg() {
  local last=""
  for a in "$@"; do last="$a"; done
  printf '%s' "$last"
}
case "${1:-}" in
  compose)
    all=0
    for arg in "$@"; do
      case "$arg" in
        --all|-a) all=1 ;;
      esac
    done
    service="$(last_arg "$@")"
    if [ "$service" = "gateway-java" ]; then
      id="${STUB_GATEWAY_ID:-gw-container-1}"
      stopped_id="${STUB_GATEWAY_STOPPED_ID:-}"
      running="${STUB_GATEWAY_RUNNING:-true}"
    elif [ "$service" = "engine-rust" ]; then
      id="${STUB_RUST_ID:-rust-container-1}"
      stopped_id="${STUB_RUST_STOPPED_ID:-}"
      running="${STUB_RUST_RUNNING:-true}"
    else
      printf 'stub docker: unknown compose service %s\n' "$service" >&2
      exit 1
    fi
    # Emulate `docker compose ps`: stopped containers are omitted unless
    # --all/-a is passed. A stopped extra container precedes the active one
    # when --all is set so callers must prefer a running container.
    if [ "$all" = "1" ] && [ -n "$stopped_id" ]; then
      printf '%s\n' "$stopped_id"
    fi
    if [ "$running" = "true" ] || [ "$all" = "1" ]; then
      if [ -n "$id" ]; then printf '%s\n' "$id"; fi
    fi
    exit 0
    ;;
  ps)
    if [ "${STUB_OLLAMA_ID+x}" = "x" ]; then
      if [ -n "$STUB_OLLAMA_ID" ]; then printf '%s\n' "$STUB_OLLAMA_ID"; fi
    else
      printf '%s\n' "ollama-container-1"
    fi
    exit 0
    ;;
  inspect)
    format="${3:-}"
    id="$(last_arg "$@")"
    case "$format" in
      *".Image"*) printf '%s\n' "${STUB_GATEWAY_IMAGE:-stub-gateway-image}" ;;
      *"com.docker.compose.project"*) printf '%s\n' "${STUB_PROJECT_LABEL:-ragv2}" ;;
      *".Mounts"*)
        case "$id" in
          "${STUB_GATEWAY_ID:-gw-container-1}"|"${STUB_GATEWAY_STOPPED_ID:-__none__}") printf '%s:/data\n' "${STUB_GATEWAY_VOLUME:-ragv2_gateway_data}" ;;
          "${STUB_RUST_ID:-rust-container-1}"|"${STUB_RUST_STOPPED_ID:-__none__}") printf '%s:/data\n' "${STUB_RUST_VOLUME:-ragv2_rust_index_data}" ;;
          "${STUB_OLLAMA_ID:-ollama-container-1}") printf '%s:/root/.ollama\n' "${STUB_OLLAMA_VOLUME:-ragv2_ollama_data}" ;;
          *) printf 'stub-gateway_data:/data\nstub-rust_index_data:/data\n' ;;
        esac
        ;;
      *".State.Running"*)
        if [ -n "${STUB_FAIL_RUNNING_INSPECT_FOR:-}" ]; then
          case "$id" in
            *"$STUB_FAIL_RUNNING_INSPECT_FOR"*) printf 'stub inspect failure\n' >&2; exit 1 ;;
          esac
        fi
        case "$id" in
          "${STUB_GATEWAY_STOPPED_ID:-__none__}"|"${STUB_RUST_STOPPED_ID:-__none__}") printf 'false\n' ;;
          "${STUB_GATEWAY_ID:-gw-container-1}") printf '%s\n' "${STUB_GATEWAY_RUNNING:-true}" ;;
          "${STUB_RUST_ID:-rust-container-1}") printf '%s\n' "${STUB_RUST_RUNNING:-true}" ;;
          "${STUB_OLLAMA_ID:-ollama-container-1}") printf '%s\n' "${STUB_OLLAMA_RUNNING:-true}" ;;
          *) printf 'true\n' ;;
        esac
        ;;
      *"State.Health"*) printf '%s\n' "${STUB_HEALTH:-healthy}" ;;
      *) printf 'stub docker: unsupported inspect format: %s\n' "$format" >&2; exit 1 ;;
    esac
    ;;
  stop)
    if [ -n "${STUB_FAIL_STOP_FOR:-}" ]; then
      case "$*" in
        *"$STUB_FAIL_STOP_FOR"*) printf 'stub stop failure\n' >&2; exit 1 ;;
      esac
    fi
    ;;
  start)
    if [ -n "${STUB_FAIL_START_FOR:-}" ]; then
      case "$*" in
        *"$STUB_FAIL_START_FOR"*) printf 'stub start failure\n' >&2; exit 1 ;;
      esac
    fi
    ;;
  run)
    joined="$*"
    entrypoint=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "--entrypoint" ]; then entrypoint="$a"; fi
      prev="$a"
    done
    volume_arg=""
    prev=""
    for a in "$@"; do
      if [ "$prev" = "-v" ]; then volume_arg="$a"; fi
      prev="$a"
    done
    if [ "$entrypoint" = "tar" ]; then
      # Backup: emit deterministic tar-like bytes on stdout.
      if [ -n "${STUB_FAIL_TAR_FOR:-}" ]; then
        case "$volume_arg" in
          *"$STUB_FAIL_TAR_FOR"*) printf 'partial-bytes'; exit 1 ;;
        esac
      fi
      case "$volume_arg" in
        *gateway_data*) printf 'RAGV2STUBTAR:gateway-data\n' ;;
        *rust_index_data*) printf 'RAGV2STUBTAR:rust-index-data\n' ;;
        *ollama_data*) printf 'RAGV2STUBTAR:ollama-data\n' ;;
        *) printf 'RAGV2STUBTAR:generic\n' ;;
      esac
      exit 0
    fi
    if [ "$entrypoint" = "sh" ]; then
      tmp="$(mktemp)"
      cat > "$tmp"
      prefix="$(head -c 13 "$tmp" 2>/dev/null || true)"
      rm -f "$tmp"
      case "$joined" in
        *"tar -tzf"*)
          # Validation helper: STUB_FAIL_EXTRACT must not affect this path.
          if [ "$prefix" != "RAGV2STUBTAR:" ]; then
            printf 'stub docker: corrupt archive\n' >&2
            exit 1
          fi
          exit 0
          ;;
        *"-xzf"*)
          if [ "$prefix" != "RAGV2STUBTAR:" ]; then
            printf 'stub docker: corrupt archive on extract\n' >&2
            exit 1
          fi
          if [ "${STUB_FAIL_EXTRACT:-0}" = "1" ]; then
            printf 'stub docker: extract failed\n' >&2
            exit 1
          fi
          exit 0
          ;;
      esac
      exit 0
    fi
    printf 'stub docker: unsupported run entrypoint: %s\n' "$entrypoint" >&2
    exit 1
    ;;
  *)
    printf 'stub docker: unsupported command: %s\n' "$*" >&2
    exit 1
    ;;
esac
STUB
chmod +x "$BIN_DIR/docker"

PASS=0
FAIL=0
CASE_NUM=0
CASE_DIR=""
DOCKER_LOG=""
OUT_FILE=""

ok() { PASS=$((PASS + 1)); printf 'ok - %s\n' "$1"; }
not_ok() { FAIL=$((FAIL + 1)); printf 'not ok - %s\n' "$1" >&2; }

check_eq() {
  if [ "$2" = "$3" ]; then ok "$1"; else not_ok "$1 (expected '$3', got '$2')"; fi
}
check_contains() {
  if [ -f "$2" ] && grep -Fq -- "$3" "$2"; then ok "$1"; else not_ok "$1 (missing '$3' in $2)"; fi
}
check_not_contains() {
  if [ -f "$2" ] && grep -Fq -- "$3" "$2"; then not_ok "$1 (unexpected '$3' in $2)"; else ok "$1"; fi
}
check_true() {
  local label="$1"; shift
  if "$@"; then ok "$label"; else not_ok "$label"; fi
}

reset_stub_env() {
  unset STUB_GATEWAY_ID STUB_RUST_ID STUB_OLLAMA_ID STUB_GATEWAY_IMAGE \
    STUB_PROJECT_LABEL STUB_GATEWAY_VOLUME STUB_RUST_VOLUME STUB_OLLAMA_VOLUME \
    STUB_GATEWAY_RUNNING STUB_RUST_RUNNING STUB_OLLAMA_RUNNING STUB_HEALTH \
    STUB_GATEWAY_STOPPED_ID STUB_RUST_STOPPED_ID \
    STUB_FAIL_TAR_FOR STUB_FAIL_EXTRACT STUB_FAIL_RUNNING_INSPECT_FOR \
    STUB_FAIL_STOP_FOR STUB_FAIL_START_FOR COMPOSE_PROJECT_NAME 2>/dev/null || true
}

new_case() {
  CASE_NUM=$((CASE_NUM + 1))
  CASE_DIR="$TMP_ROOT/case$CASE_NUM"
  mkdir -p "$CASE_DIR"
  DOCKER_LOG="$CASE_DIR/docker.log"
  OUT_FILE="$CASE_DIR/output.txt"
  : > "$DOCKER_LOG"
  reset_stub_env
}

run_script() {
  local rc=0
  (
    export PATH="$BIN_DIR:$PATH"
    export DOCKER_STUB_LOG="$DOCKER_LOG"
    "$@"
  ) >"$OUT_FILE" 2>&1 </dev/null || rc=$?
  return "$rc"
}

docker_log_contains() { grep -Fq -- "$1" "$DOCKER_LOG"; }
docker_log_not_contains() { ! grep -Fq -- "$1" "$DOCKER_LOG"; }

count_log_lines_with() {
  local n=0
  [ -f "$DOCKER_LOG" ] || { printf '0'; return 0; }
  n="$(grep -c -F -- "$1" "$DOCKER_LOG" 2>/dev/null || true)"
  printf '%s' "${n:-0}"
}

latest_backup_dir() {
  local out="$1" d=""
  for d in "$out"/ragv2-backup-*; do
    [ -d "$d" ] && printf '%s\n' "$d"
  done | sort | tail -n 1
}

manifest_field() {
  "$PYTHON_BIN" - "$1" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as fh:
    data = json.load(fh)
cur = data
for part in sys.argv[2].split("."):
    if isinstance(cur, list):
        break
    cur = cur[part]
print(cur if not isinstance(cur, (dict, list)) else json.dumps(cur, sort_keys=True))
PY
}

make_valid_backup() {
  # Run a stub backup into $1/backups and print the backup dir.
  local base="$1"
  mkdir -p "$base"
  if ! run_script bash "$BACKUP_SH" --output "$base/backups" --yes; then
    printf '%s\n' "valid backup fixture failed" >> "$OUT_FILE"
    return 1
  fi
  latest_backup_dir "$base/backups"
}

fix_manifest_file() {
  # Recompute bytes+sha256 for file $2 inside manifest $1 after mutation.
  "$PYTHON_BIN" - "$1" "$2" <<'PY'
import hashlib, json, os, sys
mpath, fname = sys.argv[1], sys.argv[2]
with open(mpath, encoding="utf-8") as fh:
    m = json.load(fh)
fpath = os.path.join(os.path.dirname(mpath), fname)
blob = open(fpath, "rb").read()
for f in m["files"]:
    if f["name"] == fname:
        f["bytes"] = len(blob)
        f["sha256"] = hashlib.sha256(blob).hexdigest()
with open(mpath, "w", encoding="utf-8") as fh:
    json.dump(m, fh, indent=2, sort_keys=True)
    fh.write("\n")
PY
}

expect_restore_rejected_before_stop() {
  local label="$1" dir="$2"
  local rc=0
  : > "$DOCKER_LOG"
  run_script bash "$RESTORE_SH" --from "$dir" --yes || rc=$?
  check_true "$label: exits non-zero" test "$rc" -ne 0
  check_true "$label: no docker stop before validation" docker_log_not_contains "stop"
}

# ---------------------------------------------------------------------------
new_case
out_dir="$CASE_DIR/out"
rc=0
run_script bash "$BACKUP_SH" --output "$out_dir" --dry-run || rc=$?
check_eq "backup dry-run exits 0" "$rc" "0"
check_true "backup dry-run creates no files" test ! -e "$out_dir"
check_true "backup dry-run never stops" docker_log_not_contains "stop"
check_true "backup dry-run discovers gateway via compose ps --all" docker_log_contains "ps --all -q gateway-java"
check_contains "backup dry-run prints plan" "$OUT_FILE" "ragv2_gateway_data"

new_case
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" || rc=$?
check_true "backup without --yes non-TTY fails" test "$rc" -ne 0
check_contains "backup non-TTY message" "$OUT_FILE" "Use --yes for non-interactive backup."
check_true "backup non-TTY never stops" docker_log_not_contains "stop"

new_case
export STUB_RUST_RUNNING=false
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_eq "backup --yes exits 0" "$rc" "0"
bdir="$(latest_backup_dir "$CASE_DIR/out")"
check_true "backup creates timestamped dir" test -n "$bdir"
check_true "backup writes gateway archive" test -f "$bdir/gateway-data.tar.gz"
check_true "backup writes rust archive" test -f "$bdir/rust-index-data.tar.gz"
check_true "backup does not archive .env" test ! -e "$bdir/.env"
check_eq "manifest format_version" "$(manifest_field "$bdir/manifest.json" format_version)" "1"
check_eq "manifest gateway volume" "$(manifest_field "$bdir/manifest.json" volumes.gateway-java)" "ragv2_gateway_data"
check_eq "manifest rust volume" "$(manifest_field "$bdir/manifest.json" volumes.engine-rust)" "ragv2_rust_index_data"
check_eq "manifest include_ollama" "$(manifest_field "$bdir/manifest.json" include_ollama)" "False"
check_contains "manifest services_running gateway only" "$bdir/manifest.json" "gateway-java"
check_eq "manifest services_running excludes stopped rust" "$(manifest_field "$bdir/manifest.json" services_running)" '["gateway-java"]'
# checksums match host sha256sum
gw_sha="$(sha256sum "$bdir/gateway-data.tar.gz" | awk '{print $1}')"
check_contains "manifest gateway sha256 matches" "$bdir/manifest.json" "$gw_sha"
check_true "backup stops only running gateway" docker_log_contains "stop gw-container-1"
check_true "backup does not stop rust (was stopped)" docker_log_not_contains "stop rust-container-1"
check_true "backup restarts only previously running gateway" docker_log_contains "start gw-container-1"
check_true "backup does not start rust" docker_log_not_contains "start rust-container-1"
check_true "backup uses stdout tar streaming (no bind output)" docker_log_contains "-czf -"
check_true "backup never runs down -v" docker_log_not_contains "down"
check_true "backup archives volumes read-only mount" docker_log_contains "ragv2_gateway_data:/data:ro"

new_case
export STUB_OLLAMA_RUNNING=true
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes --include-ollama || rc=$?
check_eq "backup --include-ollama exits 0" "$rc" "0"
bdir="$(latest_backup_dir "$CASE_DIR/out")"
check_true "backup writes ollama archive" test -f "$bdir/ollama-data.tar.gz"
check_eq "manifest include_ollama true" "$(manifest_field "$bdir/manifest.json" include_ollama)" "True"
check_contains "manifest lists ollama service running" "$bdir/manifest.json" "ollama"
check_true "ollama discovered by label filter" docker_log_contains "label=com.docker.compose.service=ollama"
check_true "ollama container stopped when running" docker_log_contains "stop ollama-container-1"

new_case
export STUB_OLLAMA_ID=""
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes --include-ollama || rc=$?
check_true "backup --include-ollama without container fails" test "$rc" -ne 0
check_true "missing ollama never stops gateway" docker_log_not_contains "stop gw-container-1"

new_case
export STUB_FAIL_TAR_FOR="rust_index_data"
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_true "backup archive failure exits non-zero" test "$rc" -ne 0
check_true "backup failure restarts previously running" docker_log_contains "start gw-container-1"

new_case
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes --project customproj || rc=$?
check_eq "backup --project exits 0" "$rc" "0"
check_true "backup --project forwards -p customproj" docker_log_contains "-p customproj"
check_contains "backup --project-directory points at repo root" "$DOCKER_LOG" "--project-directory $REPO_ROOT"

new_case
export COMPOSE_PROJECT_NAME=envproj
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_eq "backup COMPOSE_PROJECT_NAME exits 0" "$rc" "0"
check_true "backup forwards COMPOSE_PROJECT_NAME as -p" docker_log_contains "-p envproj"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --dry-run || rc=$?
check_eq "restore dry-run exits 0" "$rc" "0"
check_true "restore dry-run never stops" docker_log_not_contains "stop"
check_true "restore dry-run never starts" docker_log_not_contains "start"
check_true "restore dry-run never extracts" docker_log_not_contains "tar -C /data -xzf"

new_case
rc=0
run_script bash "$RESTORE_SH" --from "$CASE_DIR/does-not-exist" --yes || rc=$?
check_true "restore missing manifest fails" test "$rc" -ne 0
check_true "restore missing manifest never stops" docker_log_not_contains "stop"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
"$PYTHON_BIN" - "$bdir/manifest.json" <<'PY'
import json, sys
p = sys.argv[1]
m = json.load(open(p, encoding="utf-8"))
m["format_version"] = 2
json.dump(m, open(p, "w", encoding="utf-8"), indent=2, sort_keys=True)
PY
expect_restore_rejected_before_stop "restore wrong format_version" "$bdir"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
printf 'XAGV2STUBTAR:gateway-data\n' > /dev/null 2>&1 || true
# Same-length mutation: checksum (and tar) would fail; sha check fires first.
"$PYTHON_BIN" - "$bdir/gateway-data.tar.gz" <<'PY'
import sys
p = sys.argv[1]
data = bytearray(open(p, "rb").read())
data[0] = ord("X")
open(p, "wb").write(bytes(data))
PY
expect_restore_rejected_before_stop "restore checksum mismatch" "$bdir"
check_contains "restore checksum mismatch message" "$OUT_FILE" "Checksum mismatch"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
printf 'extra' >> "$bdir/gateway-data.tar.gz"
expect_restore_rejected_before_stop "restore byte-size mismatch" "$bdir"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
printf 'not-a-real-tar-archive-content!!' > "$bdir/rust-index-data.tar.gz"
fix_manifest_file "$bdir/manifest.json" "rust-index-data.tar.gz"
expect_restore_rejected_before_stop "restore corrupt tar" "$bdir"
check_contains "restore corrupt tar message" "$OUT_FILE" "integrity"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
export STUB_GATEWAY_VOLUME="otherproj_gateway_data"
expect_restore_rejected_before_stop "restore volume mismatch" "$bdir"
check_contains "volume mismatch error names both" "$OUT_FILE" "Backup volume name 'ragv2_gateway_data' does not match current volume 'otherproj_gateway_data' for gateway-java."

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
export STUB_RUST_RUNNING=false
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore --yes exits 0" "$rc" "0"
check_true "restore stops running gateway" docker_log_contains "stop gw-container-1"
check_true "restore does not stop already-stopped rust" docker_log_not_contains "stop rust-container-1"
check_true "restore restarts only previously running" docker_log_contains "start gw-container-1"
check_true "restore does not start rust" docker_log_not_contains "start rust-container-1"
check_true "restore chowns 10001" docker_log_contains "chown -R 10001:10001 /data"
check_true "restore extracts from stdin" docker_log_contains "tar -C /data -xzf -"
check_true "restore never runs down -v" docker_log_not_contains "down"

new_case
export STUB_OLLAMA_RUNNING=true
# Backup including ollama so manifest has ollama volume+file.
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out2" --yes --include-ollama || rc=$?
bdir="$(latest_backup_dir "$CASE_DIR/out2")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore with ollama exits 0" "$rc" "0"
check_true "restore ollama extracted to /root/.ollama" docker_log_contains "/root/.ollama"
check_true "restore stops ollama when running" docker_log_contains "stop ollama-container-1"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" || rc=$?
check_true "restore without --yes non-TTY fails" test "$rc" -ne 0
check_contains "restore non-TTY message" "$OUT_FILE" "Use --yes"
check_true "restore non-TTY never stops" docker_log_not_contains "stop"

new_case
rc=0
run_script bash "$RESTORE_SH" --yes || rc=$?
check_true "restore without --from fails" test "$rc" -ne 0

new_case
rc=0
run_script bash "$BACKUP_SH" --help || rc=$?
check_eq "backup --help exits 0" "$rc" "0"
check_contains "backup help shows usage" "$OUT_FILE" "Usage:"
check_contains "backup help mentions --include-ollama" "$OUT_FILE" "--include-ollama"

new_case
rc=0
run_script bash "$RESTORE_SH" --help || rc=$?
check_eq "restore --help exits 0" "$rc" "0"
check_contains "restore help shows usage" "$OUT_FILE" "Usage:"
check_contains "restore help mentions --from" "$OUT_FILE" "--from"

# --- Review regressions (C1/I2/M1/M4/M5) -----------------------------------
new_case
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --dry-run || rc=$?
check_eq "backup dry-run (review) exits 0" "$rc" "0"
check_not_contains "backup dry-run has no empty ollama= suffix" "$OUT_FILE" "ollama="

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --dry-run || rc=$?
check_eq "restore dry-run (review) exits 0" "$rc" "0"
check_not_contains "restore dry-run has no empty ollama= suffix" "$OUT_FILE" "ollama="

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
export STUB_FAIL_EXTRACT=1
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_true "restore extract failure exits non-zero" test "$rc" -ne 0
check_not_contains "restore extract failure prints no success" "$OUT_FILE" "Restore complete"
check_true "restore extract failure restarts previously running" docker_log_contains "start gw-container-1"
check_true "restore extract helper propagates errors (set -e)" docker_log_contains "set -e;"

new_case
export STUB_FAIL_RUNNING_INSPECT_FOR="gw-container-1"
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_true "backup running-inspect failure exits non-zero" test "$rc" -ne 0
check_true "backup running-inspect failure never stops" docker_log_not_contains "stop "
check_true "backup running-inspect failure creates no backup dir" test -z "$(latest_backup_dir "$CASE_DIR/out")"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
export STUB_FAIL_RUNNING_INSPECT_FOR="rust-container-1"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_true "restore running-inspect failure exits non-zero" test "$rc" -ne 0
check_true "restore running-inspect failure never stops" docker_log_not_contains "stop "
check_true "restore running-inspect failure never extracts" docker_log_not_contains "-xzf -"

new_case
export STUB_FAIL_STOP_FOR="rust-container-1"
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_true "backup stop failure exits non-zero" test "$rc" -ne 0
check_true "backup stop failure never archives" docker_log_not_contains "-czf -"
check_true "backup stop failure restarts already-stopped gateway" docker_log_contains "start gw-container-1"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes --project customproj || rc=$?
check_eq "restore --project exits 0" "$rc" "0"
check_true "restore --project forwards -p customproj" docker_log_contains "-p customproj"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
export COMPOSE_PROJECT_NAME=envproj
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore COMPOSE_PROJECT_NAME exits 0" "$rc" "0"
check_true "restore forwards COMPOSE_PROJECT_NAME as -p" docker_log_contains "-p envproj"

new_case
export STUB_OLLAMA_RUNNING=true
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out2" --yes --include-ollama || rc=$?
bdir="$(latest_backup_dir "$CASE_DIR/out2")"
: > "$DOCKER_LOG"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore ollama (review) exits 0" "$rc" "0"
if grep -F -- "/root/.ollama" "$DOCKER_LOG" | grep -Fq -- "chown"; then
  not_ok "restore ollama extract omits chown"
else
  ok "restore ollama extract omits chown"
fi
check_true "restore ollama extract propagates errors (set -e)" docker_log_contains "set -e;"

new_case
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out2" --yes --include-ollama || rc=$?
bdir="$(latest_backup_dir "$CASE_DIR/out2")"
: > "$DOCKER_LOG"
export STUB_OLLAMA_ID=""
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_true "restore missing ollama container exits non-zero" test "$rc" -ne 0
check_true "restore missing ollama never stops" docker_log_not_contains "stop "
check_contains "restore missing ollama error mentions ollama" "$OUT_FILE" "Ollama container not found"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
if command -v cygpath >/dev/null 2>&1; then
  win_from="$(cygpath -m "$bdir")"
  : > "$DOCKER_LOG"
  rc=0
  run_script bash "$RESTORE_SH" --from "$win_from" --yes || rc=$?
  check_eq "restore accepts Windows drive-letter --from" "$rc" "0"
  check_contains "restore windows path prints success" "$OUT_FILE" "Restore complete"
else
  ok "restore windows drive-letter path (skipped: no cygpath)"
fi

# --- Stopped-container discovery regressions -------------------------------
new_case
export STUB_GATEWAY_RUNNING=false
running_out="$(PATH="$BIN_DIR:$PATH" docker compose --project-directory "$REPO_ROOT" -f "$REPO_ROOT/compose.yaml" ps -q gateway-java | tr -d '\r\n')"
all_out="$(PATH="$BIN_DIR:$PATH" docker compose --project-directory "$REPO_ROOT" -f "$REPO_ROOT/compose.yaml" ps --all -q gateway-java | tr -d '\r\n')"
check_eq "stub compose ps omits stopped container without --all" "$running_out" ""
check_eq "stub compose ps --all includes stopped container" "$all_out" "gw-container-1"

new_case
export STUB_GATEWAY_RUNNING=false
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_eq "backup with stopped gateway exits 0" "$rc" "0"
bdir="$(latest_backup_dir "$CASE_DIR/out")"
check_true "backup with stopped gateway writes gateway archive" test -f "$bdir/gateway-data.tar.gz"
check_eq "backup with stopped gateway manifest rust only" "$(manifest_field "$bdir/manifest.json" services_running)" '["engine-rust"]'
check_true "backup stopped gateway is not stopped" docker_log_not_contains "stop gw-container-1"
check_true "backup running rust is stopped" docker_log_contains "stop rust-container-1"
check_true "backup running rust is restarted" docker_log_contains "start rust-container-1"
check_true "backup stopped gateway is not started" docker_log_not_contains "start gw-container-1"
check_true "backup discovery includes stopped containers" docker_log_contains "ps --all -q gateway-java"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
export STUB_GATEWAY_RUNNING=false
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore with stopped gateway exits 0" "$rc" "0"
check_true "restore with stopped gateway extracts gateway data" docker_log_contains "-xzf -"
check_true "restore stopped gateway is not stopped" docker_log_not_contains "stop gw-container-1"
check_true "restore running rust is stopped" docker_log_contains "stop rust-container-1"
check_true "restore running rust is restarted" docker_log_contains "start rust-container-1"
check_true "restore stopped gateway is not started" docker_log_not_contains "start gw-container-1"
check_true "restore discovery includes stopped containers" docker_log_contains "ps --all -q gateway-java"

new_case
export STUB_GATEWAY_STOPPED_ID="gw-stopped-0"
rc=0
run_script bash "$BACKUP_SH" --output "$CASE_DIR/out" --yes || rc=$?
check_eq "backup prefers running container among multiple IDs" "$rc" "0"
check_true "backup stops running gateway not stopped duplicate" docker_log_contains "stop gw-container-1"
check_true "backup never stops stopped duplicate" docker_log_not_contains "stop gw-stopped-0"
check_true "backup restarts running gateway" docker_log_contains "start gw-container-1"

new_case
bdir="$(make_valid_backup "$CASE_DIR")"
: > "$DOCKER_LOG"
export STUB_GATEWAY_STOPPED_ID="gw-stopped-0"
rc=0
run_script bash "$RESTORE_SH" --from "$bdir" --yes || rc=$?
check_eq "restore prefers running container among multiple IDs" "$rc" "0"
check_true "restore stops running gateway not stopped duplicate" docker_log_contains "stop gw-container-1"
check_true "restore never stops stopped duplicate" docker_log_not_contains "stop gw-stopped-0"
check_true "restore restarts running gateway" docker_log_contains "start gw-container-1"

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
if [ "$FAIL" -gt 0 ]; then exit 1; fi
exit 0
