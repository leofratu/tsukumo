#!/usr/bin/env bash
# Interactive setup for Tsukumo Core (macOS and Linux).
# Non-interactive: set NUCLEO_GEMINI_KEY, NUCLEO_HOST and NUCLEO_TIMEZONE.
set -euo pipefail

ROOT="$(CDPATH='' cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONFIG_DIR="$HOME/.config/nucleo"
CONFIG_FILE="$CONFIG_DIR/config.toml"
KEY_FILE="$CONFIG_DIR/gemini_key"
DATA_DIR="$HOME/.local/share/nucleo"
ENV_FILE="$ROOT/.env"
TEMPLATE="$ROOT/core/config.minimo.toml"
ZONEINFO_DIR="${NUCLEO_ZONEINFO_DIR:-/usr/share/zoneinfo}"
STTY_SAVED=""
CREATED_KEY=0
CREATED_CONFIG=0
CREATED_ENV=0
CREATED_CONFIG_DIR=0
CREATED_DATA_DIR=0

restore_stty() {
  if [ -n "$STTY_SAVED" ]; then
    stty "$STTY_SAVED" 2>/dev/null || true
    STTY_SAVED=""
  fi
}

cleanup_created() {
  if [ "$CREATED_ENV" -eq 1 ]; then rm -f "$ENV_FILE"; fi
  if [ "$CREATED_CONFIG" -eq 1 ]; then rm -f "$CONFIG_FILE"; fi
  if [ "$CREATED_KEY" -eq 1 ]; then rm -f "$KEY_FILE"; fi
  if [ "$CREATED_CONFIG_DIR" -eq 1 ] && [ -d "$CONFIG_DIR" ]; then
    rmdir "$CONFIG_DIR" 2>/dev/null || true
  fi
  if [ "$CREATED_DATA_DIR" -eq 1 ] && [ -d "$DATA_DIR" ]; then
    rmdir "$DATA_DIR" 2>/dev/null || true
  fi
}

on_exit() {
  local status=$?
  restore_stty
  if [ "$status" -ne 0 ]; then
    cleanup_created
  fi
}
trap on_exit EXIT
trap 'exit 130' INT TERM

die() {
  printf 'setup.sh: %s\n' "$*" >&2
  exit 1
}

is_unspecified() {
  case "$1" in
    0.0.0.0 | :: | 0:0:0:0:0:0:0:0 | '[::]') return 0 ;;
    *) return 1 ;;
  esac
}

valid_ipv4() {
  local old_ifs octet
  old_ifs="$IFS"
  IFS=.
  set -- $1
  IFS="$old_ifs"
  [ "$#" -eq 4 ] || return 1
  for octet in "$@"; do
    case "$octet" in
      0 | [1-9] | [1-9][0-9] | [1-9][0-9][0-9]) ;;
      *) return 1 ;;
    esac
    [ "$octet" -le 255 ] || return 1
  done
  return 0
}

valid_host() {
  [ -n "$1" ] || return 1
  is_unspecified "$1" && return 1
  if printf '%s\n' "$1" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$'; then
    valid_ipv4 "$1"
    return
  fi
  printf '%s\n' "$1" | grep -Eq '^[0-9A-Fa-f:]+:[0-9A-Fa-f:]+$'
}

valid_timezone() {
  [ -n "$1" ] || return 1
  case "$1" in
    /* | *..*) return 1 ;;
  esac
  printf '%s\n' "$1" | grep -Eq '^[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*$' || return 1
  if [ -d "$ZONEINFO_DIR" ]; then
    [ -f "$ZONEINFO_DIR/$1" ] || return 1
  fi
  return 0
}

detect_host() {
  local ip iface
  if command -v ipconfig >/dev/null 2>&1; then
    for iface in en0 en1 en2; do
      ip="$(ipconfig getifaddr "$iface" 2>/dev/null || true)"
      if valid_host "$ip"; then
        printf '%s\n' "$ip"
        return 0
      fi
    done
  fi
  if command -v ip >/dev/null 2>&1; then
    ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) if ($i == "src") { print $(i + 1); exit }}')"
    if valid_host "$ip"; then
      printf '%s\n' "$ip"
      return 0
    fi
  fi
  if command -v hostname >/dev/null 2>&1; then
    for ip in $(hostname -I 2>/dev/null || true); do
      if valid_host "$ip"; then
        printf '%s\n' "$ip"
        return 0
      fi
    done
  fi
  printf '127.0.0.1\n'
}

detect_timezone() {
  local tz=""
  if [ -f /etc/timezone ]; then
    tz="$(head -n 1 /etc/timezone 2>/dev/null || true)"
  elif [ -L /etc/localtime ]; then
    tz="$(readlink /etc/localtime 2>/dev/null || true)"
    tz="${tz#*zoneinfo/}"
  fi
  if valid_timezone "$tz"; then
    printf '%s\n' "$tz"
  else
    printf 'UTC\n'
  fi
}

[ -f "$TEMPLATE" ] || die "missing template: $TEMPLATE"

for path in "$CONFIG_FILE" "$KEY_FILE" "$ENV_FILE"; do
  if [ -e "$path" ] || [ -L "$path" ]; then
    die "$path already exists; refusing to overwrite"
  fi
done
if [ -e "$DATA_DIR" ] && [ ! -d "$DATA_DIR" ]; then
  die "$DATA_DIR exists and is not a directory"
fi

if [ -n "${NUCLEO_GEMINI_KEY:-}" ]; then
  KEY="$NUCLEO_GEMINI_KEY"
else
  printf 'Gemini API key (input hidden): ' >&2
  if [ -t 0 ]; then
    STTY_SAVED="$(stty -g)"
    stty -echo
    if ! IFS= read -r KEY; then
      restore_stty
      printf '\n' >&2
      die "no key was read"
    fi
    restore_stty
    printf '\n' >&2
  else
    if ! IFS= read -r KEY; then
      die "no key was read"
    fi
  fi
fi
[ -n "$KEY" ] || die "the API key cannot be empty"
case "$KEY" in
  *$'\n'* | *$'\r'*) die "the API key must be a single line" ;;
esac

if [ -n "${NUCLEO_HOST:-}" ]; then
  HOST="$NUCLEO_HOST"
  valid_host "$HOST" || die "NUCLEO_HOST must be one concrete IP address (not 0.0.0.0 or ::)"
else
  SUGGESTED_HOST="$(detect_host)"
  while true; do
    printf 'Core listen address (IP literal) [%s]: ' "$SUGGESTED_HOST" >&2
    if ! IFS= read -r HOST; then
      die "no address was read"
    fi
    HOST="${HOST:-$SUGGESTED_HOST}"
    if valid_host "$HOST"; then
      break
    fi
    printf 'Enter one concrete IP address (Core rejects 0.0.0.0 and ::).\n' >&2
  done
fi

if [ -n "${NUCLEO_TIMEZONE:-}" ]; then
  TIMEZONE="$NUCLEO_TIMEZONE"
  valid_timezone "$TIMEZONE" || die "NUCLEO_TIMEZONE is not a known IANA timezone"
else
  SUGGESTED_TZ="$(detect_timezone)"
  while true; do
    printf 'Timezone (Region/City) [%s]: ' "$SUGGESTED_TZ" >&2
    if ! IFS= read -r TIMEZONE; then
      die "no timezone was read"
    fi
    TIMEZONE="${TIMEZONE:-$SUGGESTED_TZ}"
    if valid_timezone "$TIMEZONE"; then
      break
    fi
    printf 'Unknown timezone; use a name like America/Santiago or UTC.\n' >&2
  done
fi

if [ ! -d "$CONFIG_DIR" ]; then CREATED_CONFIG_DIR=1; fi
if [ ! -d "$DATA_DIR" ]; then CREATED_DATA_DIR=1; fi
mkdir -p "$CONFIG_DIR" "$DATA_DIR"

CREATED_KEY=1
(
  umask 077
  printf '%s\n' "$KEY" > "$KEY_FILE"
)
chmod 600 "$KEY_FILE"

CREATED_CONFIG=1
{
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
      'host = '*) printf 'host = "%s"\n' "$HOST" ;;
      'data_dir = '*) printf 'data_dir = "%s"\n' "$DATA_DIR" ;;
      'key_file = '*) printf 'key_file = "%s"\n' "$KEY_FILE" ;;
      'timezone = '*) printf 'timezone = "%s"\n' "$TIMEZONE" ;;
      *) printf '%s\n' "$line" ;;
    esac
  done < "$TEMPLATE"
} > "$CONFIG_FILE"

CORE_UID="$(id -u)"
CORE_GID="$(id -g)"
CREATED_ENV=1
printf 'CORE_UID=%s\nCORE_GID=%s\n' "$CORE_UID" "$CORE_GID" > "$ENV_FILE"

printf '\nCreated:\n'
printf '  %s\n' "$CONFIG_FILE" "$KEY_FILE" "$DATA_DIR" "$ENV_FILE"

if command -v uv >/dev/null 2>&1; then
  printf '\nChecking configuration...\n'
  if ! uv run --project "$ROOT/core" python -m nucleo --config "$CONFIG_FILE" --check; then
    die "configuration check failed; removed the files created by this run. Fix the configuration and run ./setup.sh again."
  fi
else
  printf '\nuv not found; skipped the configuration check.\n'
fi

printf '\nNext steps:\n'
printf 'With Docker (Linux):\n'
printf '  docker compose up -d --build\n'
printf '  docker compose logs core\n'
printf '  docker compose exec core nucleo --enroll tablet --data ~/.local/share/nucleo\n'
printf 'Without Docker:\n'
printf '  cd core\n'
printf '  uv run python -m nucleo --config ~/.config/nucleo/config.toml\n'
printf '  uv run python -m nucleo --enroll tablet --data ~/.local/share/nucleo\n'
