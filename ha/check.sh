#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE="ghcr.io/home-assistant/home-assistant:2026.12.1"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/jarvis-ha-check.XXXXXX")"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

# Un secrets.yaml real nunca se copia: si es un enlace, el cp de abajo lo pisaría.
tar -C "$SCRIPT_DIR" --exclude=secrets.yaml -cf - . | tar -C "$TMP_DIR" -xf -
cp "$SCRIPT_DIR/secrets.example.yaml" "$TMP_DIR/secrets.yaml"
python3 "$SCRIPT_DIR/armar.py" "$TMP_DIR/packages" \
  --secretos "$TMP_DIR/secrets.yaml" >/dev/null

docker run --rm \
  -v "$TMP_DIR:/config" \
  "$IMAGE" \
  python -m homeassistant --script check_config -c /config --fail-on-warnings
