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
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid
import wave

import numpy as np

from server.text_normalization import normalize_tts_text
from tts.common import digest, file_digest, has_spoken_content


ROOT = Path(__file__).resolve().parents[1]
LOCAL_ENGINE = "zonos3-mini-ggml-cpu-offline-server-v2"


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

    @property
    def ready(self):
        return bool(
            self.server_binary
            and self.model_dir
            and self.laci_heads
            and (self.model_dir / "backbone-ptq.gguf").is_file()
            and (self.model_dir / "zac-keep2.gguf").is_file()
        )

    @property
    def status(self):
        if self.ready:
            return {
                "available": True,
                "engine": LOCAL_ENGINE,
                "binary": str(self.server_binary),
                "cli_binary": str(self.binary) if self.binary else "",
                "model_dir": str(self.model_dir),
                "laci_heads": str(self.laci_heads),
                "message": "本地 ZONOS3 CPU 推理已就绪",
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
        return {
            "available": False,
            "engine": LOCAL_ENGINE,
            "binary": str(self.server_binary) if self.server_binary else "",
            "cli_binary": str(self.binary) if self.binary else "",
            "model_dir": str(self.model_dir) if self.model_dir else "",
            "message": "本地试听不可用，缺少 " + "、".join(missing),
        }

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
                "800",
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
            "max_tokens": 800,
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

    def _unavailable(self):
        status = self.status
        raise LocalSynthesisUnavailable(
            status["message"]
            + "。请先准备本机模型：backbone-ptq.gguf、zac-keep2.gguf；"
            "服务器离线时不会自动下载模型。"
        )

    @staticmethod
    def _preview_text(chapter):
        title = re.sub(r"[《》〈〉「」『』【】（）()［］\[\]]", "", chapter["title"]).strip()
        title = re.sub(r"[。！？!?…]+$", "", title)
        pieces = [
            item["spoken_text"].strip()
            for item in chapter.get("segments", [])
            if item.get("sentence_index", -1) >= 0
            and has_spoken_content(item.get("spoken_text", ""))
        ]
        body = ""
        for piece in pieces:
            if len(body) >= 220:
                break
            body += piece
        body = body[:240]
        # Keep the source text and UTF-16 cues unchanged, but send the same
        # punctuation-normalized form that the server uses to the tokenizer.
        # In particular, stacked book-title/bracket marks must not become
        # accidental model input or a long run of pause tokens.
        title = normalize_tts_text(title)
        body = normalize_tts_text(body)
        if title and body:
            return f"{title}。{body}"
        return title or body

    @staticmethod
    def _cue_specs(chapter):
        selected = [
            item
            for item in chapter.get("segments", [])
            if item.get("sentence_index", -1) >= 0
            and has_spoken_content(item.get("spoken_text", ""))
        ]
        body = []
        chars = 0
        for item in selected:
            body.append(item)
            chars += len(item.get("spoken_text", ""))
            if chars >= 220:
                break
        return body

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
        if not self.ready:
            self._unavailable()
        if not isinstance(payload, dict):
            raise ValueError("试听参数无效")
        chapter_ids = payload.get("chapter_ids") or []
        if len(chapter_ids) != 1:
            raise ValueError("离线试听一次只能选择一个章节")
        voice_id = payload.get("voice_preset_version_id", "")
        entry = voice_catalog.entry(voice_id)
        if entry is None:
            raise ValueError("服务器离线时只能试听 sounds/ 下已预编码的本地音色")
        if not entry["ready"]:
            raise ValueError(f"本地音色「{entry['name']}」{entry['ready_reason']}")
        with self.lock:
            for existing in self.jobs.values():
                if existing.get("_idempotency_key") == key:
                    return existing["id"]
        chapter = library.payload(payload["book_id"], chapter_ids)[0]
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
                "engine": LOCAL_ENGINE,
                "speaker": entry["speaker"],
                "export": payload.get("export") or {},
            },
            "counts": {"total": 1, "completed": 0, "failed": 0, "skipped": 0, "reused": 0},
            "chapters": [chapter_ref],
            "errors": [],
            "events": [{"seq": 1, "created": now, "event": "accepted", "data": {"engine": LOCAL_ENGINE}}],
            "_idempotency_key": key,
            "_chapter": chapter,
            "_entry": entry,
            "_process": None,
        }
        with self.lock:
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
            chapter = job["_chapter"]
            entry = job["_entry"]
            job["state"] = "running"
            job["updated"] = time.time()
        text = self._preview_text(chapter)
        if not text:
            self._fail(job_id, "章节没有可朗读的正文")
            return
        artifact_id = "local-artifact-" + uuid.uuid4().hex
        temporary = self.output / f".{artifact_id}.wav"
        audio = self.output / f"{artifact_id}.wav"
        try:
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
        title_duration = min(1500, max(500, duration_ms // 8))
        if chapter["title"].strip():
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
        body = self._cue_specs(chapter)
        total_chars = max(1, sum(len(item["spoken_text"]) for item in body))
        position = title_duration if body else 0
        for item in body:
            share = max(1, round((duration_ms - position) * len(item["spoken_text"]) / total_chars))
            end = min(duration_ms, position + share)
            cues.append(
                {
                    "kind": "body",
                    "sentence_index": item["sentence_index"],
                    "start_ms": position,
                    "end_ms": max(position + 1, end),
                    "start_utf16": item["start_utf16"],
                    "end_utf16": item["end_utf16"],
                    "original_text": item["original_text"],
                }
            )
            position = end
        if body and cues[-1]["end_ms"] < duration_ms:
            cues[-1]["end_ms"] = duration_ms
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
                "engine": LOCAL_ENGINE,
            },
            "export": job["request"].get("export") or {},
            "audio_file": audio.name,
            "audio_sha256": file_digest(audio),
            "duration_ms": duration_ms,
            "speed": (job["request"].get("export") or {}).get("speed", 1.0),
            "text": text,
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

    def action(self, identifier, operation):
        with self.lock:
            job = self.jobs.get(identifier)
            if not job:
                raise KeyError("本地试听任务不存在")
            if operation == "cancel" and job["state"] not in {"succeeded", "failed", "cancelled"}:
                job["state"] = "cancelling"
                job["updated"] = time.time()
                return identifier
            if operation == "pause":
                raise ValueError("离线试听不支持暂停，请直接取消后重新试听")
            if operation == "resume":
                raise ValueError("离线试听不支持继续")
            raise ValueError("本地试听任务不支持此操作")

