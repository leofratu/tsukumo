#!/usr/bin/env bash
# Offline demo: real skill_voz request path, stubbed devices, scripted agent.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT/skill"
exec uv run python "$ROOT/demo/run_demo.py"
