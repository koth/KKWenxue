#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PYTHON="${PYTHON:-python3.11}"
VENV="${SHANYE_OMNIVOICE_VENV:-$ROOT/.omnivoice-venv}"
MODEL="${SHANYE_OMNIVOICE_MODEL_PATH:-$ROOT/../omnivoice-model}"

"$PYTHON" -m venv "$VENV"
"$VENV/bin/python" -m pip install --upgrade pip
echo "Install the matching CUDA/ARM64 torch and torchaudio wheels before OmniVoice."
"$VENV/bin/python" -m pip install -r "$ROOT/server/requirements-omnivoice.txt"
"$VENV/bin/python" - <<PY
from huggingface_hub import snapshot_download
snapshot_download(
    repo_id="k2-fsa/OmniVoice",
    local_dir="$MODEL",
    local_dir_use_symlinks=False,
)
PY
echo "OmniVoice is ready at $MODEL"
