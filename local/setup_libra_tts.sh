#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PYTHON="${SHANYE_LIBRA_TTS_PYTHON:-$ROOT/tts/.venv/bin/python}"
MODEL="${SHANYE_LIBRA_TTS_MODEL_DIR:-$ROOT/.workbench/models/Libra-TTS}"

if [[ ! -x "$PYTHON" ]]; then
  uv venv --python 3.12 "$ROOT/tts/.venv"
fi

uv pip install --python "$PYTHON" \
  'libra-tts @ https://github.com/ekambrar100/Libra-TTS/archive/refs/heads/main.zip'

mkdir -p "$MODEL"
LIBRA_MODEL="$MODEL" HF_XET_HIGH_PERFORMANCE=1 "$PYTHON" -c \
  'from huggingface_hub import snapshot_download; import os; snapshot_download(repo_id="Ekam/Libra-TTS", local_dir=os.environ["LIBRA_MODEL"])'

echo "Libra-TTS is ready at $MODEL"
