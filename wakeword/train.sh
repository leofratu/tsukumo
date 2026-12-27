#!/bin/bash
# Entrena y cuantiza el streaming int8 con la arquitectura del cuaderno
# (stride 3 -> entrada [1, 3, 40]).
set -euo pipefail

DATA="${JARVIS_WAKEWORD_DATA:-/tmp/orca-worker/jarvis-oye}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PY="${DATA}/venv/bin/python"
CFG="${ROOT}/wakeword/training_parameters.yaml"

if [[ ! -x "$PY" ]]; then
  echo "Falta el venv en ${DATA}/venv" >&2
  exit 1
fi

export PYTHONPATH="${DATA}/src/micro-wake-word${PYTHONPATH:+:$PYTHONPATH}"
export TF_CPP_MIN_LOG_LEVEL=2
export JARVIS_WAKEWORD_DATA="$DATA"
export OYE_CFG="$CFG"
cd "${DATA}/work"

"$PY" - << 'PY'
import os
from pathlib import Path
import yaml
data = Path(os.environ["JARVIS_WAKEWORD_DATA"])
cfg = yaml.safe_load(Path(os.environ["OYE_CFG"]).read_text())
kept = []
for feature in cfg["features"]:
    path = data / "work" / feature["features_dir"]
    if path.is_dir():
        kept.append(feature)
    else:
        print(f"sin {feature['features_dir']}, se omite")
if not kept:
    raise SystemExit("no quedó ningún directorio de features")
cfg["features"] = kept
out = data / "work" / "training_parameters.yaml"
out.write_text(yaml.safe_dump(cfg, sort_keys=False))
print("features:", [item["features_dir"] for item in kept])
PY

"$PY" -m microwakeword.model_train_eval \
  --training_config="${DATA}/work/training_parameters.yaml" \
  --train 1 \
  --restore_checkpoint 1 \
  --test_tf_nonstreaming 0 \
  --test_tflite_nonstreaming 0 \
  --test_tflite_nonstreaming_quantized 0 \
  --test_tflite_streaming 0 \
  --test_tflite_streaming_quantized 1 \
  --use_weights best_weights \
  mixednet \
  --pointwise_filters "64,64,64,64" \
  --repeat_in_block "1,1,1,1" \
  --mixconv_kernel_sizes "[5], [7,11], [9,15], [23]" \
  --residual_connection "0,0,0,0" \
  --first_conv_filters 32 \
  --first_conv_kernel_size 5 \
  --stride 3
