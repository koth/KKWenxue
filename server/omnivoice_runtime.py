"""Resident OmniVoice CUDA service: cached clone prompts, bounded utterances, QA."""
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
from tts.audio import quiet_edge
from .config import OMNIVOICE_ENGINE, OMNIVOICE_REVISION
from .text_normalization import normalize_tts_text
from .speech_verify import SpeechVerifier
from .zonos_runtime import bounded_generation_texts, content_report, generation_seed

# Inference-only splitting, exactly as ZONOS3 does: the catalogue keeps its
# 160-character source segments for stable IDs and Android UTF-16 anchors, but
# OmniVoice is far more reliable on short complete clauses. The library's own
# chunking only triggers above 30s of estimated audio, which these segments
# never reach, so it is inert here.
OMNIVOICE_SPEECH_PLAN = "omnivoice-bounded96-v1"
GENERATION_MAX_CHARS = 96

# A clause join sits on the punctuation that bounded_generation_texts cut at,
# so the gap belongs to that mark rather than to a fixed constant. These follow
# the pause lengths the ZONOS3 plan already publishes; only the difference to
# the silence the model already produced is inserted.
JOIN_PAUSE_MS = {
    "，,﹐、､﹑": 250,
    "；;﹔": 400,
    "：:﹕": 300,
    "。｡": 500,
    "！!﹗": 500,
    "？?﹖": 500,
    "…⋯": 500,
}
# Cut points that fell on a space or the hard character limit carry no
# punctuation of their own; treat them as the weakest possible boundary.
DEFAULT_JOIN_PAUSE_MS = 120


def join_pause_ms(text):
    """Pause owed at a clause join, taken from the punctuation it was cut at."""
    tail = text.rstrip()
    while tail and tail[-1] in "”’」』》〉）)]}】〕":
        tail = tail[:-1]
    if not tail:
        return DEFAULT_JOIN_PAUSE_MS
    mark = tail[-1]
    for group, pause in JOIN_PAUSE_MS.items():
        if mark in group:
            return pause
    return DEFAULT_JOIN_PAUSE_MS


SERVICE_SCRIPT = Path(__file__).with_name("omnivoice_service.py")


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
            str(SERVICE_SCRIPT),
            "--model", str(self.settings.omnivoice_model_path),
            "--device", str(self.settings.omnivoice_device),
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
        if config.get("speech_plan") != OMNIVOICE_SPEECH_PLAN:
            raise RuntimeError("未知的 OmniVoice 朗读策略")
        if not config.get("ref_audio_path") or not config.get("ref_audio_sha256"):
            raise RuntimeError("OmniVoice 任务缺少参考音频")
        if not (config.get("ref_text") or "").strip():
            raise RuntimeError("OmniVoice 任务缺少参考逐字稿，无法估算朗读时长")
        ref_path = (self.settings.audio / config["ref_audio_path"]).resolve()
        if (not ref_path.is_relative_to(self.settings.audio.resolve())
                or not ref_path.is_file()
                or file_digest(ref_path) != config["ref_audio_sha256"]):
            raise RuntimeError("参考音频缓存已变更，当前任务不能使用其他音色")
        speed = float(config.get("speed", 1.0))
        results = [None] * len(rows)
        # One source segment becomes several short clauses, all sent in a single
        # resident request so the service still batches across them.
        plan = []
        for row in rows:
            if not has_spoken_content(row["spoken_text"]):
                plan.append(None)
                continue
            native = normalize_tts_text(row["spoken_text"])
            plan.append(bounded_generation_texts(native, GENERATION_MAX_CHARS))
        seed = generation_seed(rows[0], config) if rows else 0
        for start in range(0, len(rows), max(1, self.settings.omnivoice_batch_size)):
            batch_rows = rows[start:start + max(1, self.settings.omnivoice_batch_size)]
            batch_plan = plan[start:start + len(batch_rows)]
            # Flatten to a single request: the resident service batches across
            # clauses, which is the whole point of splitting at 96 characters.
            requests = [
                (index, position, text)
                for index, fragments in enumerate(batch_plan)
                if fragments
                for position, text in enumerate(fragments)
            ]
            if not requests:
                for batch_index, row in enumerate(batch_rows):
                    self.last_execution[row["id"]] = {"engine": OMNIVOICE_ENGINE, "state": "skipped"}
                    results[start + batch_index] = ValueError("当前分段没有可朗读文本")
                continue
            with tempfile.TemporaryDirectory(prefix="omnivoice-", dir=self.settings.state) as temp_dir:
                output_paths = [
                    str(Path(temp_dir) / f"{index}-{position}.npy")
                    for index, position, _ in requests
                ]
                began = time.monotonic()
                response = self._request({
                    "op": "generate",
                    "texts": [text for _, _, text in requests],
                    "ref_audio": str(ref_path),
                    "ref_text": config["ref_text"],
                    "speed": speed,
                    "steps": self.settings.omnivoice_steps,
                    "seed": seed,
                    "outputs": output_paths,
                })
                elapsed = (time.monotonic() - began) / len(requests)
                clips = {}
                for (index, position, _), output_path in zip(requests, response["files"]):
                    clips.setdefault(index, {})[position] = np.asarray(
                        np.load(output_path, allow_pickle=False), dtype=np.float32
                    )
                for batch_index, row in enumerate(batch_rows):
                    fragments = batch_plan[batch_index]
                    if not fragments:
                        self.last_execution[row["id"]] = {"engine": OMNIVOICE_ENGINE, "state": "skipped"}
                        results[start + batch_index] = ValueError("当前分段没有可朗读文本")
                        continue
                    try:
                        results[start + batch_index] = self._assemble(
                            row, fragments, clips[batch_index], config, elapsed, response, seed
                        )
                    except Exception as exc:
                        execution = self.last_execution.get(row["id"])
                        # A content rejection has already recorded its own
                        # terminal state; do not relabel it as a crash.
                        if execution and execution.get("state") == "completed":
                            execution.update(state="failed", error=str(exc))
                        results[start + batch_index] = exc
        return results

    def _assemble(self, row, fragments, clips, config, elapsed, response, seed):
        parts = []
        for position, text in enumerate(fragments):
            parts.append(dict(
                part_index=position,
                text=text,
                state="completed",
                generation_seconds=elapsed,
                audio_seconds=len(clips[position]) / 24000,
            ))
        execution = {
            "seed": seed,
            "engine": OMNIVOICE_ENGINE,
            "inference_revision": OMNIVOICE_REVISION,
            "speech_plan": OMNIVOICE_SPEECH_PLAN,
            "reference_cache_hit": response.get("prompt_cache_hit", False),
            "steps": self.settings.omnivoice_steps,
            "batch_size": len(fragments),
            "generation_seconds": elapsed * len(fragments),
            "parts": parts,
            "joins": [],
            "verification_checks": [],
            "state": "completed",
        }
        self.last_execution[row["id"]] = execution
        arrays = []
        for position, text in enumerate(fragments):
            if position:
                # The model already renders its own trailing silence for the
                # punctuation it was given, so only the shortfall against the
                # pause that mark deserves is inserted.
                target = join_pause_ms(fragments[position - 1])
                existing = quiet_edge(clips[position - 1], 24000, tail=True)
                insert = max(0, round(target * 24) - existing)
                if insert:
                    arrays.append(np.zeros(insert, dtype=np.float32))
                execution["joins"].append(dict(
                    after_part=position - 1,
                    reason=fragments[position - 1].rstrip()[-1:] or "space",
                    target_ms=target,
                    existing_ms=round(existing * 1000 / 24000),
                    inserted_ms=round(insert * 1000 / 24000),
                ))
            arrays.append(clips[position])
        samples = np.concatenate(arrays)
        if config.get("verification_override"):
            execution["verification_overridden"] = config["verification_override"]
        if config.get("verification") and not config.get("verification_override"):
            self._verify(row, fragments, clips, samples, execution)
        execution["audio_seconds"] = len(samples) / 24000
        return samples

    def _verify(self, row, fragments, clips, samples, execution):
        """Whole-segment check, falling back to per-clause coverage.

        A single ASR pass over concatenated clauses can misalign repeated words
        at an artificial boundary. Rechecking each generated clip still rejects
        a real omission, because the missing text stays absent from its clip.
        """
        report = content_report(self.verifier.verify(row["spoken_text"], samples))
        execution["verification_checks"].append(report)
        if not report["accepted"] and len(fragments) > 1:
            fragment_checks = []
            for position, text in enumerate(fragments):
                fragment_report = content_report(self.verifier.verify(text, clips[position]))
                fragment_checks.append(fragment_report)
                execution["verification_checks"].append({
                    **fragment_report,
                    "scope": "generated-fragment",
                    "text": text,
                })
            if fragment_checks and all(check["accepted"] for check in fragment_checks):
                report = {
                    **report,
                    "accepted": True,
                    "tolerated": True,
                    "fallback": "per-fragment-coverage",
                    "fragment_checks": fragment_checks,
                }
                execution["verification_checks"][0] = report
        if not report["accepted"]:
            for part in execution["parts"]:
                part["state"] = "rejected-content"
            execution.update(state="rejected-content", error="OmniVoice 内容校验未通过")
            raise ValueError(
                "朗读内容校验未通过，存在明显漏读或大段内容差异，当前片段未发布；"
                f"预期「{row['spoken_text'][:160]}」；识别「{report.get('transcript', '')[:160]}」"
            )
        execution["content_verified"] = True
