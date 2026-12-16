"""One-time online setup for the local Mandarin VoXtream3 worker."""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
from urllib.request import urlopen

from . import voxtream3 as vox


MODEL_REVISION = "85b52c66842b2b6547455be1c258a25d306b09b4"
MIMI_REVISION = "2bfc9ae6e89079a5cc7ed2a68436010d91a3d289"
ENCODER_REVISION = "c5bbe0b76e37df698c403f8844e41304ceab6307"
ENCODER_REPO = "https://github.com/PalabraAI/redimnet2"
NLTK_URL = "https://raw.githubusercontent.com/nltk/nltk_data/gh-pages/packages"


def install_runtime(cpu):
    for tool in ("uv", "git", "ffmpeg"):
        if not shutil.which(tool):
            raise SystemExit(f"请先安装 {tool} 并将其加入 PATH")
    if not vox.PYTHON.is_file():
        subprocess.run(["uv", "venv", "--python", "3.11", vox.PYTHON.parent.parent], check=True)
    install = ["uv", "pip", "install", "--python", vox.PYTHON]
    if sys.platform != "darwin":
        index = "https://download.pytorch.org/whl/" + ("cpu" if cpu else "cu128")
        subprocess.run([*install, "--extra-index-url", index, "torch==2.8.0", "torchaudio==2.8.0"], check=True)
    subprocess.run([*install, "-r", Path(__file__).with_name("voxtream3-requirements.txt")], check=True)
    subprocess.run([*install, "--no-deps", "voxtream==0.3.0"], check=True)
    if not vox.encoder_ready():
        subprocess.run(["git", "init", vox.ENCODER], check=True)
        subprocess.run(["git", "fetch", "--depth=1", ENCODER_REPO + ".git", ENCODER_REVISION],
                       cwd=vox.ENCODER, check=True)
        subprocess.run(["git", "checkout", "--detach", ENCODER_REVISION], cwd=vox.ENCODER, check=True)


def fetch(url, path, expected_hash):
    if path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == expected_hash:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with urlopen(url, timeout=120) as response:
        data = response.read()
    if hashlib.sha256(data).hexdigest() != expected_hash:
        raise SystemExit(f"下载文件校验失败，请重试 {path.name}")
    path.write_bytes(data)


def install_model(model):
    hf = vox.PYTHON.with_name("hf.exe" if os.name == "nt" else "hf")
    for repo, revision, files in (
        (vox.MODEL_ID, MODEL_REVISION, vox.WEIGHTS),
        ("kyutai/moshiko-pytorch-bf16", MIMI_REVISION, (vox.MIMI,)),
    ):
        if not all((model / name).is_file() and (model / name).stat().st_size > 1024 for name in files):
            subprocess.run([hf, "download", repo, *files, "--revision", revision, "--local-dir", model],
                           env=dict(os.environ, HF_HUB_DISABLE_XET="1", HF_HUB_DOWNLOAD_TIMEOUT="180"),
                           check=True)
    fetch(f"{ENCODER_REPO}/releases/download/v1.0.0/{vox.SPEAKER}", model / vox.SPEAKER,
          "b64989536ef8822447d72517ad9019b870a951e85a3f176f0ed42d2a4c3d811d")
    # g2p_en checks for both archives at import time, even for Mandarin.
    for name, checksum in zip(vox.NLTK_FILES, (
        "e1f13cf2532daadfd6f3bc481a49859f0b8ea6432ccdcd83e6a49a5f19008de9",
        "d07cca47fd72ad32ea9d8ad1219f85301eeaf4568f8b6b73747506a71fb5afd6",
    ), strict=True):
        fetch(f"{NLTK_URL}/{name}", model / name, checksum)
    if not vox.model_ready(model):
        raise SystemExit(f"VoXtream3 模型或离线资源未下载完整，请检查 {model}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cpu", action="store_true", help="Install CPU-only PyTorch")
    args = parser.parse_args()
    install_runtime(args.cpu or not shutil.which("nvidia-smi"))
    model = vox.find_model()
    install_model(model)
    subprocess.run([vox.PYTHON, "-c", "import torch, voxtream.generator, redimnet2, jieba, pypinyin; "
                    "print('VoXtream3 ready:', 'cuda' if torch.cuda.is_available() else 'cpu')"],
                   env=dict(os.environ, PYTHONUTF8="1", PYTHONPATH=str(vox.ENCODER), NLTK_DATA=str(model),
                            HF_HUB_OFFLINE="1", HF_DATASETS_OFFLINE="1", NO_TORCH_COMPILE="1"), check=True)


if __name__ == "__main__":
    main()
