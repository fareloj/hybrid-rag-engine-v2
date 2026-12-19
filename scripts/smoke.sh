#!/usr/bin/env bash
# Hybrid RAG Engine v2 end-to-end smoke test against a running gateway.
# Env:
#   RAG_BASE_URL  gateway base URL (default http://localhost:8080)
#   RAG_API_KEY   optional API key, sent as Authorization: Bearer (never printed)
set -euo pipefail

BASE_URL="${RAG_BASE_URL:-http://localhost:8080}"
BASE_URL="${BASE_URL%/}"

log() { printf '[ok] %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

command -v curl >/dev/null 2>&1 || fail "curl is required"
if command -v python3 >/dev/null 2>&1 && python3 -c 'import sys' >/dev/null 2>&1; then
  PYTHON_BIN="python3"
elif command -v python >/dev/null 2>&1 && python -c 'import sys' >/dev/null 2>&1; then
  PYTHON_BIN="python"
else
  fail "python3 (or python) is required to parse JSON responses"
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
chmod 700 "$TMP_DIR" 2>/dev/null || true
BODY_FILE="$TMP_DIR/body.json"

AUTH_ARGS=()
if [ -n "${RAG_API_KEY:-}" ]; then
  case "$RAG_API_KEY" in
    *$'\n'*|*$'\r'*) fail "RAG_API_KEY must not contain newline characters" ;;
  esac
  AUTH_HEADER_FILE="$TMP_DIR/auth.header"
  (umask 077; printf 'Authorization: Bearer %s\n' "$RAG_API_KEY" > "$AUTH_HEADER_FILE")
  chmod 600 "$AUTH_HEADER_FILE" 2>/dev/null || true
  AUTH_ARGS=(-H "@${AUTH_HEADER_FILE}")
fi

# Run curl and write the response body to $BODY_FILE; prints the HTTP status code.
request() {
  local method="$1" path="$2" body="${3:-}" content_type="${4:-}"
  local args=(-sS --connect-timeout 5 --max-time 60 -X "$method" -o "$BODY_FILE" -w '%{http_code}')
  if [ -n "$content_type" ]; then
    args+=(-H "Content-Type: ${content_type}")
  fi
  if [ "${#AUTH_ARGS[@]}" -gt 0 ]; then
    args+=("${AUTH_ARGS[@]}")
  fi
  if [ -n "$body" ]; then
    args+=(--data-binary "$body")
  fi
  curl "${args[@]}" "${BASE_URL}${path}"
}

# Public request without Authorization header (health/OpenAPI).
public_request() {
  local path="$1"
  curl -sS --connect-timeout 5 --max-time 15 -o "$BODY_FILE" -w '%{http_code}' "${BASE_URL}${path}"
}

json_check() {
  # json_check <python-expression over d/e> <failure-message> [expected-value]
  local expr="$1" message="$2" expected="${3:-}"
  "$PYTHON_BIN" - "$BODY_FILE" "$expr" "$message" "$expected" <<'PY'
import json
import sys

path, expr, message, expected = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
try:
    with open(path, encoding="utf-8") as fh:
        d = json.load(fh)
    ok = bool(eval(expr, {"d": d, "e": expected}))
except Exception as exc:  # noqa: BLE001
    print(f"FAIL: {message} (invalid JSON: {exc})", file=sys.stderr)
    sys.exit(1)
if not ok:
    print(f"FAIL: {message}", file=sys.stderr)
    sys.exit(1)
PY
}

printf 'Smoke test against %s\n' "$BASE_URL"

code=""
for ((attempt = 1; attempt <= 30; attempt++)); do
  code="$(public_request /healthz || true)"
  if [ "$code" = "200" ]; then
    break
  fi
  sleep 2
done
[ "$code" = "200" ] || fail "gateway not ready at ${BASE_URL}/healthz (last status: ${code:-none})"
json_check 'd.get("status") == "ok"' "/healthz did not return status ok"
log "/healthz"

if ! code="$(public_request /v1/health)"; then
  fail "GET /v1/health request failed"
fi
[ "$code" = "200" ] || fail "GET /v1/health expected 200, got ${code:-none}"
json_check 'd.get("status") == "ok" and d.get("documents") is not None and d.get("chunks") is not None' \
  "GET /v1/health response invalid"
log "/v1/health"

doc_id="smoke-$(date +%s)-$$"
ingest_body="$(printf '{"text":"Warranty policy: the warranty period is 12 months for all products.","filename":"smoke.md","doc_id":"%s"}' "$doc_id")"
if ! code="$(request POST /v1/ingest "$ingest_body" "application/json")"; then
  fail "POST /v1/ingest request failed"
fi
if [ "$code" != "201" ] && [ "$code" != "200" ]; then
  fail "POST /v1/ingest expected 200/201, got ${code:-none}"
fi
json_check 'd.get("doc_id") == e and d.get("status") == "ready" and isinstance(d.get("chunks"), int) and d.get("chunks") >= 1' \
  "POST /v1/ingest response invalid" "$doc_id"
log "POST /v1/ingest (${code}, doc_id=${doc_id})"

query_body='{"question":"What is the warranty period?","top_k":5,"mode":"hybrid"}'
if ! code="$(request POST /v1/query "$query_body" "application/json")"; then
  fail "POST /v1/query request failed"
fi
[ "$code" = "200" ] || fail "POST /v1/query expected 200, got ${code:-none}"
json_check 'isinstance(d.get("answer"), str) and d.get("answer").strip() != "" and isinstance(d.get("sources"), list) and len(d.get("sources")) >= 1 and any(s.get("doc_id") == e for s in d.get("sources", []))' \
  "POST /v1/query response missing answer/sources for ingested document" "$doc_id"
log "POST /v1/query"

if ! code="$(request GET "/v1/documents/${doc_id}")"; then
  fail "GET /v1/documents/${doc_id} request failed"
fi
[ "$code" = "200" ] || fail "GET /v1/documents/${doc_id} expected 200, got ${code:-none}"
json_check 'd.get("doc_id") == e and d.get("status") == "ready"' \
  "GET /v1/documents/{doc_id} response invalid" "$doc_id"
log "GET /v1/documents/{doc_id}"

if ! code="$(request DELETE "/v1/documents/${doc_id}")"; then
  fail "DELETE /v1/documents/${doc_id} request failed"
fi
[ "$code" = "204" ] || fail "DELETE /v1/documents/${doc_id} expected 204, got ${code:-none}"
log "DELETE /v1/documents/{doc_id}"

if ! code="$(request GET "/v1/documents/${doc_id}")"; then
  fail "GET /v1/documents/${doc_id} after delete request failed"
fi
[ "$code" = "404" ] || fail "GET deleted document expected 404, got ${code:-none}"
log "deleted document returns 404"

printf 'Smoke test passed.\n'
