#!/usr/bin/env bash
set -euo pipefail

if [[ $(uname -s) != Darwin || $(uname -m) != arm64 ]]; then
  echo '此脚本需要原生 Apple Silicon macOS 终端（不能在 Rosetta 下运行）。' >&2
  exit 1
fi
if ! command -v uv >/dev/null; then
  echo '请先安装 uv，再运行此脚本。' >&2
  exit 1
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VENV="$ROOT/.venv-omnivoice"
PYTHON="$VENV/bin/python"
MODEL="${SHANYE_OMNIVOICE_MODEL_DIR:-$ROOT/tmp/omnivoice-model}"

if [[ ! -x "$PYTHON" ]]; then
  uv venv --python 3.11 "$VENV"
fi
uv pip install --python "$PYTHON" 'torch==2.8.0' 'torchaudio==2.8.0' \
  -r "$ROOT/local/omnivoice-requirements.txt"

"$PYTHON" -c '
from pathlib import Path
import sys
import torch
from huggingface_hub import snapshot_download
from omnivoice import OmniVoice

model = Path(sys.argv[1]).expanduser().resolve()
snapshot_download(repo_id="k2-fsa/OmniVoice", local_dir=model)
for asset in ("config.json", "model.safetensors", "audio_tokenizer/model.safetensors"):
    if not (model / asset).is_file():
        raise SystemExit(f"OmniVoice 模型文件缺失：{model / asset}")
device = "MPS" if torch.backends.mps.is_available() else "CPU"
print(f"OmniVoice 已就绪（{device}）：{model}")
' "$MODEL"
