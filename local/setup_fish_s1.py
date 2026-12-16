"""One-time online installation for the local S1-mini preview worker."""

import argparse
from pathlib import Path
import shutil
import subprocess
import sys

from . import fish_s1


# Last S1 revision before the S2 inference rewrite. The PyPI package lacks
# the Hydra configs and .project-root needed by the DAC loader.
REVISION = "d3df50503b36314a964f66cac1af1e19e95bcfa3"
MODEL_REVISION = "f4b445029346701e082b60bb63fcc2d1bb17a0e2"


def install_runtime(cpu):
    for tool in ("uv", "git", "ffmpeg"):
        if not shutil.which(tool):
            raise SystemExit(f"请先安装 {tool} 并将其加入 PATH")
    python = fish_s1.PYTHON
    source = fish_s1.RUNTIME / f"fish-speech-{REVISION[:7]}"
    if not python.is_file():
        subprocess.run(["uv", "venv", "--python", "3.11", python.parent.parent], check=True)
    if not (source / ".git").is_dir():
        subprocess.run(["git", "clone", "--no-checkout", "--filter=blob:none",
                        "https://github.com/fishaudio/fish-speech.git", source], check=True)
    if not (source / "tools").is_dir() or not (source / ".project-root").is_file():
        subprocess.run(["git", "sparse-checkout", "set", "fish_speech", "tools"], cwd=source, check=True)
        subprocess.run(["git", "checkout", "--detach", REVISION], cwd=source, check=True)
    install = ["uv", "pip", "install", "--python", python]
    index = [] if sys.platform == "darwin" else [
        "--extra-index-url", "https://download.pytorch.org/whl/" + ("cpu" if cpu else "cu128")
    ]
    subprocess.run([*install, *index, "torch==2.8.0", "torchaudio==2.8.0"], check=True)
    subprocess.run([*install, "-r", Path(__file__).with_name("fish-s1-requirements.txt")], check=True)
    subprocess.run([*install, "--no-deps", "-e", source], check=True)
    subprocess.run([python, "-c", (
        "from fish_speech.models.dac.inference import load_model; "
        "from fish_speech.models.dac.modded_dac import DAC; "
        "from fish_speech.models.dac.rvq import DownsampleResidualVectorQuantize; "
        "from fish_speech.models.text2semantic.inference import init_model, generate_long"
    )], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cpu", action="store_true", help="Install PyTorch for CPU only")
    parser.add_argument("--runtime-only", action="store_true", help="Skip model download")
    args = parser.parse_args()
    install_runtime(args.cpu or not shutil.which("nvidia-smi"))
    if args.runtime_only:
        print("S1-mini runtime ready:", fish_s1.PYTHON)
        return
    model = fish_s1.find_model()
    if not fish_s1.model_ready(model):
        hf = fish_s1.PYTHON.with_name("hf.exe" if sys.platform == "win32" else "hf")
        result = subprocess.run([hf, "download", fish_s1.MODEL_ID, *fish_s1.MODEL_FILES,
                                 "--revision", MODEL_REVISION, "--local-dir", model])
        if result.returncode or not fish_s1.model_ready(model):
            raise SystemExit(
                "S1-mini 模型下载失败。请确认已在 https://huggingface.co/fishaudio/s1-mini "
                f"取得访问权限，用 {hf} auth login 登录后重试，或设置 SHANYE_FISH_S1_MODEL_DIR。"
            )
    print("S1-mini ready:", model)


if __name__ == "__main__":
    main()
