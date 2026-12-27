#!/usr/bin/env bash
# Offline Core demo: fake Gemini provider, real Core request path.
set -euo pipefail

ROOT="$(CDPATH='' cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE="$ROOT/core"
TMP=""
FAKE_PID=""
CORE_PID=""

cleanup() {
  local status=$?
  trap - EXIT INT TERM
  for pid in "$CORE_PID" "$FAKE_PID"; do
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      wait "$pid" 2>/dev/null || true
    fi
  done
  if [ -n "$TMP" ] && [ -d "$TMP" ]; then
    rm -rf "$TMP"
  fi
  exit "$status"
}
trap cleanup EXIT INT TERM

command -v uv >/dev/null 2>&1 || { echo "demo/core.sh: uv is required" >&2; exit 1; }
command -v curl >/dev/null 2>&1 || { echo "demo/core.sh: curl is required" >&2; exit 1; }

TMP="$(mktemp -d "${TMPDIR:-/tmp}/nucleo-demo.XXXXXX")"

printf 'Preparing Core dependencies...\n'
uv sync --project "$CORE" --quiet
PY="$CORE/.venv/bin/python"

wait_for() { # file, pattern, pid, seconds
  local file="$1" pattern="$2" pid="$3" limit="$4" i=0
  while [ "$i" -lt $((limit * 4)) ]; do
    if grep -q "$pattern" "$file" 2>/dev/null; then
      return 0
    fi
    if ! kill -0 "$pid" 2>/dev/null; then
      return 1
    fi
    sleep 0.25
    i=$((i + 1))
  done
  return 1
}

"$PY" "$CORE/e2e_fake.py" gemini > "$TMP/fake.log" 2>&1 &
FAKE_PID=$!
if ! wait_for "$TMP/fake.log" 'listening=1' "$FAKE_PID" 20; then
  printf 'demo/core.sh: fake provider did not start\n' >&2
  cat "$TMP/fake.log" >&2
  exit 1
fi
FAKE_URL="$(sed -n 's/^url=//p' "$TMP/fake.log")"
printf 'Fake provider: gemini listening at %s\n' "$FAKE_URL"

(
  umask 077
  printf 'demo-fake-key\n' > "$TMP/gemini_key"
)
sed -e "s#/run/secrets/gemini_key#$TMP/gemini_key#" \
  -e "s#https://generativelanguage.googleapis.com#$FAKE_URL#" \
  -e "s#~/.local/share/nucleo#$TMP/data#" \
  -e 's/^port = 8443/port = 0/' \
  "$CORE/config.minimo.toml" > "$TMP/config.toml"

token="$("$PY" -m nucleo --enroll demo --data "$TMP/data" | sed -n 's/^token=//p')"
if [ -z "$token" ]; then
  printf 'demo/core.sh: failed to enroll a demo device\n' >&2
  exit 1
fi

"$PY" -m nucleo --config "$TMP/config.toml" > "$TMP/core.log" 2>&1 &
CORE_PID=$!
if ! wait_for "$TMP/core.log" 'listening=1' "$CORE_PID" 20; then
  printf 'demo/core.sh: Core did not start\n' >&2
  cat "$TMP/core.log" >&2
  exit 1
fi
CORE_URL="$(sed -n 's/^url=//p' "$TMP/core.log")"

health_status="$(curl -sk -o "$TMP/health.json" -w '%{http_code}' \
  -H "Authorization: Bearer $token" "$CORE_URL/v1/health")"
if [ "$health_status" != "200" ]; then
  printf 'demo/core.sh: health check failed (HTTP %s)\n' "$health_status" >&2
  cat "$TMP/health.json" >&2
  exit 1
fi
"$PY" - "$TMP/health.json" <<'PY'
import json, sys
body = json.load(open(sys.argv[1], encoding="utf-8"))
print(f"Health: ok={str(body.get('ok')).lower()} version={body.get('version')} provider={body.get('provider')} idioma={body.get('idioma')}")
PY

session_status="$(curl -sk -o "$TMP/session.json" -w '%{http_code}' \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d '{"mode":"station","offer_sdp":"v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"}' \
  "$CORE_URL/v1/live/session")"
if [ "$session_status" != "201" ]; then
  printf 'demo/core.sh: session was not created (HTTP %s)\n' "$session_status" >&2
  cat "$TMP/session.json" >&2
  exit 1
fi
"$PY" - "$TMP/session.json" <<'PY'
import json, sys
body = json.load(open(sys.argv[1], encoding="utf-8"))
if not body.get("session_id"):
    sys.exit("demo/core.sh: response has no session_id")
print(f"Session created: {body['session_id']}")
print(f"Provider: {body.get('provider')} (fake, no real key used)")
print(f"Budget remaining: {body.get('budget_remaining_usd')} USD")
answer = body.get("answer_sdp") or ""
print(f"Answer SDP: received ({len(answer)} bytes)")
PY

printf 'Demo OK\n'
