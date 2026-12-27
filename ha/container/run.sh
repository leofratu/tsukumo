#!/usr/bin/env bash
# Disposable container proof for ha/modulos/tele/asistente_tele.yaml.
#
# Starts Home Assistant 2026.12.1 with no network, a stub webostv media_player
# that records every service call, and a second media_player from another
# integration. Then runs ha/container/proof.py over REST and removes the
# container. Requires Docker only; never touches a live Home Assistant.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
IMAGE="ghcr.io/home-assistant/home-assistant:2026.12.1"
NAME="jarvis-tele-proof-$$"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/jarvis-tele-proof.XXXXXX")"

cleanup() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  rm -rf "$TMP"
}
trap cleanup EXIT

mkdir -p "$TMP/config/custom_components"
# Un secrets.yaml real nunca se copia: si es un enlace, el cp de abajo lo pisaría.
tar -C "$ROOT/ha" --exclude=secrets.yaml -cf - . | tar -C "$TMP/config" -xf -
cp "$ROOT/ha/secrets.example.yaml" "$TMP/config/secrets.yaml"
python3 "$ROOT/ha/armar.py" "$TMP/config/packages" \
  --secretos "$TMP/config/secrets.yaml" >/dev/null
rm -rf "$TMP/config/__pycache__"
cp -R "$ROOT/ha/container/stub/webostv" "$TMP/config/custom_components/webostv"
cp -R "$ROOT/ha/container/stub/othertv" "$TMP/config/custom_components/othertv"
cp -R "$ROOT/ha/container/stub/echo" "$TMP/config/custom_components/echo"
printf '\nmedia_player:\n  - platform: webostv\n  - platform: othertv\n  - platform: echo\n' \
  >> "$TMP/config/configuration.yaml"

docker run -d --name "$NAME" --network none \
  -v "$TMP/config:/config" \
  -v "$ROOT/ha/container:/proof:ro" \
  "$IMAGE" >/dev/null

docker exec "$NAME" python /proof/proof.py http://127.0.0.1:8123
