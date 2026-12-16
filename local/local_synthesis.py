"""Offline preview synthesis for the local web workbench.

The SSH service is optional for the workbench.  When it is unavailable we
still want the small "试听" path to exercise the same ZONOS3 voice codes
that are used by the Android runtime.  This module deliberately keeps the
offline path limited to one preview chapter: it does not pretend to be a
replacement for the server's durable full-book queue.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
from collections import deque
import shutil
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
import time
import urllib.error
import urllib.request
import uuid
import wave
import platform

import numpy as np

from . import fish_s1, voxtream3
from .preview_passages import preview_passages, speech_units
from server.text_normalization import normalize_tts_text
from tts.common import digest, file_digest, has_spoken_content


ROOT = Path(__file__).resolve().parents[1]
LOCAL_ENGINE = "zonos3-mini-ggml-cpu-offline-server-v2"
OMNIVOICE_ENGINE = "omnivoice-0.2.1-offline"
LIBRA_ENGINE = "libra-tts-0.1.1-offline"
FISH_S1_ENGINE = fish_s1.MODEL_ID
VOXTREAM_ENGINE = voxtream3.MODEL_ID
REFERENCE_ENGINES = {OMNIVOICE_ENGINE, FISH_S1_ENGINE, VOXTREAM_ENGINE}
ZONOS_PREVIEW_MAX_TOKENS = 1800  # 15 codec frames/s, including headroom for slower voices.
LIBRA_STYLES = {
    "warm",
    "cheerful",
    "excited",
    "sad",
    "frightened",
    "calm",
    "serious",
    "wry",
    "tender",
    "whispering",
    "dramatic",
    "documentary",
}


class LocalSynthesisUnavailable(RuntimeError):
    """Raised when the offline native engine or its models are not installed."""


class LocalSynthesisEngine:
    """Small in-process job facade around a resident native ZONOS3 server."""

    def __init__(self, root=None, output=None):
        configured = Path(
            root
            or os.environ.get("SHANYE_LOCAL_TTS_ROOT")
            or os.environ.get("SHANYE_ZONOS_ROOT")
            or ROOT / "tmp" / "zonos3-mini"
        ).expanduser().resolve()
        self.root = configured
        self.output = Path(
            output or os.environ.get("SHANYE_LOCAL_TTS_OUTPUT") or ROOT / ".workbench" / "local-previews"
        ).expanduser().resolve()
        self.output.mkdir(parents=True, exist_ok=True)
        self.binary = self._find_binary()
        self.server_binary = self._find_server_binary()
        self.model_dir = self._find_model_dir()
        self.laci_heads = self._find_laci_heads()
        self.jobs = {}
        self.artifacts = {}
        self.lock = threading.RLock()
        self.server_lock = threading.Lock()
        self.server_process = None
        self.server_port = None
        self.server_stderr = deque(maxlen=80)
        self.omnivoice_python = self._find_omnivoice_python()
        self.omnivoice_model = self._find_omnivoice_model()
        self.libra_python = self._find_libra_python()
        self.libra_model = self._find_libra_model()
        self.libra_backend = os.environ.get("SHANYE_LIBRA_TTS_BACKEND", "auto").strip() or "auto"
        self.libra_package_ready = self._python_has_packages(self.libra_python, "libra_tts")
        self.fish_python = Path(os.environ.get("SHANYE_FISH_S1_PYTHON") or fish_s1.PYTHON).expanduser().absolute()
        self.fish_model = fish_s1.find_model()
        self.fish_runtime_ready = self._python_has_packages(
            self.fish_python, "fish_speech", "torch", "torchaudio", "dac", "tiktoken"
        )
        self.ffmpeg = shutil.which("ffmpeg")
        self.fish_device = os.environ.get("SHANYE_FISH_S1_DEVICE") or "auto"
        self.vox_python = Path(os.environ.get("SHANYE_VOXTREAM3_PYTHON") or voxtream3.PYTHON).expanduser().absolute()
        self.vox_model = voxtream3.find_model()
        self.vox_runtime_ready = self._python_has_packages(
            self.vox_python, "voxtream", "torch", "torchaudio", "moshi", "torchtune", "jieba", "pypinyin"
        )
        self.vox_device = os.environ.get("SHANYE_VOXTREAM3_DEVICE") or "auto"

    @staticmethod
    def _first_file(candidates):
        for candidate in candidates:
            if candidate.is_file():
                return candidate
        return None

    def _layouts(self):
        return (
            self.root,
            self.root / "ZONOS3-Mini-main" / "servers" / "ggml",
        )

    def _find_binary(self):
        return self._first_file(
            candidate
            for layout in self._layouts()
            for candidate in (
                layout / "build" / "zonos3-cli",
                layout / "build" / "Release" / "zonos3-cli.exe",
                layout / "build-local" / "zonos3-cli",
                layout / "build-local" / "zonos3-cli.exe",
                layout / "build-metal" / "zonos3-cli",
            )
        )

    def _find_server_binary(self):
        return self._first_file(
            candidate
            for layout in self._layouts()
            for candidate in (
                layout / "build" / "zonos3-server",
                layout / "build" / "Release" / "zonos3-server.exe",
                layout / "build-local" / "zonos3-server",
                layout / "build-local" / "zonos3-server.exe",
                layout / "build-metal" / "zonos3-server",
            )
        )

    def _find_laci_heads(self):
        candidates = []
        configured = os.environ.get("SHANYE_LOCAL_TTS_LACI_HEADS")
        if configured:
            candidates.append(Path(configured).expanduser())
        for layout in self._layouts():
            candidates.extend(
                (
                    layout / "assets" / "laci_heads" / "zonos3_mini_heads_zh.json",
                    layout / "assets" / "laci_heads" / "zonos3_mini_heads.json",
                    layout.parent.parent / "assets" / "laci_heads" / "zonos3_mini_heads_zh.json",
                    layout.parent.parent / "assets" / "laci_heads" / "zonos3_mini_heads.json",
                )
            )
        return self._first_file(candidates)

    def _find_model_dir(self):
        candidates = []
        configured = os.environ.get("SHANYE_LOCAL_TTS_MODEL_DIR")
        if configured:
            candidates.append(Path(configured).expanduser())
        for layout in self._layouts():
            candidates.extend((layout / "gguf", layout / "models"))
        candidates.extend((self.root / "gguf", self.root / "models"))
        for candidate in candidates:
            if (
                (candidate / "backbone-ptq.gguf").is_file()
                and (candidate / "zac-keep2.gguf").is_file()
            ):
                return candidate
        return candidates[0] if candidates else None

    def _find_omnivoice_python(self):
        configured = os.environ.get("SHANYE_OMNIVOICE_PYTHON")
        candidates = [Path(configured).expanduser()] if configured else []
        candidates.extend(
            ROOT / relative
            for relative in (
                ".venv-omnivoice/Scripts/python.exe",
                ".venv-omnivoice/bin/python",
                "omnivoice/.venv/Scripts/python.exe",
                "omnivoice/.venv/bin/python",
            )
        )
        if os.environ.get("SHANYE_OMNIVOICE_USE_MAIN_PYTHON") == "1":
            candidates.append(Path(sys.executable))
        return self._first_file(candidates)

    def _find_libra_python(self):
        configured = os.environ.get("SHANYE_LIBRA_TTS_PYTHON")
        candidates = [Path(configured).expanduser()] if configured else []
        candidates.extend(
            ROOT / relative
            for relative in (
                "tts/.venv/Scripts/python.exe",
                "tts/.venv/bin/python",
                ".venv-libra/Scripts/python.exe",
                ".venv-libra/bin/python",
                ".venv-omnivoice/Scripts/python.exe",
                ".venv-omnivoice/bin/python",
            )
        )
        if os.environ.get("SHANYE_LIBRA_TTS_USE_MAIN_PYTHON") == "1":
            candidates.append(Path(sys.executable))
        files = [candidate for candidate in candidates if candidate.is_file()]
        for candidate in files:
            if self._python_has_packages(candidate, "libra_tts"):
                return candidate
        return files[0] if files else None

    @staticmethod
    def _python_has_packages(python, *packages):
        if not python or not python.is_file():
            return False
        try:
            completed = subprocess.run(
                [str(python), "-c", "import importlib.util, sys; "
                 "sys.exit(not all(importlib.util.find_spec(name) for name in sys.argv[1:]))", *packages],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=5,
                check=False,
            )
        except (OSError, subprocess.SubprocessError):
            return False
        return completed.returncode == 0

    @staticmethod
    def _omnivoice_model_ready(path):
        return bool(
            path
            and (path / "config.json").is_file()
            and (path / "model.safetensors").is_file()
            and (path / "audio_tokenizer" / "model.safetensors").is_file()
        )

    def _find_omnivoice_model(self):
        configured = os.environ.get("SHANYE_OMNIVOICE_MODEL_DIR")
        candidates = [Path(configured).expanduser()] if configured else []
        candidates.extend(
            ROOT / relative
            for relative in (
                "tmp/omnivoice-model",
                ".workbench/models/OmniVoice",
                ".workbench/models/omnivoice",
            )
        )
        cache_roots = [
            Path(os.environ.get("HF_HOME", "~/.cache/huggingface")).expanduser()
            / "hub"
            / "models--k2-fsa--OmniVoice",
            Path(os.environ.get("HUGGINGFACE_HUB_CACHE", "")).expanduser(),
        ]
        for cache_root in cache_roots:
            snapshots = cache_root / "snapshots"
            if snapshots.is_dir():
                candidates.extend(sorted(snapshots.iterdir(), reverse=True))
        for candidate in candidates:
            if self._omnivoice_model_ready(candidate):
                return candidate.resolve()
        return candidates[0].resolve() if candidates else None

    @staticmethod
    def _libra_model_ready(path):
        if not path or not (path / "config.json").is_file():
            return False
        return (
            (path / "model.safetensors").is_file()
            and (path / "codec.safetensors").is_file()
        ) or (path / "onnx").is_dir()

    def _find_libra_model(self):
        configured = os.environ.get("SHANYE_LIBRA_TTS_MODEL_DIR")
        candidates = [Path(configured).expanduser()] if configured else []
        candidates.extend(
            ROOT / relative
            for relative in (
                "tmp/libra-tts",
                ".workbench/models/Libra-TTS",
                ".workbench/models/libra-tts",
            )
        )
        cache_root = Path(
            os.environ.get("HF_HUB_CACHE")
            or (Path(os.environ.get("HF_HOME", "~/.cache/huggingface")).expanduser() / "hub")
        ).expanduser()
        snapshots = cache_root / "models--Ekam--Libra-TTS" / "snapshots"
        if snapshots.is_dir():
            candidates.extend(sorted(snapshots.iterdir(), reverse=True))
        for candidate in candidates:
            if self._libra_model_ready(candidate):
                return candidate.resolve()
        return candidates[0].resolve() if candidates else None

    @property
    def ready(self):
        return self.vox_ready or self.zonos_ready or self.omnivoice_ready or self.libra_ready or self.fish_ready

    @property
    def zonos_ready(self):
        return bool(
            self.server_binary
            and self.model_dir
            and self.laci_heads
            and (self.model_dir / "backbone-ptq.gguf").is_file()
            and (self.model_dir / "zac-keep2.gguf").is_file()
        )

    @property
    def omnivoice_ready(self):
        return bool(
            self.omnivoice_python
            and self._omnivoice_model_ready(self.omnivoice_model)
        )

    @property
    def libra_ready(self):
        return bool(
            self.libra_package_ready
            and self.libra_python
            and self._libra_model_ready(self.libra_model)
        )

    @property
    def fish_missing(self):
        missing = []
        if not self.fish_runtime_ready:
            missing.append("Python 环境")
        if not fish_s1.model_ready(self.fish_model):
            missing.append("模型")
        if not self.ffmpeg:
            missing.append("FFmpeg")
        return missing

    @property
    def fish_ready(self):
        return not self.fish_missing

    @property
    def vox_missing(self):
        missing = []
        if not self.vox_runtime_ready:
            missing.append("Python 环境")
        if not voxtream3.encoder_ready():
            missing.append("ReDimNet2 声纹编码器")
        if not voxtream3.model_ready(self.vox_model):
            missing.append("模型或离线资源")
        if not self.ffmpeg:
            missing.append("FFmpeg")
        return missing

    @property
    def vox_ready(self):
        return not self.vox_missing

    @property
    def default_engine(self):
        requested = os.environ.get("SHANYE_LOCAL_TTS_ENGINE", "").strip().lower()
        if requested in {"omnivoice", OMNIVOICE_ENGINE} and self.omnivoice_ready:
            return OMNIVOICE_ENGINE
        if requested in {"zonos", LOCAL_ENGINE} and self.zonos_ready:
            return LOCAL_ENGINE
        if requested in {"libra", LIBRA_ENGINE} and self.libra_ready:
            return LIBRA_ENGINE
        if requested == FISH_S1_ENGINE and self.fish_ready:
            return FISH_S1_ENGINE
        if self.vox_ready:
            return VOXTREAM_ENGINE
        if self.zonos_ready:
            return LOCAL_ENGINE
        if self.omnivoice_ready:
            return OMNIVOICE_ENGINE
        if not self.libra_ready and self.fish_ready:
            return FISH_S1_ENGINE
        return LIBRA_ENGINE

    @property
    def status(self):
        fish_missing = self.fish_missing
        vox_missing = self.vox_missing
        engines = {
            VOXTREAM_ENGINE: {
                "id": VOXTREAM_ENGINE,
                "label": "VoXtream3",
                "available": not vox_missing,
                "supports_sps": True,
                "device": self.vox_device,
                "python": str(self.vox_python),
                "model_dir": str(self.vox_model),
                "missing": vox_missing,
            },
            LOCAL_ENGINE: {
                "id": LOCAL_ENGINE,
                "label": "ZONOS3-Mini",
                "available": self.zonos_ready,
                "device": "CPU",
                "binary": str(self.server_binary) if self.server_binary else "",
                "model_dir": str(self.model_dir) if self.model_dir else "",
            },
            OMNIVOICE_ENGINE: {
                "id": OMNIVOICE_ENGINE,
                "label": "OmniVoice",
                "available": self.omnivoice_ready,
                "device": os.environ.get("SHANYE_OMNIVOICE_DEVICE") or "auto",
                "python": str(self.omnivoice_python) if self.omnivoice_python else "",
                "model_dir": str(self.omnivoice_model) if self.omnivoice_model else "",
            },
            LIBRA_ENGINE: {
                "id": LIBRA_ENGINE,
                "label": "Libra-TTS",
                "available": self.libra_ready,
                "device": self._libra_device(),
                "backend": self.libra_backend,
                "python": str(self.libra_python) if self.libra_python else "",
                "model_dir": str(self.libra_model) if self.libra_model else "",
                "voices": ["nina", "sofia", "aliya", "maya", "omar", "jon", "bob", "sam"],
            },
            FISH_S1_ENGINE: {
                "id": FISH_S1_ENGINE,
                "label": "Fish Audio S1-mini",
                "available": not fish_missing,
                "device": self.fish_device,
                "python": str(self.fish_python),
                "model_dir": str(self.fish_model),
                "missing": fish_missing,
            },
        }
        if self.ready:
            available = [item["label"] for item in engines.values() if item["available"]]
            return {
                "available": True,
                "engine": self.default_engine,
                "engines": engines,
                "binary": str(self.server_binary) if self.server_binary else "",
                "cli_binary": str(self.binary) if self.binary else "",
                "model_dir": str(self.model_dir) if self.model_dir else "",
                "laci_heads": str(self.laci_heads) if self.laci_heads else "",
                "message": "本地离线推理已就绪：" + "、".join(available),
            }
        missing = []
        if not self.server_binary:
            missing.append("zonos3-server")
        if not self.model_dir or not (self.model_dir / "backbone-ptq.gguf").is_file():
            missing.append("backbone-ptq.gguf")
        if not self.model_dir or not (self.model_dir / "zac-keep2.gguf").is_file():
            missing.append("zac-keep2.gguf")
        if not self.laci_heads:
            missing.append("中文 LACI heads")
        omni_missing = []
        if not self.omnivoice_python:
            omni_missing.append("OmniVoice Python 环境")
        if not self._omnivoice_model_ready(self.omnivoice_model):
            omni_missing.append("OmniVoice 模型")
        libra_missing = []
        if not self.libra_python:
            libra_missing.append("Libra-TTS Python 环境")
        elif not self.libra_package_ready:
            libra_missing.append("libra-tts 包")
        if not self._libra_model_ready(self.libra_model):
            libra_missing.append("Libra-TTS 模型")
        missing.extend(omni_missing + libra_missing)
        missing.extend(f"S1-mini {name}" for name in fish_missing)
        missing.extend(f"VoXtream3 {name}" for name in vox_missing)
        return {
            "available": False,
            "engine": self.default_engine,
            "engines": engines,
            "binary": str(self.server_binary) if self.server_binary else "",
            "cli_binary": str(self.binary) if self.binary else "",
            "model_dir": str(self.model_dir) if self.model_dir else "",
            "message": "本地试听不可用，缺少 " + "、".join(missing),
        }

    def _libra_device(self):
        if self.libra_backend != "auto":
            return self.libra_backend.upper()
        if platform.system() == "Darwin" and platform.machine() == "arm64":
            return "MLX"
        return "CUDA/ONNX"

    def _environment(self):
        environment = os.environ.copy()
        paths = []
        if self.binary:
            paths.append(self.binary.parent)
        if self.server_binary:
            paths.append(self.server_binary.parent)
        if self.model_dir:
            paths.extend(
                (
                    self.model_dir,
                    self.model_dir.parent / "bin",
                    self.model_dir.parent / "Release",
                )
            )
        for layout in self._layouts():
            paths.extend(
                (
                    layout / "build-local" / "bin",
                    layout / "build-local" / "bin" / "Release",
                    layout / "build" / "bin",
                    layout / "build" / "bin" / "Release",
                    layout / "build" / "Release",
                )
            )
        existing = [str(path) for path in paths if path.is_dir()]
        if existing:
            environment["PATH"] = os.pathsep.join(dict.fromkeys(existing)) + os.pathsep + environment.get("PATH", "")
        return environment

    @staticmethod
    def _free_port():
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.bind(("127.0.0.1", 0))
            return sock.getsockname()[1]

    def _server_url(self, path):
        return f"http://127.0.0.1:{self.server_port}{path}"

    def _read_server_stderr(self, process):
        if process.stderr is None:
            return
        for line in process.stderr:
            self.server_stderr.append(line.rstrip())

    def _server_error(self, prefix):
        detail = "\n".join(self.server_stderr)[-1800:]
        return f"{prefix}{': ' + detail if detail else ''}"

    def _stop_server_locked(self):
        process, self.server_process = self.server_process, None
        self.server_port = None
        if process is None:
            return
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        if process.stderr:
            process.stderr.close()

    def close(self):
        """Stop the resident native worker when the workbench exits."""
        with self.server_lock:
            self._stop_server_locked()

    def _ensure_server(self):
        with self.server_lock:
            if self.server_process is not None and self.server_process.poll() is None:
                return
            self._stop_server_locked()
            self.server_stderr.clear()
            self.server_port = self._free_port()
            command = [
                str(self.server_binary),
                str(self.model_dir / "backbone-ptq.gguf"),
                "--cpu",
                "--zac-cpu",
                "--batch",
                "1",
                "--zac-threads",
                "1",
                "--max",
                str(ZONOS_PREVIEW_MAX_TOKENS),
                "--host",
                "127.0.0.1",
                "--port",
                str(self.server_port),
                "--tts-default-voices-dir",
                str(ROOT / "sounds"),
                "--laci-heads",
                f"cmn={self.laci_heads}",
            ]
            try:
                process = subprocess.Popen(
                    command,
                    cwd=str(self.server_binary.parent),
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    env=self._environment(),
                )
            except OSError as exc:
                self.server_port = None
                raise LocalSynthesisUnavailable(
                    f"无法启动本地 ZONOS3 服务：{exc}"
                ) from exc
            self.server_process = process
            threading.Thread(
                target=self._read_server_stderr,
                args=(process,),
                name="local-zonos3-stderr",
                daemon=True,
            ).start()

            deadline = time.monotonic() + float(
                os.environ.get("SHANYE_LOCAL_TTS_START_TIMEOUT", "90")
            )
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    self._stop_server_locked()
                    raise LocalSynthesisUnavailable(
                        self._server_error("本地 ZONOS3 服务启动失败")
                    )
                try:
                    request = urllib.request.Request(self._server_url("/v2/speakers"))
                    with urllib.request.urlopen(request, timeout=2):
                        return
                except (OSError, urllib.error.URLError):
                    time.sleep(0.2)
            self._stop_server_locked()
            raise LocalSynthesisUnavailable(
                self._server_error("本地 ZONOS3 服务启动超时")
            )

    def _generate_wav(self, text, entry, seed):
        self._ensure_server()
        try:
            codes = np.load(entry["codes"], allow_pickle=False)
        except (OSError, ValueError, EOFError) as exc:
            raise ValueError(f"本地音色「{entry['name']}」的预编码文件无法读取") from exc
        if codes.ndim != 2 or codes.shape[1] != 10:
            raise ValueError(f"本地音色「{entry['name']}」的预编码维度无效")
        payload = {
            "text": text,
            "language": "cmn",
            "speaker_mode": "reference",
            "speaker_reference_codes": codes.astype(np.int64).tolist(),
            "max_tokens": ZONOS_PREVIEW_MAX_TOKENS,
            "laci": True,
            "short_text": "auto",
            "stream": False,
            "format": "wav",
            "seed": seed,
            "temperature": 0.75,
            "topk": 80,
            "top_p": 0.69,
            "repetition_penalty": 2.4,
            "repetition_window": 96,
            "repetition_codebooks": 6,
        }
        request = urllib.request.Request(
            self._server_url("/v2/generate"),
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "X-TTS-Session-ID": "local-workbench",
            },
        )
        try:
            with urllib.request.urlopen(
                request,
                timeout=int(os.environ.get("SHANYE_LOCAL_TTS_TIMEOUT", "600")),
            ) as response:
                return response.read()
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", "replace").strip()
            raise RuntimeError(
                f"本地 ZONOS3 合成失败（HTTP {exc.code}）：{detail or exc.reason}"
            ) from exc
        except urllib.error.URLError as exc:
            if self.server_process is not None and self.server_process.poll() is not None:
                raise RuntimeError(
                    self._server_error("本地 ZONOS3 服务已退出")
                ) from exc
            raise RuntimeError(f"本地 ZONOS3 服务连接失败：{exc.reason}") from exc

    def _generate_reference_wav(self, engine, text, entry, export, job=None):
        if engine == VOXTREAM_ENGINE:
            label = "VoXtream3"
            command = [str(self.vox_python), "-m", "local.voxtream3", "--model", str(self.vox_model),
                       "--device", self.vox_device, "--text", text, "--ref-audio", str(entry["audio"])]
            target = voxtream3.preview_rate(entry, export or {})
            timeout = os.environ.get("SHANYE_VOXTREAM3_TIMEOUT", "900")
            if target is not None:
                command.extend(["--speaking-rate", str(target)])
                if job is not None:
                    return self._run_voxtream_controlled(job, command, timeout, target)
            return self._run_python_wav(label, command, timeout)
        if engine == FISH_S1_ENGINE:
            label = "Fish Audio S1-mini"
            command = [str(self.fish_python), "-m", "local.fish_s1", "--model", str(self.fish_model),
                       "--device", self.fish_device]
            timeout = os.environ.get("SHANYE_FISH_S1_TIMEOUT", "900")
        else:
            label = "OmniVoice"
            command = [str(self.omnivoice_python), str(ROOT / "local" / "omnivoice_infer.py"),
                       "--model", str(self.omnivoice_model),
                       "--device", os.environ.get("SHANYE_OMNIVOICE_DEVICE") or "auto",
                       "--steps", os.environ.get("SHANYE_OMNIVOICE_STEPS", "32")]
            timeout = os.environ.get("SHANYE_OMNIVOICE_TIMEOUT", "900")
        reference_text = ""
        if entry.get("text"):
            try:
                reference_text = entry["text"].read_text(encoding="utf-8-sig").strip()
            except (OSError, UnicodeError) as exc:
                raise ValueError(f"本地音色「{entry['name']}」的参考逐字稿无法读取") from exc
        if not reference_text:
            raise ValueError(
                f"本地音色「{entry['name']}」缺少逐字稿；{label} 离线试听需要声音旁边的同名 .txt"
            )
        command.extend(["--text", text, "--ref-audio", str(entry["audio"]), "--ref-text", reference_text,
                        "--speed", str((export or {}).get("speed", 1.0))])
        return self._run_python_wav(label, command, timeout)

    def _run_voxtream_controlled(self, job, command, timeout, target):
        with TemporaryDirectory(dir=self.output) as directory:
            control = Path(directory) / "rate.txt"
            with control.open("wb", buffering=0) as writer:
                with self.lock:
                    job["_rate_writer"] = writer
                    job["speaking_rate_sps"] = target
                try:
                    audio = self._run_python_wav(
                        "VoXtream3", [*command, "--rate-control", str(control)], timeout
                    )
                finally:
                    with self.lock:
                        job.pop("_rate_writer", None)
                        job.pop("speaking_rate_sps", None)
            # Only report changes the model consumed, including the initial target.
            changes = json.loads(control.with_suffix(".json").read_text(encoding="utf-8"))
            with self.lock:
                job["config"] = {**job["config"], "speaking_rate_changes": changes}
            return audio

    def _run_python_wav(self, label, command, timeout):
        temporary = self.output / f".preview-{uuid.uuid4().hex}.wav"
        environment = os.environ.copy()
        environment.update(
            {
                "HF_HUB_OFFLINE": "1",
                "TRANSFORMERS_OFFLINE": "1",
                "HF_DATASETS_OFFLINE": "1",
                "TOKENIZERS_PARALLELISM": "false",
                "PYTHONUNBUFFERED": "1",
                "PYTHONUTF8": "1",
            }
        )
        try:
            completed = subprocess.run(
                [*command, "--output", str(temporary)],
                cwd=str(ROOT),
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
                env=environment,
                timeout=int(timeout),
                check=False,
            )
            if completed.returncode != 0:
                detail = (completed.stderr or completed.stdout).strip()[-2400:]
                raise RuntimeError(f"{label} 本地试听失败：{detail or '未知错误'}")
            if not temporary.is_file():
                raise RuntimeError(f"{label} 未生成有效 WAV")
            return temporary.read_bytes()
        except subprocess.TimeoutExpired as exc:
            raise TimeoutError(f"{label} 本地试听超时") from exc
        finally:
            temporary.unlink(missing_ok=True)

    def _generate_libra_wav(self, text, entry, export, seed):
        if not self.libra_ready:
            self._unavailable(LIBRA_ENGINE)
        speed = float((export or {}).get("speed", 1.0) or 1.0)
        pace = "fast" if speed >= 1.15 else "slow" if speed <= 0.9 else ""
        style = str(entry.get("instruct") or "").strip().lower()
        command = [
            str(self.libra_python),
            str(ROOT / "local" / "libra_infer.py"),
            "--model",
            str(self.libra_model),
            "--backend",
            self.libra_backend,
            "--text",
            text,
            "--voice",
            str(entry.get("libra_voice") or "bob"),
            "--seed",
            str(seed),
        ]
        if style in LIBRA_STYLES:
            command.extend(("--style", style))
        if pace:
            command.extend(("--pace", pace))
        return self._run_python_wav("Libra-TTS", command, os.environ.get("SHANYE_LIBRA_TTS_TIMEOUT", "900"))

    def _unavailable(self, engine=None):
        engine = engine or self.default_engine
        status = self.status
        if engine == VOXTREAM_ENGINE:
            raise LocalSynthesisUnavailable(
                "VoXtream3 离线试听不可用，缺少 " + "、".join(self.vox_missing)
                + "。请先运行 python -m local.setup_voxtream3，离线试听不会下载模型。"
            )
        if engine == FISH_S1_ENGINE:
            raise LocalSynthesisUnavailable(
                "Fish Audio S1-mini 离线试听不可用，缺少 " + "、".join(self.fish_missing)
                + "。请先运行 python -m local.setup_fish_s1，离线试听不会下载模型。"
            )
        if engine == OMNIVOICE_ENGINE:
            raise LocalSynthesisUnavailable(
                "OmniVoice 离线试听不可用：请准备独立 Python 环境和本地模型；"
                "工作台离线时不会自动下载依赖或模型。"
            )
        if engine == LIBRA_ENGINE:
            raise LocalSynthesisUnavailable(
                "Libra-TTS 离线试听不可用：请准备 libra-tts Python 包和本地模型；"
                "工作台离线时不会自动下载依赖或模型。"
            )
        raise LocalSynthesisUnavailable(
            status["message"]
            + "。请先准备本机 ZONOS3 模型：backbone-ptq.gguf、zac-keep2.gguf；"
            "服务器离线时不会自动下载模型。"
        )

    @staticmethod
    def _passages(chapter, engine, entry, export):
        speed = float((export or {}).get("speed", 1))
        rate = 3.6
        rate_includes_pauses = False
        if engine == VOXTREAM_ENGINE:
            target = voxtream3.preview_rate(entry, export or {})
            # Keep the same selection at 1x for comparisons with control off.
            rate = target if target is not None else voxtream3.preview_rate(entry, {})
            speed = 1.0
            rate_includes_pauses = True
        elif engine in {OMNIVOICE_ENGINE, FISH_S1_ENGINE}:
            if entry.get("text") and entry.get("audio"):
                try:
                    import soundfile as sf
                    reference = entry["text"].read_text(encoding="utf-8-sig")
                    duration = sf.info(entry["audio"]).duration
                    if duration > 0 and has_spoken_content(reference):
                        rate = speech_units(reference) / duration
                        rate_includes_pauses = engine == FISH_S1_ENGINE
                except (ImportError, OSError, RuntimeError, UnicodeError):
                    pass
        elif engine == LIBRA_ENGINE:
            rate = 3.2
            speed = 1.15 if speed >= 1.15 else 0.9 if speed <= 0.9 else 1.0
        else:
            speed = 1.0  # The native ZONOS3 preview runs at its recorded pace.
        return preview_passages(chapter, units_per_second=rate, speed=speed,
                                rate_includes_pauses=rate_includes_pauses)

    def preview_choices(self, payload, library, voice_catalog):
        chapter = library.payload(payload["book_id"], [payload["chapter_id"]])[0]
        engine = payload.get("local_engine") or self.default_engine
        entry = voice_catalog.entry(payload.get("voice_preset_version_id", ""), engine=engine) or {}
        groups = self._passages(chapter, engine, entry, payload.get("export"))
        result = {"items": [part.summary(i) for i, part in enumerate(groups, 1)]}
        if engine == VOXTREAM_ENGINE:
            result["speaking_rate_sps"] = voxtream3.preview_rate(entry, payload.get("export") or {})
        return result

    @staticmethod
    def _preview_title(chapter):
        title = re.sub(r"[《》〈〉「」『』【】（）()［］\[\]]", "", chapter["title"]).strip()
        return normalize_tts_text(re.sub(r"[。！？!?…]+$", "", title))

    @staticmethod
    def _public_job(job):
        return {
            key: value
            for key, value in job.items()
            if not key.startswith("_")
        }

    def list_jobs(self):
        with self.lock:
            return sorted(
                (self._public_job(job) for job in self.jobs.values()),
                key=lambda item: item["created"],
                reverse=True,
            )

    def job(self, identifier):
        with self.lock:
            job = self.jobs.get(identifier)
            if job is None:
                raise KeyError("本地试听任务不存在")
            return self._public_job(job)

    def artifact(self, identifier):
        with self.lock:
            artifact = self.artifacts.get(identifier)
        if artifact is None:
            raise KeyError("本地试听产物不存在")
        if not Path(artifact["audio_path"]).is_file() or not Path(artifact["manifest_path"]).is_file():
            raise KeyError("本地试听产物文件不存在")
        return artifact

    def submit_preview(self, payload, key, library, voice_catalog):
        if not isinstance(payload, dict):
            raise ValueError("试听参数无效")
        requested_engine = str(payload.get("local_engine") or self.default_engine).lower()
        if requested_engine in {"omnivoice", OMNIVOICE_ENGINE}:
            engine = OMNIVOICE_ENGINE
        elif requested_engine in {FISH_S1_ENGINE, VOXTREAM_ENGINE}:
            engine = requested_engine
        elif requested_engine in {"libra", LIBRA_ENGINE}:
            engine = LIBRA_ENGINE
        else:
            engine = LOCAL_ENGINE
        if engine == OMNIVOICE_ENGINE and not self.omnivoice_ready:
            self._unavailable(engine)
        if engine == FISH_S1_ENGINE and not self.fish_ready:
            self._unavailable(engine)
        if engine == VOXTREAM_ENGINE and not self.vox_ready:
            self._unavailable(engine)
        if engine == LOCAL_ENGINE and not self.zonos_ready:
            self._unavailable(engine)
        if engine == LIBRA_ENGINE and not self.libra_ready:
            self._unavailable(engine)
        chapter_ids = payload.get("chapter_ids") or []
        if len(chapter_ids) != 1:
            raise ValueError("离线试听一次只能选择一个章节")
        voice_id = payload.get("voice_preset_version_id", "")
        entry = voice_catalog.entry(voice_id, engine=engine)
        if entry is None:
            raise ValueError("服务器离线时只能试听本地音色或 Libra-TTS 内置音色")
        if engine == OMNIVOICE_ENGINE and not entry.get("omnivoice_ready"):
            raise ValueError(f"本地音色「{entry['name']}」缺少 OmniVoice 所需的参考逐字稿")
        if engine == FISH_S1_ENGINE and not entry.get("transcript_available"):
            raise ValueError(f"本地音色「{entry['name']}」需要 S1-mini 的参考录音和同名 .txt 逐字稿")
        if engine == VOXTREAM_ENGINE and not entry.get("audio"):
            raise ValueError(f"本地音色「{entry['name']}」缺少 VoXtream3 所需的参考录音")
        if engine == LOCAL_ENGINE and not entry["ready"]:
            raise ValueError(f"本地音色「{entry['name']}」{entry['ready_reason']}")
        if engine == LIBRA_ENGINE and not entry.get("libra_ready"):
            raise ValueError(f"本地音色「{entry['name']}」不是 Libra-TTS 内置音色")
        chapter = library.payload(payload["book_id"], chapter_ids)[0]
        passage_id = payload.get("preview_passage_id")
        segment_id = payload.get("preview_segment_id")
        groups = self._passages(chapter, engine, entry, payload.get("export"))
        number = None
        if segment_id is not None and passage_id is None:
            # An older workbench may still retry its original single-row request.
            body = [item for group in groups for item in group.items if item["id"] == segment_id]
            if not body:
                raise ValueError("所选试听段落已失效，请重新选择")
            number = body[0]["segment_index"] + 1
            title = ""
        else:
            selected = next(((i, group) for i, group in enumerate(groups, 1)
                             if passage_id is None or group.id == passage_id), None)
            if passage_id is not None and selected is None:
                raise ValueError("试听分段已变化，请重新选择")
            number, group = selected or (None, None)
            body = group.items if group else []
            title = self._preview_title(chapter) if number in (None, 1) else ""
        spoken_body = "".join(item["spoken_text"].strip() for item in body)
        # OmniVoice needs the original dialogue marks when planning each take.
        if engine != OMNIVOICE_ENGINE:
            spoken_body = normalize_tts_text(spoken_body)
        text = "。".join(piece for piece in (title, spoken_body) if piece)
        if not text:
            raise ValueError("章节没有可朗读的正文")
        job_id = "local-" + uuid.uuid4().hex
        chapter_ref = {
            "chapter_id": chapter["id"],
            "revision_id": chapter["current_revision"],
            "title": chapter["title"],
            "chapter_number": chapter["chapter_number"],
            "chapter_index": chapter["chapter_index"],
            "artifact_id": None,
        }
        now = time.time()
        job = {
            "id": job_id,
            "kind": "preview",
            "state": "queued",
            "phase": "synthesis",
            "created": now,
            "updated": now,
            "request": payload,
            "config": {
                "preset_name": entry["name"],
                "engine": engine,
                "speaker": entry["speaker"],
                "export": payload.get("export") or {},
            },
            "counts": {"total": 1, "completed": 0, "failed": 0, "skipped": 0, "reused": 0},
            "chapters": [chapter_ref],
            **({"preview_segment_number": number} if number is not None else {}),
            "errors": [],
            "events": [{"seq": 1, "created": now, "event": "accepted", "data": {"engine": engine}}],
            "_idempotency_key": key,
            "_chapter": chapter,
            "_body": body,
            "_text": text,
            "_title": title,
            "_entry": entry,
            "_engine": engine,
            "_process": None,
        }
        with self.lock:
            if key:
                for existing in self.jobs.values():
                    if existing.get("_idempotency_key") == key:
                        if existing["request"] != payload:
                            raise ValueError("同一提交标识不能用于不同的试听请求")
                        return existing["id"]
            self.jobs[job_id] = job
        threading.Thread(
            target=self._run,
            args=(job_id,),
            name=f"local-preview-{job_id[-8:]}",
            daemon=True,
        ).start()
        return job_id

    def _run(self, job_id):
        with self.lock:
            job = self.jobs.get(job_id)
            if not job:
                return
            text = job["_text"]
            entry = job["_entry"]
            job["state"] = "running"
            job["updated"] = time.time()
        artifact_id = "local-artifact-" + uuid.uuid4().hex
        temporary = self.output / f".{artifact_id}.wav"
        audio = self.output / f"{artifact_id}.wav"
        try:
            if job["_engine"] in REFERENCE_ENGINES:
                generated = self._generate_reference_wav(
                    job["_engine"],
                    text,
                    entry,
                    job["request"].get("export") or {},
                    job=job,
                )
            elif job["_engine"] == LIBRA_ENGINE:
                generated = self._generate_libra_wav(
                    text,
                    entry,
                    job["request"].get("export") or {},
                    int(digest(job_id)[:8], 16),
                )
            else:
                generated = self._generate_wav(
                    text,
                    entry,
                    int(digest(job_id)[:8], 16),
                )
            temporary.write_bytes(generated)
            with wave.open(str(temporary), "rb") as wav:
                sample_rate = wav.getframerate()
                frames = wav.getnframes()
                channels = wav.getnchannels()
            if sample_rate <= 0 or frames <= 0 or channels != 1:
                raise RuntimeError("本地试听返回了无效 WAV")
            temporary.replace(audio)
            duration_ms = round(frames * 1000 / sample_rate)
            manifest = self._manifest(job, artifact_id, audio, duration_ms, text)
            manifest_path = self.output / f"{artifact_id}.json"
            manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
            with self.lock:
                self.artifacts[artifact_id] = {
                    "id": artifact_id,
                    "audio_path": str(audio),
                    "manifest_path": str(manifest_path),
                    "audio_sha256": file_digest(audio),
                    "manifest_sha256": file_digest(manifest_path),
                    "complete": False,
                    "duration_ms": duration_ms,
                }
                job["chapters"][0]["artifact_id"] = artifact_id
                job["counts"]["completed"] = 1
                job["state"] = "succeeded"
                job["updated"] = time.time()
                job["events"].append(
                    {
                        "seq": len(job["events"]) + 1,
                        "created": time.time(),
                        "event": "artifact-ready",
                        "data": {"artifact_id": artifact_id},
                    }
                )
        except TimeoutError:
            self._fail(job_id, "本地试听超时；可缩短试听文本或降低本机负载")
        except Exception as exc:
            self._fail(job_id, str(exc))
        finally:
            temporary.unlink(missing_ok=True)
            with self.lock:
                job = self.jobs.get(job_id)
                if job:
                    job["_process"] = None

    def _manifest(self, job, artifact_id, audio, duration_ms, text):
        chapter = job["_chapter"]
        cues = []
        body = job["_body"]
        title_duration = 0
        if job["_title"]:
            title_duration = min(duration_ms, 1500, max(500, duration_ms // 8)) if body else duration_ms
            cues.append(
                {
                    "kind": "chapter_title",
                    "sentence_index": -1,
                    "start_ms": 0,
                    "end_ms": title_duration,
                    "start_utf16": 0,
                    "end_utf16": 0,
                    "original_text": chapter["title"],
                }
            )
        total_chars = max(1, sum(len(item["spoken_text"]) for item in body))
        position = title_duration
        chars = 0
        for item in body:
            chars += len(item["spoken_text"])
            end = title_duration + round((duration_ms - title_duration) * chars / total_chars)
            cues.append(
                {
                    "kind": "body",
                    "sentence_index": item["sentence_index"],
                    "start_ms": position,
                    "end_ms": end,
                    "start_utf16": item["start_utf16"],
                    "end_utf16": item["end_utf16"],
                    "original_text": item["original_text"],
                }
            )
            position = end
        return {
            "schema_version": 2,
            "artifact_id": artifact_id,
            "book_id": chapter["book_id"],
            "chapter_id": chapter["id"],
            "source_revision": chapter["current_revision"],
            "source_sha256": chapter["source_sha256"],
            "title": chapter["title"],
            "chapter_number": chapter["chapter_number"],
            "chapter_index": chapter["chapter_index"],
            "offsets": "UTF-16 into Android Chapter.text",
            "complete": False,
            "profile": {
                "speaker": job["_entry"]["speaker"],
                "preset_name": job["_entry"]["name"],
                "engine": job["_engine"],
                **({"speaking_rate_changes": job["config"]["speaking_rate_changes"]}
                   if "speaking_rate_changes" in job["config"] else {}),
            },
            "export": job["request"].get("export") or {},
            "audio_file": audio.name,
            "audio_sha256": file_digest(audio),
            "duration_ms": duration_ms,
            "speed": (job["request"].get("export") or {}).get("speed", 1.0),
            "text": text,
            **({"preview_segment_number": job["preview_segment_number"]} if "preview_segment_number" in job else {}),
            "cues": cues,
            "title_cues": [cues[0]] if cues and cues[0]["sentence_index"] < 0 else [],
        }

    def _fail(self, job_id, message):
        with self.lock:
            job = self.jobs.get(job_id)
            if not job:
                return
            job["state"] = "cancelled" if message == "已取消" else "failed"
            job["error"] = message
            job["counts"]["failed"] = 0 if job["state"] == "cancelled" else 1
            job["updated"] = time.time()
            job["events"].append(
                {
                    "seq": len(job["events"]) + 1,
                    "created": time.time(),
                    "event": job["state"],
                    "data": {"error": message},
                }
            )

    def action(self, identifier, operation, *, speaking_rate_sps=None):
        with self.lock:
            job = self.jobs.get(identifier)
            if not job:
                raise KeyError("本地试听任务不存在")
            if operation == "set-speaking-rate":
                if job["state"] != "running" or "_rate_writer" not in job:
                    raise ValueError("此任务未开启语速控制或已结束")
                target = voxtream3.validate_sps(speaking_rate_sps)
                job["_rate_writer"].write(f"{target}\n".encode("ascii"))
                job["speaking_rate_sps"] = target
                job["updated"] = time.time()
                return identifier
            if operation == "cancel" and job["state"] not in {"succeeded", "failed", "cancelled"}:
                job["state"] = "cancelling"
                job["updated"] = time.time()
                return identifier
            if operation == "pause":
                raise ValueError("离线试听不支持暂停，请直接取消后重新试听")
            if operation == "resume":
                raise ValueError("离线试听不支持继续")
            raise ValueError("本地试听任务不支持此操作")
