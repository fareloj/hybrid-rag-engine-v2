#!/usr/bin/env bash
# Hybrid RAG Engine v2 validated restore.
# Validates the manifest (format, byte sizes, host SHA-256, tar integrity
# via a helper container) and requires manifest volume names to equal the
# currently discovered volumes BEFORE stopping anything. Then stops only
# previously running stateful services, extracts archives (clearing each
# volume first, restoring 10001:10001 ownership for gateway/rust), and
# restarts exactly the services that were running. Never runs `down -v`.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

FROM_DIR=""
PROJECT=""
DRY_RUN=0
ASSUME_YES=0

usage() {
  cat <<'USAGE'
Usage: scripts/restore.sh --from DIR [options]

Restore gateway-java and engine-rust data volumes from a backup directory
created by scripts/backup.sh. Validation (manifest format, sizes,
checksums, tar integrity, current-volume match) happens before any
service is stopped.

Options:
  --from DIR            Backup directory containing manifest.json (required)
  --project NAME        Compose project name (default: $COMPOSE_PROJECT_NAME or auto-discovered)
  --dry-run             Validate and print actions without stopping or extracting
  --yes                 Do not prompt (required for non-interactive runs)
  -h, --help            Show this help

Requires Docker Compose v2 and Python >= 3.6 (python3, falling back to python)
for manifest JSON.
USAGE
}

die() {
  printf 'Error: %s\n' "$*" >&2
  exit 1
}

log() { printf '%s\n' "$*"; }

while [ "$#" -gt 0 ]; do
  case "$1" in
    --from)
      [ "$#" -ge 2 ] || die "Option --from requires a value."
      [ -n "$2" ] || die "Option --from requires a value."
      FROM_DIR="$2"
      shift 2
      ;;
    --from=*)
      FROM_DIR="${1#*=}"
      [ -n "$FROM_DIR" ] || die "Option --from requires a value."
      shift
      ;;
    --project)
      [ "$#" -ge 2 ] || die "Option --project requires a value."
      [ -n "$2" ] || die "Option --project requires a value."
      PROJECT="$2"
      shift 2
      ;;
    --project=*)
      PROJECT="${1#*=}"
      [ -n "$PROJECT" ] || die "Option --project requires a value."
      shift
      ;;
    --dry-run) DRY_RUN=1; shift ;;
    --yes) ASSUME_YES=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

[ -n "$FROM_DIR" ] || die "--from DIR is required."
[ -d "$FROM_DIR" ] || die "Backup directory not found: $FROM_DIR"
# Canonicalize (handles relative paths and Windows drive-letter paths
# such as C:/backups/... under Git Bash as well as /c/... forms).
FROM_DIR="$(cd -- "$FROM_DIR" && pwd)" || die "Backup directory not found: $FROM_DIR"
MANIFEST_FILE="$FROM_DIR/manifest.json"
[ -f "$MANIFEST_FILE" ] || die "Backup manifest not found: $MANIFEST_FILE"

if [ -z "$PROJECT" ] && [ -n "${COMPOSE_PROJECT_NAME:-}" ]; then
  PROJECT="$COMPOSE_PROJECT_NAME"
fi

command -v docker >/dev/null 2>&1 || die "Docker CLI is required."
PY_PROBE='import sys; raise SystemExit(0 if sys.version_info >= (3, 6) else 1)'
if command -v python3 >/dev/null 2>&1 && python3 -c "$PY_PROBE" >/dev/null 2>&1; then
  PYTHON_BIN="python3"
elif command -v python >/dev/null 2>&1 && python -c "$PY_PROBE" >/dev/null 2>&1; then
  PYTHON_BIN="python"
else
  die "Python 3 (>= 3.6; python3 or python) is required for manifest JSON."
fi

COMPOSE_BASE=(docker compose --project-directory "$REPO_ROOT")
if [ -n "$PROJECT" ]; then
  COMPOSE_BASE+=(-p "$PROJECT")
fi
COMPOSE_BASE+=(-f "$REPO_ROOT/compose.yaml")

discover_container() {
  local service="$1" ids id first_id="" running_id="" state
  ids="$("${COMPOSE_BASE[@]}" ps --all -q "$service" | tr -d '\r')" \
    || die "Failed to discover containers for service '$service' (docker compose ps --all)."
  while IFS= read -r id; do
    [ -n "$id" ] || continue
    [ -n "$first_id" ] || first_id="$id"
    state="$(docker inspect -f '{{.State.Running}}' "$id" 2>/dev/null | tr -d '\r')" || state=""
    if [ "$state" = "true" ]; then
      running_id="$id"
      break
    fi
  done <<EOF
$ids
EOF
  if [ -n "$running_id" ]; then
    printf '%s' "$running_id"
    return 0
  fi
  if [ -n "$first_id" ]; then
    printf '%s' "$first_id"
    return 0
  fi
  die "Container for service '$service' not found. Is the stack running (docker compose ps --all)?"
}

volume_for() {
  local container_id="$1" destination="$2" mounts line vol dest
  mounts="$(docker inspect -f '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}}:{{.Destination}}{{"\n"}}{{end}}{{end}}' "$container_id")"
  while IFS= read -r line; do
    line="${line%$'\r'}"
    [ -n "$line" ] || continue
    vol="${line%%:*}"
    dest="${line#*:}"
    if [ "$dest" = "$destination" ]; then
      printf '%s' "$vol"
      return 0
    fi
  done <<EOF
$mounts
EOF
  die "No volume mounted at '$destination' on container $container_id."
}

is_running() {
  local container_id="$1" state
  state="$(docker inspect -f '{{.State.Running}}' "$container_id" | tr -d '\r')" \
    || die "Failed to inspect running state of container $container_id."
  case "$state" in
    true) return 0 ;;
    false) return 1 ;;
    *) die "Unexpected running state '$state' for container $container_id (expected true or false)." ;;
  esac
}

wait_healthy() {
  local container_id="$1" service_name="$2" status="" waited=0
  while [ "$waited" -lt 120 ]; do
    status="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id" | tr -d '\r')"
    if [ "$status" = "healthy" ] || [ "$status" = "running" ]; then
      return 0
    fi
    sleep 2
    waited=$((waited + 2))
  done
  die "Timed out waiting for $service_name to become healthy."
}

sha256_of() {
  local file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -- "$file" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 -- "$file" | awk '{print $1}'
  else
    die "sha256sum or shasum is required to checksum archives."
  fi
}

# --- Parse the manifest with Python (structure, format, presence, sizes).
# Emits TSV lines consumed below; exits non-zero with a clear error on any
# problem. Checksums are verified host-side by sha256sum/shasum.
MANIFEST_SPEC="$("$PYTHON_BIN" - "$MANIFEST_FILE" "$FROM_DIR" <<'PY'
import json, os, sys
mpath, bdir = sys.argv[1], sys.argv[2]
try:
    with open(mpath, encoding="utf-8") as fh:
        m = json.load(fh)
except Exception as exc:
    print(f"Invalid backup manifest: {exc}", file=sys.stderr)
    sys.exit(1)
if m.get("format_version") != 1:
    print("Unsupported backup manifest format_version (expected 1).", file=sys.stderr)
    sys.exit(1)
volumes = m.get("volumes") or {}
for svc in ("gateway-java", "engine-rust"):
    if not volumes.get(svc):
        print(f"Backup manifest is missing the '{svc}' volume.", file=sys.stderr)
        sys.exit(1)
files = {f.get("name"): f for f in (m.get("files") or [])}
required = ["gateway-data.tar.gz", "rust-index-data.tar.gz"]
include_ollama = bool(m.get("include_ollama")) or "ollama-data.tar.gz" in files
if include_ollama:
    required.append("ollama-data.tar.gz")
for name in required:
    entry = files.get(name)
    if entry is None:
        print(f"Backup manifest does not list required archive '{name}'.", file=sys.stderr)
        sys.exit(1)
    fpath = os.path.join(bdir, name)
    if not os.path.isfile(fpath):
        print(f"Backup archive missing: {name}", file=sys.stderr)
        sys.exit(1)
    actual = os.path.getsize(fpath)
    if entry.get("bytes") != actual:
        print(f"Byte size mismatch for {name}: manifest {entry.get('bytes')} != actual {actual}.", file=sys.stderr)
        sys.exit(1)
    if not entry.get("sha256"):
        print(f"Backup manifest is missing sha256 for '{name}'.", file=sys.stderr)
        sys.exit(1)
print("VOLUME\tgateway-java\t" + volumes["gateway-java"])
print("VOLUME\tengine-rust\t" + volumes["engine-rust"])
if include_ollama:
    if not volumes.get("ollama"):
        print("Backup manifest is missing the 'ollama' volume.", file=sys.stderr)
        sys.exit(1)
    print("VOLUME\tollama\t" + volumes["ollama"])
for name in required:
    e = files[name]
    print(f"FILE\t{name}\t{e['bytes']}\t{e['sha256']}")
print("INCLUDE_OLLAMA\t" + ("1" if include_ollama else "0"))
PY
)"

MANIFEST_GATEWAY_VOLUME=""
MANIFEST_RUST_VOLUME=""
MANIFEST_OLLAMA_VOLUME=""
INCLUDE_OLLAMA=0
while IFS="$(printf '\t')" read -r kind a b c; do
  # Windows Python emits CRLF on stdout; strip a trailing CR from fields.
  a="${a%$'\r'}"; b="${b%$'\r'}"; c="${c%$'\r'}"
  case "$kind" in
    VOLUME)
      case "$a" in
        gateway-java) MANIFEST_GATEWAY_VOLUME="$b" ;;
        engine-rust) MANIFEST_RUST_VOLUME="$b" ;;
        ollama) MANIFEST_OLLAMA_VOLUME="$b" ;;
      esac
      ;;
    FILE)
      case "$a" in
        gateway-data.tar.gz) MANIFEST_GATEWAY_SHA="$c" ;;
        rust-index-data.tar.gz) MANIFEST_RUST_SHA="$c" ;;
        ollama-data.tar.gz) MANIFEST_OLLAMA_SHA="$c" ;;
      esac
      ;;
    INCLUDE_OLLAMA) INCLUDE_OLLAMA="$a" ;;
  esac
done <<EOF
$MANIFEST_SPEC
EOF

GATEWAY_ID="$(discover_container gateway-java)"
RUST_ID="$(discover_container engine-rust)"
IMAGE="$(docker inspect -f '{{.Image}}' "$GATEWAY_ID" | tr -d '\r')"
[ -n "$IMAGE" ] || die "Could not determine the gateway image from container $GATEWAY_ID."
ACTUAL_PROJECT="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$GATEWAY_ID" | tr -d '\r')"
RESOLVED_PROJECT="$PROJECT"
[ -n "$RESOLVED_PROJECT" ] || RESOLVED_PROJECT="$ACTUAL_PROJECT"

# Current-vs-manifest volume match: abort before stopping anything.
CURRENT_GATEWAY_VOLUME="$(volume_for "$GATEWAY_ID" /data)"
CURRENT_RUST_VOLUME="$(volume_for "$RUST_ID" /data)"
if [ "$MANIFEST_GATEWAY_VOLUME" != "$CURRENT_GATEWAY_VOLUME" ]; then
  die "Backup volume name '$MANIFEST_GATEWAY_VOLUME' does not match current volume '$CURRENT_GATEWAY_VOLUME' for gateway-java."
fi
if [ "$MANIFEST_RUST_VOLUME" != "$CURRENT_RUST_VOLUME" ]; then
  die "Backup volume name '$MANIFEST_RUST_VOLUME' does not match current volume '$CURRENT_RUST_VOLUME' for engine-rust."
fi

OLLAMA_ID=""
CURRENT_OLLAMA_VOLUME=""
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  OLLAMA_ID="$(docker ps -aq --filter "label=com.docker.compose.project=$RESOLVED_PROJECT" --filter "label=com.docker.compose.service=ollama" | tr -d '\r' | head -n 1)" \
    || die "Failed to look up the ollama container for project '$RESOLVED_PROJECT'."
  [ -n "$OLLAMA_ID" ] || die "Ollama container not found for project '$RESOLVED_PROJECT' but the backup includes ollama data."
  CURRENT_OLLAMA_VOLUME="$(volume_for "$OLLAMA_ID" /root/.ollama)"
  if [ "$MANIFEST_OLLAMA_VOLUME" != "$CURRENT_OLLAMA_VOLUME" ]; then
    die "Backup volume name '$MANIFEST_OLLAMA_VOLUME' does not match current volume '$CURRENT_OLLAMA_VOLUME' for ollama."
  fi
fi

GATEWAY_RUNNING=0; is_running "$GATEWAY_ID" && GATEWAY_RUNNING=1
RUST_RUNNING=0; is_running "$RUST_ID" && RUST_RUNNING=1
OLLAMA_RUNNING=0
if [ "$INCLUDE_OLLAMA" = "1" ]; then is_running "$OLLAMA_ID" && OLLAMA_RUNNING=1; fi

# Host checksum verification, still before stopping anything.
check_checksum() {
  local file_name="$1" expected="$2" actual
  actual="$(sha256_of "$FROM_DIR/$file_name")"
  if [ "$actual" != "$expected" ]; then
    die "Checksum mismatch for $file_name: manifest $expected != actual $actual."
  fi
}
MANIFEST_GATEWAY_SHA="${MANIFEST_GATEWAY_SHA:-}"
MANIFEST_RUST_SHA="${MANIFEST_RUST_SHA:-}"
MANIFEST_OLLAMA_SHA="${MANIFEST_OLLAMA_SHA:-}"
check_checksum "gateway-data.tar.gz" "$MANIFEST_GATEWAY_SHA"
check_checksum "rust-index-data.tar.gz" "$MANIFEST_RUST_SHA"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  check_checksum "ollama-data.tar.gz" "$MANIFEST_OLLAMA_SHA"
fi

# Tar integrity via the gateway-image helper (stdin; no volume mount).
check_tar() {
  local file_name="$1"
  if ! docker run --rm -i --user 0 --entrypoint sh "$IMAGE" -c 'tar -tzf - >/dev/null' < "$FROM_DIR/$file_name"; then
    die "Archive integrity check failed for $file_name (corrupt tar archive)."
  fi
}
check_tar "gateway-data.tar.gz"
check_tar "rust-index-data.tar.gz"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  check_tar "ollama-data.tar.gz"
fi

STOPPED=0
RESTARTED=0

restart_previously_running() {
  if [ "$GATEWAY_RUNNING" = "1" ]; then docker start "$GATEWAY_ID" >/dev/null || true; fi
  if [ "$RUST_RUNNING" = "1" ]; then docker start "$RUST_ID" >/dev/null || true; fi
  if [ "$INCLUDE_OLLAMA" = "1" ] && [ "$OLLAMA_RUNNING" = "1" ]; then docker start "$OLLAMA_ID" >/dev/null || true; fi
  RESTARTED=1
  if [ "$GATEWAY_RUNNING" = "1" ]; then wait_healthy "$GATEWAY_ID" gateway-java; fi
  if [ "$RUST_RUNNING" = "1" ]; then wait_healthy "$RUST_ID" engine-rust; fi
  if [ "$INCLUDE_OLLAMA" = "1" ] && [ "$OLLAMA_RUNNING" = "1" ]; then wait_healthy "$OLLAMA_ID" ollama; fi
}

on_exit() {
  local rc=$?
  if [ "$STOPPED" = "1" ] && [ "$RESTARTED" = "0" ]; then
    printf 'Restarting previously running services after failure...\n' >&2
    restart_previously_running || true
  fi
  exit "$rc"
}
trap on_exit EXIT

if [ "$DRY_RUN" = "1" ]; then
  log "Dry run: validation passed; no services will be stopped and no data will be extracted."
  restore_line="Would restore from $FROM_DIR into volumes gateway-java=$CURRENT_GATEWAY_VOLUME engine-rust=$CURRENT_RUST_VOLUME"
  stop_line="Would stop gateway-java (running=$GATEWAY_RUNNING) and engine-rust (running=$RUST_RUNNING)"
  if [ "$INCLUDE_OLLAMA" = "1" ]; then
    restore_line="$restore_line ollama=$CURRENT_OLLAMA_VOLUME"
    stop_line="$stop_line and ollama (running=$OLLAMA_RUNNING)"
  fi
  log "$restore_line"
  log "$stop_line."
  RESTARTED=1
  exit 0
fi

if [ "$ASSUME_YES" != "1" ]; then
  if [ ! -t 0 ]; then
    die "Use --yes for non-interactive restore."
  fi
  printf 'Restore will overwrite gateway/engine data from %s. Continue? [y/N] ' "$FROM_DIR"
  read -r answer || answer=""
  case "$answer" in
    y|Y|yes|YES) ;;
    *) die "Aborted." ;;
  esac
fi

log "Stopping running stateful services..."
if [ "$GATEWAY_RUNNING" = "1" ]; then docker stop "$GATEWAY_ID" >/dev/null; STOPPED=1; fi
if [ "$RUST_RUNNING" = "1" ]; then docker stop "$RUST_ID" >/dev/null; STOPPED=1; fi
if [ "$INCLUDE_OLLAMA" = "1" ] && [ "$OLLAMA_RUNNING" = "1" ]; then docker stop "$OLLAMA_ID" >/dev/null; STOPPED=1; fi

log "Extracting archives..."
docker run --rm -i --user 0 --entrypoint sh -v "$CURRENT_GATEWAY_VOLUME:/data" "$IMAGE" -c 'set -e; rm -rf /data/* /data/.[!.]* /data/..?* 2>/dev/null || true; tar -C /data -xzf -; chown -R 10001:10001 /data' < "$FROM_DIR/gateway-data.tar.gz"
docker run --rm -i --user 0 --entrypoint sh -v "$CURRENT_RUST_VOLUME:/data" "$IMAGE" -c 'set -e; rm -rf /data/* /data/.[!.]* /data/..?* 2>/dev/null || true; tar -C /data -xzf -; chown -R 10001:10001 /data' < "$FROM_DIR/rust-index-data.tar.gz"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  docker run --rm -i --user 0 --entrypoint sh -v "$CURRENT_OLLAMA_VOLUME:/root/.ollama" "$IMAGE" -c 'set -e; rm -rf /root/.ollama/* /root/.ollama/.[!.]* /root/.ollama/..?* 2>/dev/null || true; tar -C /root/.ollama -xzf -' < "$FROM_DIR/ollama-data.tar.gz"
fi

restart_previously_running
STOPPED=0

log "Restore complete from $FROM_DIR"
