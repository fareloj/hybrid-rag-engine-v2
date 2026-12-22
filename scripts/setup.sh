#!/usr/bin/env bash
# Guided setup for Hybrid RAG Engine v2.
# Configures cloud AI or local Ollama embeddings (plus demo/cloud answers),
# updates the env file safely, and drives Docker Compose.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ORIGINAL_PWD="$PWD"
EXAMPLE_FILE="$REPO_ROOT/.env.example"

MODE=""
EMBEDDING_TIER=""
GENERATION=""
PROVIDER=""
EMBEDDING_TIER_SET=0
GENERATION_SET=0
PROVIDER_SET=0
ENV_FILE_SET=0
DEV=0
DRY_RUN=0
ASSUME_YES=0
ENV_FILE="$REPO_ROOT/.env"
INTERACTIVE=0
DEMO_ENV_FILE=""

MANAGED_KEYS=()
MANAGED_VALUES=()
SEEN_MANAGED=()
MATCH_INDEX=-1
TARGET_EMBEDDING_MODEL=""
TMP_UPDATE_FILE=""

usage() {
  cat <<'USAGE'
Usage: scripts/setup.sh [options]

Guided setup for Hybrid RAG Engine v2 demo, cloud, or local Ollama embeddings.
With no --mode and a terminal, an interactive menu is shown.

Options:
  --mode demo|cloud|local
  --embedding-tier 0.6b|4b|8b     Local Ollama embedding model tier (default 0.6b)
  --generation demo|cloud         Local answer generation (default demo)
  --provider opencode|generic     Cloud provider preset (default opencode)
  --dev                           Include compose.dev.yaml (local build)
  --dry-run                       Update .env (cloud/local) and print commands without running Docker;
                                  demo mode never reads or modifies .env
  --yes                           Do not prompt; requires --mode (non-interactive)
  --env-file PATH                 Env file to create or update (default: .env; not used with --mode demo)
  -h, --help                      Show this help

Cloud API keys are read from the environment or the existing env file:
  OpenCode preset: OPENCODE_GO_KEY or LLM_API_KEY
  Generic preset:  LLM_API_KEY (EMBEDDING_API_KEY optional only for same-origin embedding URLs)
USAGE
}

die() {
  printf 'Error: %s\n' "$*" >&2
  exit 1
}

cleanup() {
  if [ -n "${TMP_UPDATE_FILE:-}" ] && [ -f "$TMP_UPDATE_FILE" ]; then
    rm -f -- "$TMP_UPDATE_FILE" 2>/dev/null || true
  fi
  if [ -n "${DEMO_ENV_FILE:-}" ] && [ -f "$DEMO_ENV_FILE" ]; then
    rm -f -- "$DEMO_ENV_FILE" 2>/dev/null || true
  fi
}
trap cleanup EXIT

parse_args() {
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --mode)
        [ "$#" -ge 2 ] || die "Option --mode requires a value (demo, cloud, or local)."
        [ -n "$2" ] || die "Option --mode requires a value (demo, cloud, or local)."
        MODE="$2"
        shift 2
        ;;
      --mode=*)
        MODE="${1#*=}"
        [ -n "$MODE" ] || die "Option --mode requires a value (demo, cloud, or local)."
        shift
        ;;
      --embedding-tier)
        [ "$#" -ge 2 ] || die "Option --embedding-tier requires a value (0.6b, 4b, or 8b)."
        [ -n "$2" ] || die "Option --embedding-tier requires a value (0.6b, 4b, or 8b)."
        EMBEDDING_TIER="$2"
        EMBEDDING_TIER_SET=1
        shift 2
        ;;
      --embedding-tier=*)
        EMBEDDING_TIER="${1#*=}"
        [ -n "$EMBEDDING_TIER" ] || die "Option --embedding-tier requires a value (0.6b, 4b, or 8b)."
        EMBEDDING_TIER_SET=1
        shift
        ;;
      --generation)
        [ "$#" -ge 2 ] || die "Option --generation requires a value (demo or cloud)."
        [ -n "$2" ] || die "Option --generation requires a value (demo or cloud)."
        GENERATION="$2"
        GENERATION_SET=1
        shift 2
        ;;
      --generation=*)
        GENERATION="${1#*=}"
        [ -n "$GENERATION" ] || die "Option --generation requires a value (demo or cloud)."
        GENERATION_SET=1
        shift
        ;;
      --provider)
        [ "$#" -ge 2 ] || die "Option --provider requires a value (opencode or generic)."
        [ -n "$2" ] || die "Option --provider requires a value (opencode or generic)."
        PROVIDER="$2"
        PROVIDER_SET=1
        shift 2
        ;;
      --provider=*)
        PROVIDER="${1#*=}"
        [ -n "$PROVIDER" ] || die "Option --provider requires a value (opencode or generic)."
        PROVIDER_SET=1
        shift
        ;;
      --env-file)
        [ "$#" -ge 2 ] || die "Option --env-file requires a path."
        [ -n "$2" ] || die "Option --env-file requires a path."
        ENV_FILE="$2"
        ENV_FILE_SET=1
        shift 2
        ;;
      --env-file=*)
        ENV_FILE="${1#*=}"
        [ -n "$ENV_FILE" ] || die "Option --env-file requires a path."
        ENV_FILE_SET=1
        shift
        ;;
      --dev)
        DEV=1
        shift
        ;;
      --dry-run)
        DRY_RUN=1
        shift
        ;;
      --yes|-y)
        ASSUME_YES=1
        shift
        ;;
      -h|--help)
        usage
        exit 0
        ;;
      --)
        shift
        [ "$#" -eq 0 ] || die "Unexpected positional argument: $1"
        ;;
      -*)
        die "Unknown option: $1"
        ;;
      *)
        die "Unexpected positional argument: $1"
        ;;
    esac
  done
}

resolve_env_file_path() {
  [ -n "$ENV_FILE" ] || die "The env file path must not be empty."
  case "$ENV_FILE" in
    /*) ;;
    [A-Za-z]:[/\\]*) ;;
    *) ENV_FILE="$ORIGINAL_PWD/$ENV_FILE" ;;
  esac
}

get_env_var() {
  printenv "$1" 2>/dev/null || true
}

env_get() {
  local file="$1" key="$2" raw line value=""
  [ -f "$file" ] || return 0
  while IFS= read -r raw || [ -n "$raw" ]; do
    line="${raw%$'\r'}"
    case "$line" in
      ""|\#*) continue ;;
    esac
    if [[ "$line" =~ ^[[:space:]]*(export[[:space:]]+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
      if [ "${BASH_REMATCH[2]}" = "$key" ]; then
        value="${BASH_REMATCH[3]}"
        if [ "${#value}" -ge 2 ]; then
          case "$value" in
            \"*\") value="${value#\"}"; value="${value%\"}" ;;
            \'*\') value="${value#\'}"; value="${value%\'}" ;;
          esac
        fi
      fi
    fi
  done < "$file"
  printf '%s' "$value"
}

find_managed_key() {
  local key="$1" i
  MATCH_INDEX=-1
  for ((i = 0; i < ${#MANAGED_KEYS[@]}; i++)); do
    if [ "${MANAGED_KEYS[$i]}" = "$key" ]; then
      MATCH_INDEX=$i
      return 0
    fi
  done
  return 1
}

manage_key() {
  local key="$1" value="$2" i
  for ((i = 0; i < ${#MANAGED_KEYS[@]}; i++)); do
    if [ "${MANAGED_KEYS[$i]}" = "$key" ]; then
      MANAGED_VALUES[$i]="$value"
      return 0
    fi
  done
  MANAGED_KEYS+=("$key")
  MANAGED_VALUES+=("$value")
}

prompt_line() {
  local prompt="$1" default_value="${2:-}" answer=""
  if [ -n "$default_value" ]; then
    printf '%s [%s]: ' "$prompt" "$default_value" >&2
  else
    printf '%s: ' "$prompt" >&2
  fi
  IFS= read -r answer || true
  if [ -z "$answer" ]; then
    answer="$default_value"
  fi
  printf '%s' "$answer"
}

SECRET_PROMPT_VALUE=""
prompt_secret() {
  local prompt="$1" value=""
  IFS= read -rsp "$prompt" value || true
  printf '\n' >&2
  SECRET_PROMPT_VALUE="$value"
}

interactive_choose_mode() {
  local existing_embedding default_choice="1"
  existing_embedding="$(env_get "$ENV_FILE" EMBEDDING_PROVIDER)"
  if [ "$existing_embedding" = "ollama" ]; then
    default_choice="3"
  fi
  printf 'Select setup mode:\n' >&2
  printf '  1) Quick start demo (no keys, no .env changes)\n' >&2
  printf '  2) Cloud (cloud embeddings + cloud generation)\n' >&2
  printf '  3) Local embeddings (Ollama; demo or cloud generation)\n' >&2
  local choice
  choice="$(prompt_line "Choice" "$default_choice")"
  case "$choice" in
    1|demo|Demo) MODE="demo" ;;
    2|cloud|Cloud) MODE="cloud" ;;
    3|local|Local) MODE="local" ;;
    *) die "Invalid mode choice: $choice" ;;
  esac
}

interactive_choose_tier() {
  local existing_model default_choice="1"
  existing_model="$(env_get "$ENV_FILE" OLLAMA_EMBEDDING_MODEL)"
  case "$existing_model" in
    qwen3-embedding:4b) default_choice="2" ;;
    qwen3-embedding:8b) default_choice="3" ;;
  esac
  printf 'Select local embedding model tier:\n' >&2
  printf '  1) qwen3-embedding:0.6b (~639 MB, default)\n' >&2
  printf '  2) qwen3-embedding:4b (~2.5 GB)\n' >&2
  printf '  3) qwen3-embedding:8b (~4.7 GB)\n' >&2
  local choice
  choice="$(prompt_line "Tier" "$default_choice")"
  case "$choice" in
    1|0.6b|qwen3-embedding:0.6b) EMBEDDING_TIER="0.6b" ;;
    2|4b|qwen3-embedding:4b) EMBEDDING_TIER="4b" ;;
    3|8b|qwen3-embedding:8b) EMBEDDING_TIER="8b" ;;
    *) die "Invalid embedding tier choice: $choice" ;;
  esac
}

interactive_choose_generation() {
  local existing_llm default_choice="1"
  existing_llm="$(env_get "$ENV_FILE" LLM_PROVIDER)"
  if [ "$existing_llm" = "cloud" ]; then
    default_choice="2"
  fi
  printf 'Select local answer generation:\n' >&2
  printf '  1) demo extractive (no cloud key, default)\n' >&2
  printf '  2) cloud (OpenCode Go or generic OpenAI-compatible)\n' >&2
  local choice
  choice="$(prompt_line "Generation" "$default_choice")"
  case "$choice" in
    1|demo) GENERATION="demo" ;;
    2|cloud) GENERATION="cloud" ;;
    *) die "Invalid generation choice: $choice" ;;
  esac
}

interactive_choose_provider() {
  local existing_chat default_choice="1"
  existing_chat="$(env_get "$ENV_FILE" LLM_CHAT_URL)"
  if [ -n "$existing_chat" ]; then
    case "$existing_chat" in
      *opencode.ai*) default_choice="1" ;;
      *) default_choice="2" ;;
    esac
  fi
  printf 'Select cloud provider:\n' >&2
  printf '  1) OpenCode Go (default)\n' >&2
  printf '  2) Generic OpenAI-compatible (OpenAI / Gemini / OpenRouter / Groq)\n' >&2
  local choice
  choice="$(prompt_line "Provider" "$default_choice")"
  case "$choice" in
    1|opencode) PROVIDER="opencode" ;;
    2|generic) PROVIDER="generic" ;;
    *) die "Invalid provider choice: $choice" ;;
  esac
}

validate_choices() {
  case "$MODE" in
    cloud|local) ;;
    *) die "Invalid --mode '$MODE'; expected cloud or local." ;;
  esac

  if [ -n "$EMBEDDING_TIER" ]; then
    case "$EMBEDDING_TIER" in
      0.6b|4b|8b) ;;
      *) die "Invalid --embedding-tier '$EMBEDDING_TIER'; expected 0.6b, 4b, or 8b." ;;
    esac
  elif [ "$MODE" = "local" ]; then
    EMBEDDING_TIER="0.6b"
  fi

  if [ -z "$GENERATION" ]; then
    if [ "$MODE" = "cloud" ]; then
      GENERATION="cloud"
    else
      GENERATION="demo"
    fi
  fi
  case "$GENERATION" in
    demo|cloud) ;;
    *) die "Invalid --generation '$GENERATION'; expected demo or cloud." ;;
  esac
  if [ "$MODE" = "cloud" ] && [ "$GENERATION" != "cloud" ]; then
    die "--mode cloud requires cloud generation (remove --generation demo)."
  fi

  if [ -n "$PROVIDER" ]; then
    case "$PROVIDER" in
      opencode|generic) ;;
      *) die "Invalid --provider '$PROVIDER'; expected opencode or generic." ;;
    esac
  fi
  if [ "$MODE" = "cloud" ] || [ "$GENERATION" = "cloud" ]; then
    [ -n "$PROVIDER" ] || PROVIDER="opencode"
  fi
}

url_origin() {
  local url="$1" scheme rest authority host port hostport
  url="${url#"${url%%[![:space:]]*}"}"
  url="${url%"${url##*[![:space:]]}"}"
  case "$url" in
    http://*) scheme="http"; rest="${url#http://}" ;;
    https://*) scheme="https"; rest="${url#https://}" ;;
    *) return 1 ;;
  esac
  authority="${rest%%/*}"
  authority="${authority%%\?*}"
  authority="${authority%%#*}"
  authority="${authority##*@}"
  hostport="$authority"
  case "$hostport" in
    \[*\]:*) host="${hostport%]:*}"; host="${host#\[}"; port="${hostport##*]:}" ;;
    \[*\]) host="${hostport#\[}"; host="${host%\]}"; port="" ;;
    *:*) host="${hostport%:*}"; port="${hostport##*:}" ;;
    *) host="$hostport"; port="" ;;
  esac
  host="$(printf '%s' "$host" | tr '[:upper:]' '[:lower:]')"
  [ -n "$host" ] || return 1
  if [ -z "$port" ]; then
    case "$scheme" in
      https) port=443 ;;
      http) port=80 ;;
    esac
  fi
  case "$port" in
    *[!0-9]*) return 1 ;;
  esac
  printf '%s://%s:%s' "$scheme" "$host" "$port"
}

same_origin_url() {
  local origin_a origin_b
  origin_a="$(url_origin "$1")" || return 1
  origin_b="$(url_origin "$2")" || return 1
  [ "$origin_a" = "$origin_b" ]
}

configure_cloud() {
  local provider="$PROVIDER"
  local existing_opencode existing_llm existing_embed_key
  local llm_key="" llm_key_source="" embed_key=""
  local default_llm_chat default_llm_model default_embed_url default_embed_model
  local llm_chat llm_model embed_url embed_model
  local entered shown existing_value env_value

  existing_opencode="$(env_get "$ENV_FILE" OPENCODE_GO_KEY)"
  existing_llm="$(env_get "$ENV_FILE" LLM_API_KEY)"
  existing_embed_key="$(env_get "$ENV_FILE" EMBEDDING_API_KEY)"

  if [ "$provider" = "opencode" ]; then
    llm_key="$(get_env_var OPENCODE_GO_KEY)"
    if [ -n "$llm_key" ]; then llm_key_source="OPENCODE_GO_KEY"; fi
    if [ -z "$llm_key" ]; then
      llm_key="$(get_env_var LLM_API_KEY)"
      if [ -n "$llm_key" ]; then llm_key_source="LLM_API_KEY"; fi
    fi
    if [ -z "$llm_key" ]; then
      llm_key="$existing_opencode"
      if [ -n "$llm_key" ]; then llm_key_source="OPENCODE_GO_KEY"; fi
    fi
    if [ -z "$llm_key" ]; then
      llm_key="$existing_llm"
      if [ -n "$llm_key" ]; then llm_key_source="LLM_API_KEY"; fi
    fi
  else
    llm_key="$(get_env_var LLM_API_KEY)"
    if [ -z "$llm_key" ]; then llm_key="$existing_llm"; fi
    if [ -n "$llm_key" ]; then llm_key_source="LLM_API_KEY"; fi
  fi

  if [ "$INTERACTIVE" -eq 1 ]; then
    if [ "$provider" = "opencode" ]; then
      prompt_secret "OpenCode Go API key (leave blank to reuse existing): "
    else
      prompt_secret "LLM API key (leave blank to reuse existing): "
    fi
    entered="$SECRET_PROMPT_VALUE"
    if [ -n "$entered" ]; then
      llm_key="$entered"
      llm_key_source="EXPLICIT"
    fi
  fi

  if [ -z "$llm_key" ]; then
    if [ "$provider" = "opencode" ]; then
      die "Missing required cloud API key: set OPENCODE_GO_KEY or LLM_API_KEY."
    else
      die "Missing required cloud API key: set LLM_API_KEY."
    fi
  fi

  if [ "$provider" = "opencode" ]; then
    default_llm_chat="https://opencode.ai/inference/go/openai/v1/chat/completions"
    default_llm_model="deepseek-v4.1-flash"
    default_embed_url="https://opencode.ai/inference/go/openai/v1/embeddings"
    default_embed_model="gemini-embedding-2"
  else
    default_llm_chat="https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
    default_llm_model="gemini-2.5-flash"
    default_embed_url="https://generativelanguage.googleapis.com/v1beta/openai/embeddings"
    default_embed_model="gemini-embedding-001"
  fi

  if [ "$INTERACTIVE" -eq 1 ]; then
    existing_value="$(env_get "$ENV_FILE" LLM_CHAT_URL)"
    env_value="$(get_env_var LLM_CHAT_URL)"
    shown="${env_value:-${existing_value:-$default_llm_chat}}"
    llm_chat="$(prompt_line "LLM chat completions URL" "$shown")"

    existing_value="$(env_get "$ENV_FILE" LLM_MODEL)"
    env_value="$(get_env_var LLM_MODEL)"
    shown="${env_value:-${existing_value:-$default_llm_model}}"
    llm_model="$(prompt_line "LLM model" "$shown")"
  else
    llm_chat="$(get_env_var LLM_CHAT_URL)"
    [ -n "$llm_chat" ] || llm_chat="$(env_get "$ENV_FILE" LLM_CHAT_URL)"
    [ -n "$llm_chat" ] || llm_chat="$default_llm_chat"
    llm_model="$(get_env_var LLM_MODEL)"
    [ -n "$llm_model" ] || llm_model="$(env_get "$ENV_FILE" LLM_MODEL)"
    [ -n "$llm_model" ] || llm_model="$default_llm_model"
  fi

  if [ "$MODE" = "cloud" ]; then
    if [ "$INTERACTIVE" -eq 1 ]; then
      existing_value="$(env_get "$ENV_FILE" EMBEDDING_URL)"
      env_value="$(get_env_var EMBEDDING_URL)"
      shown="${env_value:-${existing_value:-$default_embed_url}}"
      embed_url="$(prompt_line "Embedding endpoint URL" "$shown")"

      existing_value="$(env_get "$ENV_FILE" EMBEDDING_MODEL)"
      env_value="$(get_env_var EMBEDDING_MODEL)"
      shown="${env_value:-${existing_value:-$default_embed_model}}"
      embed_model="$(prompt_line "Embedding model" "$shown")"
    else
      embed_url="$(get_env_var EMBEDDING_URL)"
      [ -n "$embed_url" ] || embed_url="$(env_get "$ENV_FILE" EMBEDDING_URL)"
      [ -n "$embed_url" ] || embed_url="$default_embed_url"
      embed_model="$(get_env_var EMBEDDING_MODEL)"
      [ -n "$embed_model" ] || embed_model="$(env_get "$ENV_FILE" EMBEDDING_MODEL)"
      [ -n "$embed_model" ] || embed_model="$default_embed_model"
    fi

    if [ "$provider" = "opencode" ] && [ "$llm_key_source" = "OPENCODE_GO_KEY" ]; then
      same_origin_url "$llm_chat" "https://opencode.ai/inference/go/openai/v1/chat/completions" || \
        die "OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly."
      same_origin_url "$embed_url" "https://opencode.ai/inference/go/openai/v1/embeddings" || \
        die "OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly."
    fi

    embed_key="$(get_env_var EMBEDDING_API_KEY)"
    [ -n "$embed_key" ] || embed_key="$existing_embed_key"
    if [ "$INTERACTIVE" -eq 1 ]; then
      prompt_secret "Embedding API key (leave blank to reuse existing or LLM key only when embedding URL shares LLM chat origin): "
      entered="$SECRET_PROMPT_VALUE"
      if [ -n "$entered" ]; then
        embed_key="$entered"
      fi
    fi
    if [ -z "$embed_key" ]; then
      same_origin_url "$llm_chat" "$embed_url" || die "Embedding URL origin must match LLM_CHAT_URL to reuse LLM_API_KEY; set EMBEDDING_API_KEY or align the URLs."
    fi
  fi

  if [ "$provider" = "opencode" ] && [ "$llm_key_source" = "OPENCODE_GO_KEY" ]; then
    same_origin_url "$llm_chat" "https://opencode.ai/inference/go/openai/v1/chat/completions" || \
      die "OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly."
    if [ "$MODE" = "cloud" ]; then
      same_origin_url "$embed_url" "https://opencode.ai/inference/go/openai/v1/embeddings" || \
        die "OPENCODE_GO_KEY cannot be used with a custom URL on another origin; use an OpenCode URL, choose the Generic provider with LLM_API_KEY, or set LLM_API_KEY explicitly."
    fi
  fi

  manage_key LLM_API_KEY "$llm_key"
  manage_key LLM_CHAT_URL "$llm_chat"
  manage_key LLM_MODEL "$llm_model"
  if [ "$MODE" = "cloud" ]; then
    manage_key EMBEDDING_API_KEY "$embed_key"
    manage_key EMBEDDING_URL "$embed_url"
    manage_key EMBEDDING_MODEL "$embed_model"
    TARGET_EMBEDDING_MODEL="$embed_model"
  fi
}

effective_embedding_identity() {
  local file="$1" provider ai_mode model
  provider="$(env_get "$file" EMBEDDING_PROVIDER)"
  ai_mode="$(env_get "$file" AI_MODE)"
  case "$provider" in
    demo|cloud|ollama) ;;
    *)
      case "$ai_mode" in
        demo) provider="demo" ;;
        external) provider="cloud" ;;
        *)
          if [ -n "$(env_get "$file" LLM_API_KEY)" ] || \
             [ -n "$(env_get "$file" EMBEDDING_API_KEY)" ] || \
             [ -n "$(env_get "$file" OPENCODE_GO_KEY)" ]; then
            provider="cloud"
          else
            provider="demo"
          fi
          ;;
      esac
      ;;
  esac
  case "$provider" in
    ollama)
      model="$(env_get "$file" OLLAMA_EMBEDDING_MODEL)"
      [ -n "$model" ] || model="qwen3-embedding:0.6b"
      printf 'ollama:%s' "$model"
      ;;
    cloud)
      model="$(env_get "$file" EMBEDDING_MODEL)"
      [ -n "$model" ] || model="$(env_get "$file" EMBEDDING)"
      [ -n "$model" ] || model="gemini-embedding-2"
      printf 'cloud:%s' "$model"
      ;;
    *)
      printf '%s' "$provider"
      ;;
  esac
}

warn_if_embedding_changed() {
  local old_identity="$1" new_identity="$2"
  [ "$old_identity" != "$new_identity" ] || return 0
  printf '\n'
  printf 'WARNING: Embedding provider/model changed from %s to %s.\n' "$old_identity" "$new_identity"
  printf 'WARNING: Existing indexed vectors are incompatible with the new model; incompatible existing vectors require reset or re-ingest.\n'
  printf 'WARNING: Reset with `docker compose down -v` (deletes data volumes) or re-ingest all documents.\n'
  printf '\n'
}

emit_env_line() {
  local out="$1" line="$2" cr="$3" has_newline="$4"
  local prefix key i
  if [[ "$line" =~ ^([[:space:]]*(export[[:space:]]+)?)([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
    prefix="${BASH_REMATCH[1]}"
    key="${BASH_REMATCH[3]}"
    if find_managed_key "$key"; then
      i=$MATCH_INDEX
      SEEN_MANAGED[$i]=1
      if [ "$has_newline" -eq 1 ]; then
        printf '%s%s=%s%s\n' "$prefix" "$key" "${MANAGED_VALUES[$i]}" "$cr" >> "$out"
      else
        printf '%s%s=%s%s' "$prefix" "$key" "${MANAGED_VALUES[$i]}" "$cr" >> "$out"
      fi
      return 0
    fi
  fi
  if [ "$has_newline" -eq 1 ]; then
    printf '%s%s\n' "$line" "$cr" >> "$out"
  else
    printf '%s%s' "$line" "$cr" >> "$out"
  fi
}

env_apply() {
  local file="$1" dir tmp raw line cr i last_no_newline=0
  dir="$(dirname "$file")"
  tmp="$(mktemp "$dir/.env.setup.XXXXXX")"
  TMP_UPDATE_FILE="$tmp"
  chmod 600 "$tmp" 2>/dev/null || true

  SEEN_MANAGED=()
  for ((i = 0; i < ${#MANAGED_KEYS[@]}; i++)); do
    SEEN_MANAGED[$i]=0
  done

  while IFS= read -r raw; do
    line="${raw%$'\r'}"
    cr=""
    if [ "$line" != "$raw" ]; then
      cr=$'\r'
    fi
    emit_env_line "$tmp" "$line" "$cr" 1
  done < "$file"

  if [ -n "${raw:-}" ]; then
    line="${raw%$'\r'}"
    cr=""
    if [ "$line" != "$raw" ]; then
      cr=$'\r'
    fi
    emit_env_line "$tmp" "$line" "$cr" 0
    last_no_newline=1
  fi

  for ((i = 0; i < ${#MANAGED_KEYS[@]}; i++)); do
    if [ "${SEEN_MANAGED[$i]}" -eq 0 ]; then
      if [ "$last_no_newline" -eq 1 ]; then
        printf '\n' >> "$tmp"
        last_no_newline=0
      fi
      printf '%s=%s\n' "${MANAGED_KEYS[$i]}" "${MANAGED_VALUES[$i]}" >> "$tmp"
    fi
  done

  chmod 600 "$tmp" 2>/dev/null || true
  mv -f -- "$tmp" "$file"
  TMP_UPDATE_FILE=""
}

backup_env() {
  local file="$1" stamp backup n=1
  stamp="$(date +%Y%m%d-%H%M%S)"
  backup="${file}.bak.${stamp}"
  while [ -e "$backup" ]; do
    backup="${file}.bak.${stamp}.${n}"
    n=$((n + 1))
  done
  (umask 077; cp -- "$file" "$backup")
  chmod 600 "$backup" 2>/dev/null || true
  printf '%s' "$backup"
}

check_prerequisites() {
  if [ "$DRY_RUN" -eq 0 ]; then
    command -v docker >/dev/null 2>&1 || die "Docker CLI not found in PATH; install Docker or use --dry-run."
    docker compose version >/dev/null 2>&1 || die "Docker Compose plugin is not available. Install Docker Compose v2 or use --dry-run."
    docker info >/dev/null 2>&1 || die "Docker daemon is not reachable. Start Docker Desktop/Engine and try again (Linux: verify your user can access the Docker socket)."
  fi
  [ -f "$REPO_ROOT/compose.yaml" ] || die "Missing Compose file: $REPO_ROOT/compose.yaml"
  if [ "$DEV" -eq 1 ]; then
    [ -f "$REPO_ROOT/compose.dev.yaml" ] || die "Missing Compose dev override: $REPO_ROOT/compose.dev.yaml"
  fi
  if [ "$MODE" = "local" ]; then
    [ -f "$REPO_ROOT/compose.ollama.yaml" ] || die "Missing Ollama overlay: $REPO_ROOT/compose.ollama.yaml"
  fi
}

run_compose() {
  local arg
  if [ "$DRY_RUN" -eq 1 ]; then
    printf '[dry-run] docker compose'
    for arg in "$@"; do
      printf ' %s' "$arg"
    done
    printf '\n'
    return 0
  fi
  printf 'Running: docker compose'
  for arg in "$@"; do
    printf ' %s' "$arg"
  done
  printf '\n'
  if ! docker compose "$@"; then
    printf 'Error: docker compose command failed.\n' >&2
    exit 1
  fi
}

print_summary() {
  local port embedding_provider llm_provider generation_label
  if [ "$MODE" = "demo" ]; then
    port="${GATEWAY_PORT:-8080}"
    printf '\nSetup complete.\n'
    printf '  Embedding: demo\n'
    printf '  Generation: demo\n'
    printf '  Modes: EMBEDDING_PROVIDER=demo, LLM_PROVIDER=demo\n'
    printf '  Web UI: http://localhost:%s\n' "$port"
    printf '  OpenAPI: http://localhost:%s/v1/openapi.yaml\n' "$port"
    printf '  Health: http://localhost:%s/healthz and http://localhost:%s/api/health\n' "$port" "$port"
    if [ "$DRY_RUN" -eq 1 ]; then
      printf '  Dry run: no .env was modified and no Docker commands were executed.\n'
    fi
    printf '  Note: existing data volumes are reused; a 409 conflict after switching embedding modes requires the documented reset (docker compose down -v, destructive) or re-ingest.\n'
    return
  fi
  port="$(env_get "$ENV_FILE" GATEWAY_PORT)"
  [ -n "$port" ] || port="8080"

  if [ "$MODE" = "cloud" ]; then
    embedding_provider="cloud"
    llm_provider="cloud"
    generation_label="cloud"
  else
    embedding_provider="ollama"
    llm_provider="$GENERATION"
    generation_label="$GENERATION"
  fi

  printf '\nSetup complete.\n'
  if [ "$MODE" = "local" ]; then
    printf '  Embedding: local Ollama (%s)\n' "qwen3-embedding:$EMBEDDING_TIER"
  else
    printf '  Embedding: cloud (%s)\n' "$TARGET_EMBEDDING_MODEL"
  fi
  printf '  Generation: %s\n' "$generation_label"
  printf '  Modes: EMBEDDING_PROVIDER=%s, LLM_PROVIDER=%s\n' "$embedding_provider" "$llm_provider"
  printf '  Web UI: http://localhost:%s\n' "$port"
  printf '  OpenAPI: http://localhost:%s/v1/openapi.yaml\n' "$port"
  printf '  Health: http://localhost:%s/healthz and http://localhost:%s/api/health\n' "$port" "$port"
  if [ "$DRY_RUN" -eq 1 ]; then
    printf '  Dry run: .env was updated, but no Docker commands were executed.\n'
  fi
}

run_demo_setup() {
  check_prerequisites
  local preview=(--env-file "<temporary-empty-env-file>" -f compose.yaml)
  if [ "$DEV" -eq 1 ]; then
    preview+=(-f compose.dev.yaml)
  fi
  if [ "$DRY_RUN" -eq 1 ]; then
    printf '[dry-run] env AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo docker compose'
    local arg
    for arg in "${preview[@]}"; do
      printf ' %s' "$arg"
    done
    printf ' up -d --wait\n'
    return 0
  fi
  DEMO_ENV_FILE="$(mktemp "${TMPDIR:-/tmp}/ragv2-demo-env.XXXXXX")"
  chmod 600 "$DEMO_ENV_FILE" 2>/dev/null || true
  local compose_args=(--env-file "$DEMO_ENV_FILE" -f compose.yaml)
  if [ "$DEV" -eq 1 ]; then
    compose_args+=(-f compose.dev.yaml)
  fi
  (
    export AI_MODE=demo EMBEDDING_PROVIDER=demo LLM_PROVIDER=demo
    run_compose "${compose_args[@]}" up -d --wait
  )
}

main() {
  parse_args "$@"
  resolve_env_file_path
  cd "$REPO_ROOT"

  if [ -n "$MODE" ]; then
    case "$MODE" in
      demo|cloud|local) ;;
      *) die "Invalid --mode '$MODE'; expected demo, cloud, or local." ;;
    esac
    INTERACTIVE=0
  else
    if [ "$ASSUME_YES" -eq 1 ]; then
      die "No --mode provided; pass --mode demo, --mode cloud, or --mode local when using --yes."
    fi
    if [ ! -t 0 ]; then
      die "No --mode provided and no interactive terminal; pass --mode demo, --mode cloud, or --mode local."
    fi
    INTERACTIVE=1
    interactive_choose_mode
    if [ "$MODE" = "local" ]; then
      if [ -z "$EMBEDDING_TIER" ]; then
        interactive_choose_tier
      fi
      if [ -z "$GENERATION" ]; then
        interactive_choose_generation
      fi
      if [ "$GENERATION" = "cloud" ] && [ -z "$PROVIDER" ]; then
        interactive_choose_provider
      fi
    elif [ "$MODE" = "cloud" ] && [ -z "$PROVIDER" ]; then
      interactive_choose_provider
    fi
  fi

  if [ "$MODE" = "demo" ]; then
    if [ "$EMBEDDING_TIER_SET" -eq 1 ] || [ "$GENERATION_SET" -eq 1 ] || [ "$PROVIDER_SET" -eq 1 ] || [ "$ENV_FILE_SET" -eq 1 ]; then
      die "Options --embedding-tier, --generation, --provider, and --env-file are not allowed with --mode demo."
    fi
    run_demo_setup
    print_summary
    return
  fi

  validate_choices

  if [ -e "$ENV_FILE" ] && [ ! -f "$ENV_FILE" ]; then
    die "Env file path is not a regular file: $ENV_FILE"
  fi
  if [ -f "$ENV_FILE" ]; then
    HAD_ENV=1
    OLD_EMBEDDING_IDENTITY="$(effective_embedding_identity "$ENV_FILE")"
  else
    HAD_ENV=0
    OLD_EMBEDDING_IDENTITY=""
    [ -f "$EXAMPLE_FILE" ] || die "Env template not found: $EXAMPLE_FILE"
    [ -d "$(dirname "$ENV_FILE")" ] || die "Directory for env file does not exist: $(dirname "$ENV_FILE")"
  fi

  manage_key AI_MODE "$([ "$MODE" = "cloud" ] && printf 'external' || printf 'auto')"
  manage_key EMBEDDING_PROVIDER "$([ "$MODE" = "cloud" ] && printf 'cloud' || printf 'ollama')"
  if [ "$MODE" = "cloud" ] || [ "$GENERATION" = "cloud" ]; then
    manage_key LLM_PROVIDER "cloud"
  else
    manage_key LLM_PROVIDER "demo"
  fi
  manage_key OLLAMA_BASE_URL "http://ollama:11434"
  if [ "$MODE" = "local" ]; then
    manage_key OLLAMA_EMBEDDING_MODEL "qwen3-embedding:$EMBEDDING_TIER"
  fi

  if [ "$MODE" = "cloud" ] || [ "$GENERATION" = "cloud" ]; then
    configure_cloud
  fi

  check_prerequisites

  if [ "$HAD_ENV" -eq 0 ]; then
    (umask 077; cp -- "$EXAMPLE_FILE" "$ENV_FILE")
    chmod 600 "$ENV_FILE" 2>/dev/null || true
    printf 'Created env file from .env.example: %s\n' "$ENV_FILE"
  else
    BACKUP_FILE="$(backup_env "$ENV_FILE")"
    printf 'Backed up existing env file to %s\n' "$BACKUP_FILE"
  fi
  env_apply "$ENV_FILE"
  printf 'Updated env file: %s\n' "$ENV_FILE"

  if [ "$HAD_ENV" -eq 1 ]; then
    if [ "$MODE" = "local" ]; then
      NEW_EMBEDDING_IDENTITY="ollama:qwen3-embedding:$EMBEDDING_TIER"
    else
      NEW_EMBEDDING_IDENTITY="cloud:$TARGET_EMBEDDING_MODEL"
    fi
    warn_if_embedding_changed "$OLD_EMBEDDING_IDENTITY" "$NEW_EMBEDDING_IDENTITY"
  fi

  COMPOSE_ARGS=(--env-file "$ENV_FILE" -f compose.yaml)
  if [ "$DEV" -eq 1 ]; then
    COMPOSE_ARGS+=(-f compose.dev.yaml)
  fi
  if [ "$MODE" = "local" ]; then
    COMPOSE_ARGS+=(-f compose.ollama.yaml)
  fi

  if [ "$MODE" = "local" ]; then
    run_compose "${COMPOSE_ARGS[@]}" --profile pull run --rm ollama-pull
    run_compose "${COMPOSE_ARGS[@]}" up -d --wait
  else
    run_compose "${COMPOSE_ARGS[@]}" up -d --wait
  fi

  print_summary
}

main "$@"
