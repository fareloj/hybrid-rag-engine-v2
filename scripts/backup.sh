#!/usr/bin/env bash
# Hybrid RAG Engine v2 validated backup.
# Stops only the stateful services that are running, archives their named
# volumes to stdout tar streams via the gateway image, writes checksummed
# archives plus manifest.json, and restarts exactly the services that were
# previously running. Never archives .env and never runs `down -v`.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

OUTPUT_DIR="$REPO_ROOT/backups"
PROJECT=""
INCLUDE_OLLAMA=0
DRY_RUN=0
ASSUME_YES=0

usage() {
  cat <<'USAGE'
Usage: scripts/backup.sh [options]

Back up the gateway-java and engine-rust data volumes (with a brief stop
of the running stateful services) and write a checksummed manifest.

Options:
  --output DIR          Parent directory for the timestamped backup (default: <repo>/backups)
  --project NAME        Compose project name (default: $COMPOSE_PROJECT_NAME or auto-discovered)
  --include-ollama      Also back up the ollama model volume
  --dry-run             Print the plan without stopping services or writing files
  --yes                 Do not prompt (required for non-interactive runs)
  -h, --help            Show this help

Requires Docker Compose v2 and Python >= 3.6 (python3, falling back to python)
for manifest JSON. The .env file is never archived.
USAGE
}

die() {
  printf 'Error: %s\n' "$*" >&2
  exit 1
}

log() { printf '%s\n' "$*"; }

while [ "$#" -gt 0 ]; do
  case "$1" in
    --output)
      [ "$#" -ge 2 ] || die "Option --output requires a value."
      [ -n "$2" ] || die "Option --output requires a value."
      OUTPUT_DIR="$2"
      shift 2
      ;;
    --output=*)
      OUTPUT_DIR="${1#*=}"
      [ -n "$OUTPUT_DIR" ] || die "Option --output requires a value."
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
    --include-ollama) INCLUDE_OLLAMA=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --yes) ASSUME_YES=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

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

byte_size() {
  local size
  size="$(wc -c < "$1" | tr -d ' ')"
  printf '%s' "$size"
}

GATEWAY_ID="$(discover_container gateway-java)"
RUST_ID="$(discover_container engine-rust)"
IMAGE="$(docker inspect -f '{{.Image}}' "$GATEWAY_ID" | tr -d '\r')"
[ -n "$IMAGE" ] || die "Could not determine the gateway image from container $GATEWAY_ID."
ACTUAL_PROJECT="$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$GATEWAY_ID" | tr -d '\r')"
RESOLVED_PROJECT="$PROJECT"
[ -n "$RESOLVED_PROJECT" ] || RESOLVED_PROJECT="$ACTUAL_PROJECT"

GATEWAY_VOLUME="$(volume_for "$GATEWAY_ID" /data)"
RUST_VOLUME="$(volume_for "$RUST_ID" /data)"
GATEWAY_RUNNING=0; is_running "$GATEWAY_ID" && GATEWAY_RUNNING=1
RUST_RUNNING=0; is_running "$RUST_ID" && RUST_RUNNING=1

OLLAMA_ID=""
OLLAMA_VOLUME=""
OLLAMA_RUNNING=0
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  OLLAMA_ID="$(docker ps -aq --filter "label=com.docker.compose.project=$RESOLVED_PROJECT" --filter "label=com.docker.compose.service=ollama" | tr -d '\r' | head -n 1)" \
    || die "Failed to look up the ollama container for project '$RESOLVED_PROJECT'."
  [ -n "$OLLAMA_ID" ] || die "Ollama container not found for project '$RESOLVED_PROJECT' (--include-ollama requires a running/discoverable ollama service)."
  OLLAMA_VOLUME="$(volume_for "$OLLAMA_ID" /root/.ollama)"
  is_running "$OLLAMA_ID" && OLLAMA_RUNNING=1
fi

SERVICES_RUNNING=()
[ "$GATEWAY_RUNNING" = "1" ] && SERVICES_RUNNING+=("gateway-java")
[ "$RUST_RUNNING" = "1" ] && SERVICES_RUNNING+=("engine-rust")
[ "$OLLAMA_RUNNING" = "1" ] && [ "$INCLUDE_OLLAMA" = "1" ] && SERVICES_RUNNING+=("ollama")

STOPPED=0
RESTARTED=0

restart_previously_running() {
  if [ "$GATEWAY_RUNNING" = "1" ]; then
    docker start "$GATEWAY_ID" >/dev/null || true
  fi
  if [ "$RUST_RUNNING" = "1" ]; then
    docker start "$RUST_ID" >/dev/null || true
  fi
  if [ "$INCLUDE_OLLAMA" = "1" ] && [ "$OLLAMA_RUNNING" = "1" ]; then
    docker start "$OLLAMA_ID" >/dev/null || true
  fi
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
  log "Dry run: no services will be stopped and no files will be written."
  log "Project: ${RESOLVED_PROJECT:-<auto>}"
  volumes_line="Volumes: gateway-java=$GATEWAY_VOLUME engine-rust=$RUST_VOLUME"
  if [ "$INCLUDE_OLLAMA" = "1" ]; then volumes_line="$volumes_line ollama=$OLLAMA_VOLUME"; fi
  log "$volumes_line"
  log "Would stop running services: ${SERVICES_RUNNING[*]:-<none>}"
  log "Would archive gateway-data.tar.gz from $GATEWAY_VOLUME:/data"
  log "Would archive rust-index-data.tar.gz from $RUST_VOLUME:/data"
  if [ "$INCLUDE_OLLAMA" = "1" ]; then
    log "Would archive ollama-data.tar.gz from $OLLAMA_VOLUME:/root/.ollama"
  fi
  log "Would create a timestamped backup directory under $OUTPUT_DIR and write manifest.json."
  RESTARTED=1
  exit 0
fi

if [ "$ASSUME_YES" != "1" ]; then
  if [ ! -t 0 ]; then
    die "Use --yes for non-interactive backup."
  fi
  printf 'Backup will briefly stop gateway-java and engine-rust%s. Proceed? [y/N] ' "$([ "$INCLUDE_OLLAMA" = "1" ] && printf ' and ollama')"
  read -r answer || answer=""
  case "$answer" in
    y|Y|yes|YES) ;;
    *) die "Aborted." ;;
  esac
fi

CREATED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
TIMESTAMP="$(date -u +%Y%m%d-%H%M%S)"
mkdir -p -- "$OUTPUT_DIR"
BACKUP_DIR="$OUTPUT_DIR/ragv2-backup-$TIMESTAMP"
suffix=1
while [ -e "$BACKUP_DIR" ]; do
  BACKUP_DIR="$OUTPUT_DIR/ragv2-backup-$TIMESTAMP-$suffix"
  suffix=$((suffix + 1))
done
mkdir -- "$BACKUP_DIR"

log "Stopping running stateful services..."
if [ "$GATEWAY_RUNNING" = "1" ]; then docker stop "$GATEWAY_ID" >/dev/null; STOPPED=1; fi
if [ "$RUST_RUNNING" = "1" ]; then docker stop "$RUST_ID" >/dev/null; STOPPED=1; fi
if [ "$INCLUDE_OLLAMA" = "1" ] && [ "$OLLAMA_RUNNING" = "1" ]; then docker stop "$OLLAMA_ID" >/dev/null; STOPPED=1; fi

log "Archiving volumes..."
docker run --rm --user 0 --entrypoint tar -v "$GATEWAY_VOLUME:/data:ro" "$IMAGE" -C /data -czf - . > "$BACKUP_DIR/gateway-data.tar.gz"
docker run --rm --user 0 --entrypoint tar -v "$RUST_VOLUME:/data:ro" "$IMAGE" -C /data -czf - . > "$BACKUP_DIR/rust-index-data.tar.gz"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  docker run --rm --user 0 --entrypoint tar -v "$OLLAMA_VOLUME:/root/.ollama:ro" "$IMAGE" -C /root/.ollama -czf - . > "$BACKUP_DIR/ollama-data.tar.gz"
fi

FILES_SPEC=""
add_file_spec() {
  local name="$1" file="$2"
  local entry="$name:$(byte_size "$file"):$(sha256_of "$file")"
  if [ -z "$FILES_SPEC" ]; then FILES_SPEC="$entry"; else FILES_SPEC="$FILES_SPEC,$entry"; fi
}
add_file_spec "gateway-data.tar.gz" "$BACKUP_DIR/gateway-data.tar.gz"
add_file_spec "rust-index-data.tar.gz" "$BACKUP_DIR/rust-index-data.tar.gz"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  add_file_spec "ollama-data.tar.gz" "$BACKUP_DIR/ollama-data.tar.gz"
fi

VOLUMES_SPEC="gateway-java=$GATEWAY_VOLUME,engine-rust=$RUST_VOLUME"
if [ "$INCLUDE_OLLAMA" = "1" ]; then
  VOLUMES_SPEC="$VOLUMES_SPEC,ollama=$OLLAMA_VOLUME"
fi

RUNNING_CSV=""
for svc in ${SERVICES_RUNNING[@]+"${SERVICES_RUNNING[@]}"}; do
  if [ -z "$RUNNING_CSV" ]; then RUNNING_CSV="$svc"; else RUNNING_CSV="$RUNNING_CSV,$svc"; fi
done

"$PYTHON_BIN" - "$BACKUP_DIR/manifest.json.tmp" "$CREATED_AT" "$VOLUMES_SPEC" "$FILES_SPEC" "$INCLUDE_OLLAMA" "$RUNNING_CSV" <<'PY'
import json, sys
out, created_at, volumes_spec, files_spec, include_ollama, running_csv = sys.argv[1:7]
volumes = {}
for pair in volumes_spec.split(","):
    if pair:
        key, value = pair.split("=", 1)
        volumes[key] = value
files = []
for entry in files_spec.split(","):
    if entry:
        name, size, sha = entry.split(":")
        files.append({"name": name, "bytes": int(size), "sha256": sha})
manifest = {
    "format_version": 1,
    "created_at": created_at,
    "volumes": volumes,
    "files": files,
    "include_ollama": include_ollama == "1",
    "services_running": [s for s in running_csv.split(",") if s],
}
with open(out, "w", encoding="utf-8") as fh:
    json.dump(manifest, fh, indent=2, sort_keys=True)
    fh.write("\n")
PY
mv -- "$BACKUP_DIR/manifest.json.tmp" "$BACKUP_DIR/manifest.json"

restart_previously_running
STOPPED=0

log "Backup created: $BACKUP_DIR"
