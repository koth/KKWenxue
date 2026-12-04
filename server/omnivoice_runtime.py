from __future__ import annotations

from collections import deque
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import time

import numpy as np

from tts.common import file_digest, has_spoken_content
from .config import OMNIVOICE_ENGINE, OMNIVOICE_REVISION
from .text_normalization import normalize_tts_text
from .speech_verify import SpeechVerifier
from .zonos_runtime import content_report, generation_seed


class OmniVoiceEngine:
    def __init__(self, settings, status):
        self.settings = settings
        self.status = status
        self.process = None
        self.responses = None
        self.stderr = deque(maxlen=50)
        self.last_execution = {}
        self.verifier = SpeechVerifier(settings)

    def close(self):
        self.verifier.close()
        process, self.process = self.process, None
        self.responses = None
        if process is None:
            return
        if process.poll() is None:
            try:
                process.stdin.write("\n")
                process.stdin.flush()
            except (BrokenPipeError, OSError, ValueError):
                pass
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        for stream in (process.stdin, process.stdout, process.stderr):
            if stream:
                stream.close()

    def _read_stdout(self, process, responses):
        for line in process.stdout:
            try:
                responses.put(json.loads(line))
            except (TypeError, ValueError):
                self.stderr.append("invalid OmniVoice response: " + line.rstrip())

    def _read_stderr(self, process):
        for line in process.stderr:
            self.stderr.append(line.rstrip())

    def _start(self):
        if self.process is not None and self.process.poll() is None:
            return
        self.close()
        if not self.settings.omnivoice_ready:
            raise RuntimeError("OmniVoice 服务端 Python 环境或模型不完整")
        self.settings.state.mkdir(parents=True, exist_ok=True)
        self.status.update(model="loading", engine=OMNIVOICE_ENGINE, gpu="loading")
        responses = queue.Queue()
        command = [
            str(self.settings.omnivoice_python),
            str(Path(__file__).with_name("omnivoice_service.py")),
            "--model", str(self.settings.omnivoice_model_path),
            "--device", self.settings.omnivoice_device,
            "--audio-tokenizer-device", self.settings.omnivoice_audio_tokenizer_device,
            "--steps", str(self.settings.omnivoice_steps),
            "--flashinfer", "1" if self.settings.omnivoice_flashinfer else "0",
            "--cuda-graph", "1" if self.settings.omnivoice_cuda_graph else "0",
            "--cuda-graph-buckets", ",".join(
                str(value) for value in self.settings.omnivoice_cuda_graph_buckets
            ),
        ]
        environment = dict(os.environ)
        environment.update({
            "HF_HUB_OFFLINE": "1",
            "TRANSFORMERS_OFFLINE": "1",
            "HF_DATASETS_OFFLINE": "1",
            "TOKENIZERS_PARALLELISM": "false",
            "PYTORCH_CUDA_ALLOC_CONF": os.environ.get(
                "PYTORCH_CUDA_ALLOC_CONF", "expandable_segments:True"
            ),
            # flashinfer's JIT compiler is installed in the OmniVoice venv.
            "PATH": str(self.settings.omnivoice_python.parent) + os.pathsep
                    + os.environ.get("PATH", ""),
        })
        process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
            env=environment,
        )
        self.process = process
        self.responses = responses
        threading.Thread(target=self._read_stdout, args=(process, responses), daemon=True).start()
        threading.Thread(target=self._read_stderr, args=(process,), daemon=True).start()
        deadline = time.monotonic() + self.settings.omnivoice_timeout
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise RuntimeError("OmniVoice 启动失败：" + "\n".join(self.stderr)[-2000:])
            try:
                response = responses.get(timeout=min(1, max(.05, deadline - time.monotonic())))
            except queue.Empty:
                continue
            if response.get("event") == "ready":
                self.status.update(
                    model="ready",
                    engine=OMNIVOICE_ENGINE,
                    gpu=response.get("device", self.settings.omnivoice_device),
                    flashinfer=response.get("flashinfer", False),
                    cuda_graph=response.get("cuda_graph", False),
                    audio_tokenizer_device=response.get("audio_tokenizer_device", "unknown"),
                    cuda_graph_buckets=response.get("cuda_graph_buckets", []),
                )
                return
            if response.get("event") == "failed":
                raise RuntimeError("OmniVoice 启动失败：" + response.get("error", "unknown error"))
        self.close()
        raise TimeoutError("OmniVoice 启动超时")

    def _request(self, request):
        self._start()
        process = self.process
        responses = self.responses
        try:
            process.stdin.write(json.dumps(request, ensure_ascii=False) + "\n")
            process.stdin.flush()
        except (BrokenPipeError, OSError) as exc:
            self.close()
            raise RuntimeError("OmniVoice 服务进程已退出") from exc
        deadline = time.monotonic() + self.settings.omnivoice_timeout
        while time.monotonic() < deadline:
            # A killed CUDA process cannot put an error on the response queue.
            # Detect it promptly instead of blocking until the full timeout.
            if process.poll() is not None:
                detail = "\n".join(self.stderr)[-2000:]
                self.close()
                raise RuntimeError("OmniVoice 服务进程已退出：" + detail)
            try:
                response = responses.get(timeout=min(1, max(.05, deadline - time.monotonic())))
            except queue.Empty:
                continue
            if not response.get("ok"):
                raise RuntimeError(response.get("error", "OmniVoice 合成失败"))
            return response
        self.close()
        raise TimeoutError("OmniVoice 合成超时")

    def generate(self, rows, config):
        if config.get("engine") != OMNIVOICE_ENGINE or config.get("inference_revision") != OMNIVOICE_REVISION:
            raise RuntimeError("旧合成配置已停用，请使用当前 OmniVoice 服务端引擎创建任务")
        if not config.get("ref_audio_path") or not config.get("ref_audio_sha256"):
            raise RuntimeError("OmniVoice 任务缺少参考音频")
        ref_path = (self.settings.audio / config["ref_audio_path"]).resolve()
        if (not ref_path.is_relative_to(self.settings.audio.resolve())
                or not ref_path.is_file()
                or file_digest(ref_path) != config["ref_audio_sha256"]):
            raise RuntimeError("参考音频缓存已变更，当前任务不能使用其他音色")
        speed = float(config.get("speed", 1.0))
        texts = []
        for row in rows:
            if not has_spoken_content(row["spoken_text"]):
                texts.append("")
            else:
                texts.append(normalize_tts_text(row["spoken_text"]))
        results = [None] * len(rows)
        for start in range(0, len(rows), max(1, self.settings.omnivoice_batch_size)):
            batch_rows = rows[start:start + max(1, self.settings.omnivoice_batch_size)]
            batch_texts = texts[start:start + len(batch_rows)]
            valid = [(index, text) for index, text in enumerate(batch_texts) if text]
            if not valid:
                for batch_index, row in enumerate(batch_rows):
                    self.last_execution[row["id"]] = {"engine": OMNIVOICE_ENGINE, "state": "skipped"}
                    results[start + batch_index] = ValueError("当前分段没有可朗读文本")
                continue
            with tempfile.TemporaryDirectory(prefix="omnivoice-", dir=self.settings.state) as temp_dir:
                output_paths = [str(Path(temp_dir) / f"{index}.npy") for index, _ in valid]
                started = time.monotonic()
                response = self._request({
                    "op": "generate",
                    "texts": [text for _, text in valid],
                    "ref_audio": str(ref_path),
                    "ref_text": config.get("ref_text", ""),
                    "speed": speed,
                    "steps": self.settings.omnivoice_steps,
                    "seed": generation_seed(batch_rows[0], config),
                    "outputs": output_paths,
                })
                elapsed = time.monotonic() - started
                for (index, _), output_path in zip(valid, response["files"]):
                    samples = np.asarray(np.load(output_path, allow_pickle=False), dtype=np.float32)
                    row = batch_rows[index]
                    execution = {
                        "seed": config.get("seed", 42),
                        "engine": OMNIVOICE_ENGINE,
                        "batch_size": len(valid),
                        "inference_revision": OMNIVOICE_REVISION,
                        "reference_cache_hit": response.get("prompt_cache_hit", False),
                        "steps": self.settings.omnivoice_steps,
                        "generation_seconds": elapsed / len(valid),
                        "state": "completed",
                    }
                    self.last_execution[row["id"]] = execution
                    if config.get("verification"):
                        report = content_report(self.verifier.verify(row["spoken_text"], samples))
                        execution["verification_checks"] = [report]
                        if not report["accepted"]:
                            execution.update(state="rejected-content", error="OmniVoice 内容校验未通过")
                            results[start + index] = ValueError(
                                "朗读内容校验未通过，当前片段未发布"
                            )
                            continue
                        execution["content_verified"] = True
                    results[start + index] = samples
        return results
