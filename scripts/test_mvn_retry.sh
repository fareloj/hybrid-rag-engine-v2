#!/usr/bin/env bash
# Tests for gateway-java/mvn-retry.sh using a stub mvn on PATH.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
WRAPPER="$REPO_ROOT/gateway-java/mvn-retry.sh"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT

BIN_DIR="$TMP_ROOT/bin"
mkdir -p "$BIN_DIR"
cat > "$BIN_DIR/mvn" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$MVN_STUB_LOG"
if [ -n "${STUB_MESSAGE:-}" ]; then
  printf '%s\n' "$STUB_MESSAGE" >&2
fi
count="$(wc -l < "$MVN_STUB_LOG" | tr -d '[:space:]')"
fail_count="${FAIL_COUNT:-0}"
if [ "$count" -le "$fail_count" ]; then
  exit "${FAIL_EXIT:-1}"
fi
exit 0
STUB
chmod +x "$BIN_DIR/mvn"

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

new_case() {
  CASE_NUM=$((CASE_NUM + 1))
  CASE_DIR="$TMP_ROOT/case$CASE_NUM"
  mkdir -p "$CASE_DIR"
  STUB_LOG="$CASE_DIR/mvn.log"
  OUT_FILE="$CASE_DIR/output.txt"
}

# Runs the wrapper in a clean environment with the stub mvn first on PATH.
# Usage: run_wrapper [NAME=VALUE ...] -- [mvn args...]
run_wrapper() {
  local assignments=() arg rc=0
  while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do
    assignments+=("$1")
    shift
  done
  if [ "$#" -gt 0 ]; then
    shift
  fi
  (
    unset MVN_RETRY_ATTEMPTS MVN_RETRY_BASE_DELAY FAIL_COUNT FAIL_EXIT
    export PATH="$BIN_DIR:$PATH"
    export MVN_STUB_LOG="$STUB_LOG"
    for arg in "${assignments[@]}"; do
      export "$arg"
    done
    sh "$WRAPPER" "$@"
  ) >"$OUT_FILE" 2>&1 || rc=$?
  return "$rc"
}

check_calls() {
  local label="$1" expected="$2" actual=0
  if [ -f "$STUB_LOG" ]; then
    actual="$(wc -l < "$STUB_LOG" | tr -d '[:space:]')"
  fi
  check_eq "$label" "$actual" "$expected"
}

# 1. First attempt succeeds.
new_case
rc=0
run_wrapper -- -q test || rc=$?
check_eq "first attempt succeeds: exit 0" "$rc" "0"
check_calls "first attempt succeeds: one mvn call" "1"
if [ -f "$STUB_LOG" ] && grep -Fq -- "-B -q test" "$STUB_LOG"; then
  ok "first attempt succeeds: forwards -B and arguments"
else
  not_ok "first attempt succeeds: forwards -B and arguments"
fi

# 2. Succeeds on the third attempt with zero base delay.
new_case
rc=0
run_wrapper FAIL_COUNT=2 MVN_RETRY_ATTEMPTS=4 MVN_RETRY_BASE_DELAY=0 -- -q test || rc=$?
check_eq "third attempt succeeds: exit 0" "$rc" "0"
check_calls "third attempt succeeds: three mvn calls" "3"
if [ -f "$OUT_FILE" ] && grep -Fq "attempt 3/4" "$OUT_FILE" && grep -Fq "failed with exit code 1" "$OUT_FILE"; then
  ok "third attempt succeeds: logs failed attempts and final success"
else
  not_ok "third attempt succeeds: logs failed attempts and final success"
fi

# 3. Exhausted attempts fail with the last Maven exit code.
new_case
rc=0
run_wrapper FAIL_COUNT=9 MVN_RETRY_ATTEMPTS=3 MVN_RETRY_BASE_DELAY=0 FAIL_EXIT=7 -- -q test || rc=$?
check_eq "exhausted attempts: exits with last Maven status" "$rc" "7"
check_calls "exhausted attempts: exactly three mvn calls" "3"
if [ -f "$OUT_FILE" ] && grep -Fq "giving up after 3 attempt(s)" "$OUT_FILE"; then
  ok "exhausted attempts: reports final failure"
else
  not_ok "exhausted attempts: reports final failure"
fi

# 4. Invalid retry settings are rejected with exit 2 before invoking Maven.
new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=0 -- -q test || rc=$?
check_eq "invalid attempts=0: exit 2" "$rc" "2"
check_calls "invalid attempts=0 makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=abc MVN_RETRY_BASE_DELAY=0 -- -q test || rc=$?
check_eq "invalid attempts=abc: exit 2" "$rc" "2"
check_calls "invalid attempts=abc makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=2 MVN_RETRY_BASE_DELAY=-1 -- -q test || rc=$?
check_eq "invalid negative base delay: exit 2" "$rc" "2"
check_calls "invalid negative base delay makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=2 MVN_RETRY_BASE_DELAY=1.5 -- -q test || rc=$?
check_eq "invalid fractional base delay: exit 2" "$rc" "2"
check_calls "invalid fractional base delay makes no mvn call" "0"

# 5. Oversized numbers are bounded before arithmetic and never false-succeed.
new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=12345678901234567890123456789012345678901234567890 -- -q test || rc=$?
check_eq "huge attempts: exit 2" "$rc" "2"
check_calls "huge attempts makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=101 MVN_RETRY_BASE_DELAY=0 -- -q test || rc=$?
check_eq "attempts above 100: exit 2" "$rc" "2"
check_calls "attempts above 100 makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=2 MVN_RETRY_BASE_DELAY=12345678901234567890123456789012345678901234567890 -- -q test || rc=$?
check_eq "huge delay: exit 2" "$rc" "2"
check_calls "huge delay makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=2 MVN_RETRY_BASE_DELAY=3601 -- -q test || rc=$?
check_eq "delay above 3600: exit 2" "$rc" "2"
check_calls "delay above 3600 makes no mvn call" "0"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=100 MVN_RETRY_BASE_DELAY=0 -- -q test || rc=$?
check_eq "max attempts=100 is accepted" "$rc" "0"
check_calls "max attempts=100: one mvn call" "1"

new_case
rc=0
run_wrapper MVN_RETRY_ATTEMPTS=2 MVN_RETRY_BASE_DELAY=3600 -- -q test || rc=$?
check_eq "max delay=3600 is accepted" "$rc" "0"
check_calls "max delay=3600: one mvn call" "1"

# 6. Wrapper logs only attempts/status, never arguments, and keeps Maven output.
new_case
rc=0
run_wrapper STUB_MESSAGE="maven-own-output-visible" -- -q -Dpassword=super-secret-value test || rc=$?
check_eq "argument redaction: exit 0" "$rc" "0"
check_calls "argument redaction: one mvn call" "1"
if [ -f "$STUB_LOG" ] && grep -Fq -- "-Dpassword=super-secret-value" "$STUB_LOG"; then
  ok "argument redaction: arguments still forwarded to mvn"
else
  not_ok "argument redaction: arguments still forwarded to mvn"
fi
if [ -f "$OUT_FILE" ] && grep -Fq "maven-own-output-visible" "$OUT_FILE"; then
  ok "argument redaction: Maven output remains visible"
else
  not_ok "argument redaction: Maven output remains visible"
fi
if [ -f "$OUT_FILE" ] && grep -Fq "super-secret-value" "$OUT_FILE"; then
  not_ok "argument redaction: wrapper output hides argument values"
else
  ok "argument redaction: wrapper output hides argument values"
fi
if [ -f "$OUT_FILE" ] && grep -Fq -- "-Dpassword" "$OUT_FILE"; then
  not_ok "argument redaction: wrapper output hides argument flags"
else
  ok "argument redaction: wrapper output hides argument flags"
fi
if [ -f "$OUT_FILE" ] && grep -Fq "attempt 1/5" "$OUT_FILE"; then
  ok "argument redaction: attempt counts still logged"
else
  not_ok "argument redaction: attempt counts still logged"
fi

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
