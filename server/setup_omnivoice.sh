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

# Optional JetPack 6.2 / CUDA 12.6 acceleration. Keep the vendor PyTorch
# already installed in the environment and pin the upstream integration.
if [ "${SHANYE_OMNIVOICE_FLASHINFER:-0}" = "1" ]; then
    "$VENV/bin/python" -m pip install "flashinfer-python==0.5.3" "torch==2.8.0" "torchaudio==2.8.0"
    # Jetson images may ship CURAND runtime without its development headers.
    # Extract the matching official package locally; no root access is needed.
    CURAND="$ROOT/third_party/curand-dev"
    if [ ! -f "$CURAND/rootfs/usr/local/cuda-12.6/targets/aarch64-linux/include/curand_kernel.h" ]; then
        mkdir -p "$CURAND"
        (
            cd "$CURAND"
            apt-get download libcurand-dev-12-6
            dpkg-deb -x libcurand-dev-12-6_*_arm64.deb rootfs
        )
    fi
    "$VENV/bin/python" - <<'PY'
from importlib.util import find_spec
from pathlib import Path
from urllib.request import urlopen

spec = find_spec("omnivoice")
if spec is None or not spec.origin:
    raise RuntimeError("omnivoice package is missing")
target = Path(spec.origin).parent / "models" / "omnivoice_flashinfer.py"
if not target.is_file():
    url = "https://raw.githubusercontent.com/k2-fsa/OmniVoice/4d5ed0f0621507e8aebd4560bde316549e85c553/omnivoice/models/omnivoice_flashinfer.py"
    target.write_bytes(urlopen(url, timeout=60).read())
PY
fi

"$VENV/bin/python" - <<PY
from huggingface_hub import snapshot_download
snapshot_download(
    repo_id="k2-fsa/OmniVoice",
    local_dir="$MODEL",
    local_dir_use_symlinks=False,
)
PY
echo "OmniVoice is ready at $MODEL"
