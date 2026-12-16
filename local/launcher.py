from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from email.parser import BytesParser
from email.policy import default as email_policy
from urllib.parse import urlsplit, unquote
import webbrowser

from .library import LocalLibrary
from .local_synthesis import (
    FISH_S1_ENGINE, LOCAL_ENGINE, OMNIVOICE_ENGINE, VOXTREAM_ENGINE,
    LocalSynthesisEngine, LocalSynthesisUnavailable,
)
from .minimax_voice_design import DEFAULT_ENDPOINT, MiniMaxError, MiniMaxVoiceDesign
from .server_library import ServerLibrary
from .voice_clone import LocalVoiceEncoder
from server.voices import DEFAULT_PRESET_ID, DEFAULT_VOICE_NAME, QINGNIAN_PRESET_ID, QINGNIAN_VOICE_NAME
from tts.common import digest, exclusive_file_lock, has_spoken_content

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_DOWNLOADS = ROOT / ".workbench/server-library.sqlite"
DEFAULT_TTS_HOST = "nvidia@192.168.3.177"
DEFAULT_REMOTE_STATE = "/home/nvidia/.local/share/shanye-tts"
LOCAL_NARRATOR_INSTRUCTION = (
    "You are a helpful assistant. 用标准普通话，以平静自然的语气讲述故事，语速适中。<|endofprompt|>"
)


class LocalVoiceCatalog:
    """Expose the checked-in sounds directory as selectable workbench voices."""

    AUDIO_SUFFIXES = {".aac", ".flac", ".m4a", ".mp3", ".wav"}
    CODE_ALIASES = {"林川": "LinChuan"}
    LIBRA_VOICES = (
        ("nina", "Nina", "女声 · 温暖"),
        ("sofia", "Sofia", "女声 · 轻柔"),
        ("aliya", "Aliya", "女声 · 浓郁"),
        ("maya", "Maya", "女声 · 亲切"),
        ("omar", "Omar", "男声 · 深沉"),
        ("jon", "Jon", "男声 · 清晰"),
        ("bob", "Bob", "男声 · 故事感"),
        ("sam", "Sam", "男声"),
    )

    def __init__(self, encoder, root=None, custom_root=None):
        self.encoder = encoder
        self.root = Path(root or ROOT / "sounds").expanduser().resolve()
        self.custom_root = Path(
            custom_root
            or os.environ.get("SHANYE_LOCAL_VOICES_DIR")
            or ROOT / ".workbench" / "local-voices"
        ).expanduser().resolve()
        self.entries = {}
        self.published = {}
        self.libra_available = False
        self.refresh()

    def set_libra_available(self, available):
        self.libra_available = bool(available)

    def _libra_entries(self):
        if not self.libra_available:
            return {}
        return {
            f"libra-{voice}": {
                "id": f"libra-{voice}",
                "name": f"Libra · {label}",
                "speaker": f"libra:{voice}",
                "instruct": "documentary",
                "audio": None,
                "codes": None,
                "text": None,
                "ready": True,
                "omnivoice_ready": False,
                "libra_ready": True,
                "libra_voice": voice,
                "ready_reason": description,
                "builtin": True,
            }
            for voice, label, description in self.LIBRA_VOICES
        }

    def refresh(self):
        self.entries = {}
        roots = []
        for root in (self.root, self.custom_root):
            root = root.expanduser().resolve()
            if root.is_dir() and root not in roots:
                roots.append(root)
        for root in roots:
            builtin = root == self.root.resolve()
            replacement = builtin and (root / "任公2.mp3").is_file()
            for audio in sorted(root.iterdir(), key=lambda path: path.name.lower()):
                if audio.suffix.lower() not in self.AUDIO_SUFFIXES:
                    continue
                if replacement and audio.stem == "利落说书人":
                    continue
                name = "利落说书人" if builtin and audio.name == "任公2.mp3" else audio.stem
                alias = self.CODE_ALIASES.get(audio.stem, audio.stem)
                code = root / f"{audio.stem}.codes.npy"
                if not code.is_file():
                    code = root / f"{alias}.codes.npy"
                text = root / f"{audio.stem}.txt"
                try:
                    transcript = text.read_text(encoding="utf-8-sig") if text.is_file() else ""
                except (OSError, UnicodeError):
                    transcript = ""
                try:
                    audio_stamp = f"{audio.stat().st_size}:{audio.stat().st_mtime_ns}"
                    code_stamp = (
                        f"{code.stat().st_size}:{code.stat().st_mtime_ns}"
                        if code.is_file()
                        else ""
                    )
                except OSError:
                    continue
                identifier = "local-" + digest(
                    f"{audio.resolve()}|{audio_stamp}|"
                    f"{code.resolve() if code.is_file() else ''}|{code_stamp}"
                )[:20]
                ready = False
                ready_reason = "缺少 .codes.npy 预编码文件"
                if code.is_file():
                    try:
                        self.encoder._validate_codes(code.read_bytes())
                    except (OSError, ValueError):
                        ready_reason = "预编码文件无效，请重新编码"
                    else:
                        ready = True
                        ready_reason = "本地预编码参考音色"
                self.entries[identifier] = {
                    "id": identifier,
                    "name": name,
                    "speaker": "local:" + identifier,
                    "audio": audio,
                    "codes": code if code.is_file() else None,
                    "text": text if text.is_file() else None,
                    "ready": ready,
                    "omnivoice_ready": bool(audio.is_file() and text.is_file()),
                    "transcript_available": has_spoken_content(transcript),
                    "ready_reason": ready_reason,
                    "builtin": builtin,
                }

    def _voice(self, entry):
        status = entry["ready_reason"]
        engines = []
        if entry.get("ready") and entry.get("codes"):
            engines.append("zonos3")
        if entry.get("omnivoice_ready"):
            engines.append("omnivoice")
        if entry.get("transcript_available"):
            engines.append(FISH_S1_ENGINE)
        if entry.get("audio"):
            engines.append(VOXTREAM_ENGINE)
        if entry.get("libra_ready"):
            engines.append("libra")
        return {
            "id": entry["id"],
            "preset_id": entry["id"],
            "speaker": entry["speaker"],
            "label": entry["name"],
            "description": status,
            "native_language": "中文",
            "local": True,
            "ready": entry["ready"],
            "omnivoice_ready": entry["omnivoice_ready"],
            "engines": engines,
            "audio_filename": entry["audio"].name if entry.get("audio") else "",
            "transcript_available": bool(entry.get("transcript_available")),
            "libra_voice": entry.get("libra_voice", ""),
        }

    def _preset(self, entry):
        voice = self._voice(entry)
        return {
            "id": entry["id"],
            "name": entry["name"],
            "speaker": entry["speaker"],
            "instruct": entry.get("instruct", LOCAL_NARRATOR_INSTRUCTION),
            "export": {
                "speed": 1.0,
                "pause_ms": 180,
                "format": "m4a",
                "normalize_loudness": False,
            },
            "builtin": entry.get("builtin", True),
            "confirmed": 1,
            "voice": voice,
            "local": True,
            "ready": entry["ready"],
            "omnivoice_ready": entry["omnivoice_ready"],
            "libra_ready": entry.get("libra_ready", False),
        }

    @staticmethod
    def _safe_name(value):
        value = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", str(value or ""))
        return value.strip(" ._")[:80] or "新参考音色"

    def install_preencoded(self, payload):
        """Persist an encoded reference locally so it can be used offline."""
        try:
            import base64

            audio = base64.b64decode(payload["audio_base64"], validate=True)
            codes = base64.b64decode(payload["codes_base64"], validate=True)
            name = self._safe_name(payload.get("name"))
            transcript = str(payload.get("ref_text") or "").strip()
        except (KeyError, TypeError, ValueError) as exc:
            raise ValueError("本地音色编码结果无效") from exc
        if not audio or not codes or len(transcript) > 3000:
            raise ValueError("本地音色编码结果无效")
        self.encoder._validate_codes(codes)
        self.custom_root.mkdir(parents=True, exist_ok=True)
        with exclusive_file_lock(self.custom_root / ".voices.lock"):
            candidate = self.custom_root / f"{name}.wav"
            suffix = 2
            while candidate.exists():
                candidate = self.custom_root / f"{name}-{suffix}.wav"
                suffix += 1
            code_path = candidate.with_suffix(".codes.npy")
            text_path = candidate.with_suffix(".txt")
            for path, data in ((candidate, audio), (code_path, codes)):
                temporary = path.with_name(f".{path.name}.tmp")
                temporary.write_bytes(data)
                temporary.replace(path)
            temporary = text_path.with_name(f".{text_path.name}.tmp")
            temporary.write_text(transcript, encoding="utf-8")
            temporary.replace(text_path)
        self.refresh()
        entry = next(
            (
                item
                for item in self.entries.values()
                if item["audio"] == candidate
            ),
            None,
        )
        if entry is None:
            raise RuntimeError("本地音色保存后无法重新加载")
        return {
            "id": entry["id"],
            "speaker": entry["speaker"],
            "name": entry["name"],
            "message": f"已在本机保存音色「{entry['name']}」，无需服务器即可试听。",
        }

    def _remote(self, remote_library, path):
        if not remote_library.transport.online:
            return {}
        try:
            return remote_library.request(path)
        except (ConnectionError, OSError, ValueError):
            return {}

    @staticmethod
    def _merge(local, remote, name_key):
        names = {str(item.get(name_key, "")).strip() for item in local}
        return local + [
            item for item in remote
            if str(item.get(name_key, "")).strip() not in names
        ]

    def _reference_defaults(self):
        references = {entry["name"]: entry for entry in self.entries.values()
                      if entry["builtin"] and entry["omnivoice_ready"]}
        youth = references.get(QINGNIAN_VOICE_NAME)
        omni = references.get(DEFAULT_VOICE_NAME) or youth
        defaults = {}
        if omni:
            defaults[OMNIVOICE_ENGINE] = omni["id"]
        if youth:
            defaults[VOXTREAM_ENGINE] = youth["id"]
            if youth["transcript_available"]:
                defaults[FISH_S1_ENGINE] = youth["id"]
        return defaults

    def voices(self, remote_library):
        self.refresh()
        remote = self._remote(remote_library, "/api/v1/voices")
        local_entries = list(self.entries.values())
        if not remote_library.transport.online:
            local_entries.extend(self._libra_entries().values())
        local = [self._voice(entry) for entry in local_entries]
        default = remote.get("default_preset_id")
        defaults = dict(remote.get("default_preset_ids") or {})
        # Keep the published 青年说书人 selectable without re-uploading it.
        preferred_ids = {default, *defaults.values(), QINGNIAN_PRESET_ID}
        published_defaults = [voice for voice in remote.get("voices", []) if voice["preset_id"] in preferred_ids]
        local = self._merge(published_defaults, local, "label")
        voices = self._merge(local, remote.get("voices", []), "label")
        if not default:
            default = next(
                (voice["preset_id"] for name in (DEFAULT_VOICE_NAME, "说书先生")
                 for voice in local if voice["label"] == name),
                local[0]["preset_id"] if local else "",
            )
        if not remote_library.transport.online:
            defaults[LOCAL_ENGINE] = default
            defaults.update(self._reference_defaults())
        return {
            **remote,
            "default_preset_ids": defaults,
            "engine": remote.get("engine", "local-catalog"),
            "voices": voices,
            "default_preset_id": default,
            "voice_cloning": True,
            "reference_upload": bool(self.encoder.ready),
            "reference_text_required": False,
            "preencoded_upload": bool(remote.get("preencoded_upload", True)),
        }

    def presets(self, remote_library):
        self.refresh()
        remote = self._remote(remote_library, "/api/v1/presets")
        local_entries = list(self.entries.values())
        if not remote_library.transport.online:
            local_entries.extend(self._libra_entries().values())
        local = [self._preset(entry) for entry in local_entries]
        published = remote.get("items", [])
        preferred = [item for item in published if item["id"] in {DEFAULT_PRESET_ID, QINGNIAN_PRESET_ID}]
        local = self._merge(preferred, local, "name")
        return {"items": self._merge(local, published, "name")}

    def is_local(self, identifier):
        self.refresh()
        return self._key(identifier) is not None

    def _key(self, identifier):
        if identifier in self.entries:
            return identifier
        if isinstance(identifier, str) and identifier.startswith("local:"):
            identifier = identifier.removeprefix("local:")
            if identifier in self.entries:
                return identifier
        return None

    def entry(self, identifier, *, engine=None):
        """Return a local voice entry for offline synthesis without publishing it."""
        self.refresh()
        if not identifier and engine in ("omnivoice", OMNIVOICE_ENGINE):
            identifier = self._reference_defaults().get(OMNIVOICE_ENGINE)
        key = self._key(identifier)
        return self.entries.get(key) or self._libra_entries().get(identifier)

    def publish(self, identifier, remote_library):
        self.refresh()
        key = self._key(identifier)
        entry = self.entries.get(key)
        if entry is None:
            return None
        if key in self.published:
            return self.published[key]
        if not remote_library.transport.online:
            raise ConnectionError("远端合成服务器暂时不可用，无法发布本地音色")
        if not entry["ready"]:
            raise ValueError(f"本地音色「{entry['name']}」{entry['ready_reason']}")
        transcript = entry["text"].read_text(encoding="utf-8") if entry["text"] else ""
        payload = self.encoder.prepare_preencoded(
            entry["audio"],
            entry["codes"],
            transcript,
            entry["name"],
        )
        result = remote_library.request("/api/v1/voice-clones/preencoded", payload)
        self.published[key] = result
        return result

    def remote_preset_id(self, identifier, remote_library):
        result = self.publish(identifier, remote_library)
        if not result or not result.get("id"):
            raise ValueError("本地音色发布失败，服务器没有返回预设")
        return result["id"]

    def remote_speaker(self, identifier, remote_library):
        result = self.publish(identifier, remote_library)
        if not result or not result.get("speaker"):
            raise ValueError("本地音色发布失败，服务器没有返回声线")
        return result["speaker"]


class Transport:
    def __init__(
        self, host, port, remote_port, remote_state, token_file=None, direct=False, offline=False
    ):
        self.host, self.port, self.remote_port = host, port, remote_port
        self.remote_state, self.direct = remote_state, direct
        self.offline = offline
        self.token_file = token_file
        self.process = None
        self.thread = None
        self.last_error = None
        self.token = None
        self.online = False
        self.stop = threading.Event()
        self.ssh = [
            "ssh",
            "-o",
            "BatchMode=yes",
            "-o",
            "ConnectTimeout=8",
            "-o",
            "ServerAliveInterval=30",
            "-o",
            "ServerAliveCountMax=3",
        ]
        if os.name == "nt":
            # Windows OpenSSH can leave a stale control file behind.  Reusing
            # that file is what produces "getsockname failed: Not a socket".
            # A workbench session is short-lived, so a normal SSH connection
            # is safer than multiplexing here.
            self.ssh += [
                "-o",
                "ControlMaster=no",
                "-o",
                "ControlPath=none",
                "-o",
                "ControlPersist=no",
            ]
        else:
            cm = Path.home() / ".ssh/cm"
            cm.mkdir(mode=0o700, parents=True, exist_ok=True)
            self.ssh += [
                "-o",
                "ControlMaster=auto",
                "-o",
                f"ControlPath={cm}/%r@%h:%p",
                "-o",
                "ControlPersist=8h",
            ]

    @staticmethod
    def _ssh_error(detail, action="连接服务器"):
        message = str(detail or "").lower()
        if "getsockname failed" in message or "not a socket" in message:
            return (
                f"{action}失败：Windows SSH 连接复用状态异常，已关闭连接复用；"
                "请关闭其他工作台窗口后重试"
            )
        if "permission denied" in message:
            return f"{action}失败：SSH 认证被拒绝，请检查密钥、用户名和服务器权限"
        if "could not resolve hostname" in message or "name or service not known" in message:
            return f"{action}失败：无法解析 SSH 服务器地址"
        if "connection refused" in message:
            return f"{action}失败：服务器拒绝了 SSH 连接，请确认 SSH 服务和端口"
        if "connection reset" in message or "kex_exchange_identification" in message:
            return f"{action}失败：服务器主动重置了 SSH 连接，请检查服务器 SSH 服务或连接数限制"
        if "timed out" in message or "timeout" in message:
            return f"{action}超时：请确认电脑能访问服务器的 SSH 端口"
        if "no route to host" in message or "network is unreachable" in message:
            return f"{action}失败：当前网络无法到达服务器"
        return f"{action}失败：请检查 SSH 地址、密钥和服务器状态"

    def _take_process_failure(self, action="建立 SSH 隧道"):
        process = self.process
        if process is None or process.poll() is None:
            return None
        detail = ""
        if process.stderr is not None:
            try:
                detail = process.stderr.read()
            finally:
                process.stderr.close()
        self.process = None
        return RuntimeError(self._ssh_error(detail, action))

    def credential(self):
        if self.token_file:
            try:
                token = self.token_file.read_text().strip()
            except OSError as exc:
                raise RuntimeError(f"无法读取服务凭据文件：{self.token_file}") from exc
        elif not self.direct:
            path = self.remote_state.rstrip("/") + "/api-token"
            try:
                result = subprocess.run(
                    self.ssh + [self.host, "cat " + shlex.quote(path)],
                    check=True,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=15,
                )
            except FileNotFoundError as exc:
                raise RuntimeError("找不到 ssh 命令，请先安装或启用 Windows OpenSSH") from exc
            except subprocess.TimeoutExpired as exc:
                raise RuntimeError(self._ssh_error("timeout", "读取服务器凭据")) from exc
            except subprocess.CalledProcessError as exc:
                raise RuntimeError(
                    self._ssh_error(exc.stderr, "读取服务器凭据")
                ) from exc
            except OSError as exc:
                raise RuntimeError(self._ssh_error(exc, "读取服务器凭据")) from exc
            token = result.stdout.strip()
        else:
            raise RuntimeError("--direct requires --token-file")
        if not token or len(token) > 200:
            raise RuntimeError("服务器返回的服务凭据无效")
        self.token = token

    def listening(self):
        try:
            with socket.create_connection(("127.0.0.1", self.port), timeout=0.3):
                return True
        except OSError:
            return False

    def verify(self):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=2)
        try:
            connection.request(
                "GET", "/api/v1/health", headers={"X-Service-Token": self.token}
            )
            response = connection.getresponse()
            body = json.loads(response.read())
            return (
                response.status == 200
                and body.get("initialization") == "explicit-import-only"
            )
        except (OSError, ValueError, http.client.HTTPException):
            return False
        finally:
            connection.close()

    def start(self, *, background=True):
        if self.offline:
            self.online = False
            return False
        if self.direct:
            self.credential()
            self.online = True
            return True
        if not background:
            self._connect()
            return self.online
        # The catalogue and demo book are local features.  Start the UI
        # immediately; the optional remote synthesis connection is retried in
        # the background instead of delaying startup on an SSH timeout.
        self.online = False
        self.thread = threading.Thread(target=self.monitor, daemon=True)
        self.thread.start()
        return self.online

    def _connect(self):
        self.credential()
        if self.listening():
            if not self.verify():
                raise RuntimeError(
                    f"本地端口 {self.port} 已被未认证的服务占用"
                )
            self.borrowed = True
        else:
            self.borrowed = False
            self.open_tunnel()
            try:
                self.wait_ready()
            except Exception:
                self._close_process()
                raise
        self.online = True
        self.last_error = None

    def open_tunnel(self):
        if self.stop.is_set():
            return False
        if self.process and self.process.poll() is None:
            return True
        self._take_process_failure()
        try:
            self.process = subprocess.Popen(
                self.ssh
                + [
                    "-N",
                    "-T",
                    "-o",
                    "ExitOnForwardFailure=yes",
                    "-L",
                    f"127.0.0.1:{self.port}:127.0.0.1:{self.remote_port}",
                    self.host,
                ],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
        except FileNotFoundError as exc:
            raise RuntimeError("找不到 ssh 命令，请先安装或启用 Windows OpenSSH") from exc
        except OSError as exc:
            raise RuntimeError(self._ssh_error(exc, "建立 SSH 隧道")) from exc

        # Fail fast for bad SSH options, authentication failures, and an
        # occupied local forward port instead of leaving the UI half-started.
        try:
            status = self.process.wait(timeout=0.8)
        except subprocess.TimeoutExpired:
            return True
        if status == 0:
            # An existing OpenSSH master can take ownership of the forward.
            # _connect still checks the authenticated health endpoint.
            self._close_process()
            return True
        failure = self._take_process_failure()
        if failure:
            raise failure
        raise RuntimeError("SSH 隧道意外退出，请检查服务器状态")

    def wait_ready(self, timeout=12):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            failure = self._take_process_failure()
            if failure:
                raise failure
            if self.listening() and self.verify():
                self.last_error = None
                return
            time.sleep(0.2)
        failure = self._take_process_failure()
        if failure:
            raise failure
        raise RuntimeError(
            f"SSH 隧道已启动，但远端服务在 {timeout} 秒内没有响应 "
            f"(127.0.0.1:{self.port} → 127.0.0.1:{self.remote_port})"
        )

    def monitor(self):
        delay = 0
        while not self.stop.wait(delay):
            if not self.online:
                try:
                    self._connect()
                    delay = 1
                except RuntimeError as exc:
                    self.last_error = str(exc)
                    delay = min(delay * 2, 30)
                continue
            if self.process and self.process.poll() is not None:
                self.last_error = str(
                    self._take_process_failure() or "SSH 隧道已断开"
                )
                self.online = False
            if self.process and self.process.poll() is None:
                delay = 1
                continue
            if self.listening():
                # Never take over a forward that cannot be authenticated.
                if self.verify():
                    delay = 2
                else:
                    self.online = False
                    self.last_error = "远端服务健康检查失败"
                    delay = min(delay * 2, 30)
                continue
            try:
                self._connect()
            except RuntimeError as exc:
                self.online = False
                self.last_error = str(exc)
            delay = min(delay * 2, 30)

    def _close_process(self):
        process = self.process
        self.process = None
        if process and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=3)
        if process and process.stderr is not None:
            process.stderr.close()

    def close(self):
        self.stop.set()
        self.online = False
        self._close_process()


class LocalServer(ThreadingHTTPServer):
    daemon_threads = True
    # Windows may allow two HTTPServer instances to bind the same port when
    # SO_REUSEADDR is enabled.  That makes the browser randomly hit an older
    # workbench process (and, in turn, play an old/broken preview artifact).
    # A workbench port must have exactly one owner.
    allow_reuse_address = False


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        pass  # Do not put credentials or media query strings into logs.

    def reply(self, status, body, content_type="application/json", headers=None):
        payload = (
            body
            if isinstance(body, bytes)
            else json.dumps(body, ensure_ascii=False).encode()
        )
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(payload)

    def preview_audio(self, path):
        with path.open("rb") as audio:
            size = os.fstat(audio.fileno()).st_size
            headers = {"Accept-Ranges": "bytes"}
            # Browsers request a single range when jumping to a later cue.
            match = re.fullmatch(r"bytes=([0-9]{0,19})-([0-9]{0,19})", self.headers.get("Range", ""))
            if not match or not any(match.groups()):
                return self.reply(200, audio.read(), "audio/wav", headers)
            first, last = match.groups()
            start = int(first) if first else max(0, size - int(last))
            end = min(size - 1, int(last)) if first and last else size - 1
            if end < start:
                return self.reply(416, b"", "audio/wav", {**headers, "Content-Range": f"bytes */{size}"})
            headers["Content-Range"] = f"bytes {start}-{end}/{size}"
            audio.seek(start)
            return self.reply(206, audio.read(end - start + 1), "audio/wav", headers)

    def handle_request(self):
        port = self.server.server_address[1]
        host = self.headers.get("Host", "")
        if host not in {f"127.0.0.1:{port}", f"localhost:{port}"}:
            return self.reply(403, {"error": {"message": "Invalid local Host"}})
        origin = self.headers.get("Origin")
        if origin and origin != "http://" + host:
            return self.reply(403, {"error": {"message": "Invalid Origin"}})
        write = self.command == "POST"
        if write and (
            origin != "http://" + host
            or not secrets.compare_digest(
                self.headers.get("X-Local-Session", ""), self.server.session
            )
            or self.headers.get("Content-Type", "").split(";")[0]
            not in {"application/json", "multipart/form-data"}
        ):
            return self.reply(403, {"error": {"message": "Invalid local session"}})
        path = urlsplit(self.path).path
        if path == "/session" and self.command == "GET":
            return self.reply(
                200,
                {"session": self.server.session, "server": self.server.transport.host},
            )
        if path == "/api/v1/presets" and self.command == "GET":
            return self.reply(200, self.server.voice_catalog.presets(self.server.remote_library))
        if path == "/api/v1/health" and self.command == "GET" and not self.server.transport.online:
            return self.reply(200, self.server.offline_health())
        if path == "/api/v1/jobs" and self.command == "GET" and not self.server.transport.online:
            return self.reply(200, {"items": self.server.local_synthesis.list_jobs(), "total": len(self.server.local_synthesis.list_jobs())})
        if path == "/api/v1/jobs/estimate" and self.command == "POST" and not self.server.transport.online:
            return self.reply(200, self.server.offline_estimate(self.read_json()))
        if path == "/api/v1/local-preview-passages" and write:
            try:
                choices = self.server.local_synthesis.preview_choices(
                    self.read_json(), self.server.library, self.server.voice_catalog)
                return self.reply(200, choices)
            except (KeyError, TypeError, ValueError) as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        if path == "/api/v1/previews" and self.command == "POST":
            try:
                payload = self.read_json()
                local_only = payload.pop("local_only", False) is True
                if self.server.transport.online and not local_only:
                    return self.proxy_payload("/api/v1/previews", payload)
                identifier = self.server.local_synthesis.submit_preview(
                    payload,
                    self.headers.get("Idempotency-Key", ""),
                    self.server.library,
                    self.server.voice_catalog,
                )
                return self.reply(202, {"id": identifier})
            except LocalSynthesisUnavailable as exc:
                return self.reply(503, {"error": {"message": str(exc)}})
            except ConnectionError as exc:
                return self.reply(502, {"error": {"message": str(exc)}})
            except (KeyError, ValueError, RuntimeError) as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        if path.startswith("/api/v1/jobs/") and self.command == "GET":
            identifier = unquote(path.rsplit("/", 1)[-1])
            if identifier.startswith("local-"):
                try:
                    return self.reply(200, self.server.local_synthesis.job(identifier))
                except KeyError as exc:
                    return self.reply(404, {"error": {"message": str(exc)}})
        if path.startswith("/api/v1/jobs/") and path.endswith("/actions") and self.command == "POST":
            identifier = unquote(path.split("/")[4])
            if identifier.startswith("local-"):
                try:
                    payload = self.read_json()
                    return self.reply(200, {"id": self.server.local_synthesis.action(
                        identifier, payload.get("action", ""), speaking_rate_sps=payload.get("speaking_rate_sps")
                    )})
                except (KeyError, ValueError) as exc:
                    return self.reply(409, {"error": {"message": str(exc)}})
        if path.startswith("/api/v1/artifacts/") and self.command == "GET":
            parts = path.split("/")
            identifier = unquote(parts[4]) if len(parts) > 4 else ""
            if identifier.startswith("local-artifact-"):
                try:
                    artifact = self.server.local_synthesis.artifact(identifier)
                    if path.endswith("/manifest"):
                        return self.reply(200, Path(artifact["manifest_path"]).read_bytes())
                    if path.endswith("/audio"):
                        return self.preview_audio(Path(artifact["audio_path"]))
                except KeyError:
                    return self.reply(404, {"error": {"message": "本地试听产物不存在"}})
        if path == "/api/v1/server-library/books" and self.command == "GET":
            try:
                return self.reply(200,self.server.remote_library.books())
            except Exception as exc:
                return self.reply(502,{"error":{"message":str(exc)}})
        if path == '/api/v1/voices' and self.command=='GET':
            try:
                return self.reply(200, self.server.voice_catalog.voices(self.server.remote_library))
            except Exception as exc:
                return self.reply(502,{'error':{'message':str(exc)}})
        if path == "/api/v1/minimax/voice-design" and write:
            try:
                payload = self.read_json()
                result = MiniMaxVoiceDesign(payload.get("endpoint") or DEFAULT_ENDPOINT).design(
                    payload.get("api_key", ""),
                    payload.get("prompt", ""),
                    payload.get("preview_text", ""),
                    payload.get("voice_id", ""),
                )
                return self.reply(200, {
                    "voice_id": result.voice_id,
                    "audio_base64": result.audio_base64,
                    "mime_type": "audio/mpeg",
                })
            except MiniMaxError as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        if path == "/api/v1/minimax/t2a" and write:
            try:
                payload = self.read_json()
                result = MiniMaxVoiceDesign(payload.get("endpoint") or DEFAULT_ENDPOINT).synthesize(
                    payload.get("api_key", ""),
                    payload.get("voice_id", ""),
                    payload.get("text", ""),
                    payload.get("model", "speech-2.8-hd"),
                    payload.get("speed", 1.0),
                    payload.get("pitch", 0),
                    payload.get("volume", 1.0),
                )
                return self.reply(200, {
                    "voice_id": result.voice_id,
                    "audio_base64": result.audio_base64,
                    "mime_type": "audio/mpeg",
                })
            except MiniMaxError as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        if path == '/api/v1/voice-clones' and write:
            try:
                length=int(self.headers.get('Content-Length','0'))
                if not 0<length<=20*1024*1024:
                    raise ValueError('参考音频须小于 20 MB')
                raw=self.rfile.read(length)
                message=BytesParser(policy=email_policy).parsebytes(('Content-Type: '+self.headers['Content-Type']+'\r\nMIME-Version: 1.0\r\n\r\n').encode()+raw)
                fields={part.get_param('name',header='content-disposition'):part for part in message.iter_parts()}
                reference=fields.get('reference')
                if reference is None:
                    raise ValueError('请选择参考音频文件')
                transcript=fields['ref_text'].get_payload(decode=True).decode('utf-8') if 'ref_text' in fields else ''
                prepared=self.server.voice_encoder.prepare(reference.get_payload(decode=True),reference.get_filename() or '新音色.wav',transcript)
                if not self.server.transport.online:
                    return self.reply(201, self.server.voice_catalog.install_preencoded(prepared))
                return self.reply(201,self.server.remote_library.request('/api/v1/voice-clones/preencoded',prepared))
            except Exception as exc:
                return self.reply(422,{'error':{'message':str(exc)}})
        if path == "/api/v1/server-library/pull" and write:
            try:
                length=int(self.headers.get("Content-Length","0"))
                if not 0<length<=8192:
                    return self.reply(413,{"error":{"message":"拉取参数过大"}})
                payload=json.loads(self.rfile.read(length))
                identifier=payload.get("book_id")
                expression=payload.get("expression","")
                if not isinstance(identifier,str) or not identifier or not isinstance(expression,str):
                    raise ValueError("请选择服务器书籍并填写有效章号")
                return self.reply(200,self.server.remote_library.pull(self.server.library,identifier,expression))
            except ConnectionError as exc:
                return self.reply(502,{"error":{"message":str(exc)}})
            except Exception as exc:
                return self.reply(422,{"error":{"message":str(exc)}})
        if path == "/api/v1/books" and self.command == "GET":
            try:
                return self.reply(200, {"items": self.server.library.books()})
            except Exception as exc:
                return self.reply(503, {"error": {"message": str(exc)}})
        if (
            path.startswith("/api/v1/books/")
            and path.endswith("/chapters")
            and self.command == "GET"
        ):
            identifier = unquote(path.split("/")[4])
            query = urllib.parse.parse_qs(urlsplit(self.path).query)
            try:
                return self.reply(
                    200,
                    self.server.library.chapters(
                        identifier,
                        query.get("q", [""])[0],
                        int(query.get("offset", [0])[0]),
                        int(query.get("limit", [100])[0]),
                    ),
                )
            except Exception as exc:
                return self.reply(404, {"error": {"message": str(exc)}})
        if path.startswith("/api/v1/revisions/") and self.command == "GET":
            try:
                return self.reply(
                    200, self.server.library.revisions(unquote(path.rsplit("/", 1)[-1]))
                )
            except KeyError:
                pass  # Historical server artifacts may reference older revisions.
            except Exception as exc:
                return self.reply(404, {"error": {"message": str(exc)}})
        if path == "/api/v1/chapter-selections/resolve" and self.command == "POST":
            try:
                length = int(self.headers.get("Content-Length", "0"))
                payload = json.loads(self.rfile.read(length))
                result = self.server.library.resolve(
                    payload["book_id"],
                    payload.get("expression", ""),
                    payload.get("chapter_ids"),
                )
                for chapter in result["chapters"]:
                    chapter["artifacts"] = []
                return self.reply(200, result)
            except Exception as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        if path.startswith("/api/v1/") or path == "/openapi.json":
            return self.proxy(write)
        if write:
            return self.reply(404, {"error": {"message": "Not found"}})
        relative = unquote(path).lstrip("/") or "index.html"
        file = (self.server.dist / relative).resolve()
        if not file.is_relative_to(self.server.dist.resolve()):
            return self.reply(403, {"error": {"message": "Invalid path"}})
        if not file.is_file():
            return self.reply(404, {"error": {"message": "Build web/ first"}})
        import mimetypes

        return self.reply(
            200,
            file.read_bytes(),
            mimetypes.guess_type(file.name)[0] or "application/octet-stream",
        )

    def proxy(self, write):
        try:
            if not self.server.transport.online or not self.server.transport.token:
                return self.reply(
                    503,
                    {
                        "error": {
                            "message": "远端合成服务器暂时不可用，本地书库仍可正常使用"
                        }
                    },
                )
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > 64 * 1024 * 1024:
                return self.reply(413, {"error": {"message": "Request too large"}})
            body = self.rfile.read(length) if write else None
            content_type = self.headers.get("Content-Type", "")
            if (
                write
                and content_type.startswith("application/json")
                and urlsplit(self.path).path
                in {"/api/v1/jobs", "/api/v1/previews", "/api/v1/jobs/estimate"}
            ):
                payload = json.loads(body or b"{}")
                preset_id = payload.get("voice_preset_version_id")
                if (
                    isinstance(preset_id, str)
                    and self.server.voice_catalog.is_local(preset_id)
                ):
                    payload["voice_preset_version_id"] = (
                        self.server.voice_catalog.remote_preset_id(
                            preset_id, self.server.remote_library
                        )
                    )
                if payload.get("book_id") and payload.get("chapter_ids"):
                    # Requests for a local book carry only the selected chapters.
                    # Keep ordinary remote-book requests compatible with the
                    # direct API used by tests and existing clients.
                    try:
                        payload["inline_chapters"] = self.server.library.payload(
                            payload["book_id"], payload["chapter_ids"]
                        )
                    except KeyError:
                        pass
                    except ValueError as exc:
                        return self.reply(422, {"error": {"message": str(exc)}})
                    else:
                        body = json.dumps(payload, ensure_ascii=False).encode()
            if (
                write
                and content_type.startswith("application/json")
                and urlsplit(self.path).path == "/api/v1/presets"
            ):
                payload = json.loads(body or b"{}")
                speaker = payload.get("speaker")
                if (
                    isinstance(speaker, str)
                    and self.server.voice_catalog.is_local(speaker)
                ):
                    payload["speaker"] = self.server.voice_catalog.remote_speaker(
                        speaker, self.server.remote_library
                    )
                    body = json.dumps(payload, ensure_ascii=False).encode()
            connection = http.client.HTTPConnection(
                "127.0.0.1", self.server.transport.port, timeout=30
            )
            headers = {
                k: v
                for k, v in self.headers.items()
                if k.lower()
                in {
                    "range",
                    "if-range",
                    "if-none-match",
                    "content-type",
                    "idempotency-key",
                }
            }
            headers["X-Service-Token"] = self.server.transport.token
            connection.request(self.command, self.path, body=body, headers=headers)
            response = connection.getresponse()
        except FileNotFoundError as exc:
            return self.reply(503, {"error": {"message": str(exc)}})
        except (OSError, ValueError, http.client.HTTPException):
            return self.reply(
                502,
                {
                    "error": {
                        "message": "服务器暂时无法连接，正在重连；已提交任务继续运行"
                    }
                },
            )
        try:
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() in {
                    "content-type",
                    "content-length",
                    "content-range",
                    "accept-ranges",
                    "etag",
                    "last-modified",
                    "content-disposition",
                    "cache-control",
                }:
                    self.send_header(key, value)
            self.send_header("Connection", "close")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            while chunk := response.read(65536):
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            connection.close()
            self.close_connection = True

    def proxy_payload(self, path, payload):
        """Proxy an already-decoded JSON request without reading the body again."""
        preset_id = payload.get("voice_preset_version_id")
        if isinstance(preset_id, str) and self.server.voice_catalog.is_local(preset_id):
            payload["voice_preset_version_id"] = (
                self.server.voice_catalog.remote_preset_id(
                    preset_id, self.server.remote_library
                )
            )
        if payload.get("book_id") and payload.get("chapter_ids"):
            try:
                payload["inline_chapters"] = self.server.library.payload(
                    payload["book_id"], payload["chapter_ids"]
                )
            except KeyError:
                pass
            except ValueError as exc:
                return self.reply(422, {"error": {"message": str(exc)}})
        body = json.dumps(payload, ensure_ascii=False).encode()
        connection = http.client.HTTPConnection(
            "127.0.0.1", self.server.transport.port, timeout=30
        )
        try:
            headers = {
                "Content-Type": "application/json",
                "X-Service-Token": self.server.transport.token,
            }
            if self.headers.get("Idempotency-Key"):
                headers["Idempotency-Key"] = self.headers["Idempotency-Key"]
            connection.request("POST", path, body=body, headers=headers)
            response = connection.getresponse()
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() in {
                    "content-type",
                    "content-length",
                    "content-range",
                    "accept-ranges",
                    "etag",
                    "last-modified",
                    "content-disposition",
                    "cache-control",
                }:
                    self.send_header(key, value)
            self.send_header("Connection", "close")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            while chunk := response.read(65536):
                self.wfile.write(chunk)
            self.close_connection = True
            return None
        except (OSError, http.client.HTTPException):
            return self.reply(
                502,
                {"error": {"message": "服务器暂时无法连接，正在重连；已提交任务继续运行"}},
            )
        finally:
            connection.close()

    def read_json(self):
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0 or length > 2 * 1024 * 1024:
            raise ValueError("请求参数无效或过大")
        try:
            return json.loads(self.rfile.read(length))
        except (json.JSONDecodeError, UnicodeDecodeError) as exc:
            raise ValueError("请求参数不是有效 JSON") from exc

    def do_GET(self):
        self.handle_request()

    def do_POST(self):
        self.handle_request()


def make_server(transport, port=17861, dist=ROOT / "web/dist", library_path=None, downloads_path=DEFAULT_DOWNLOADS):
    if library_path is not None and not Path(library_path).is_file():
        raise ValueError("--library 指定的阅读器 SQLite 不存在")
    if library_path is not None and Path(library_path).expanduser().resolve()==Path(downloads_path).expanduser().resolve():
        raise ValueError("下载书库需要使用独立 SQLite 文件，不能覆盖阅读器数据库")
    if library_path is None:
        LocalLibrary.seed_demo_if_empty(downloads_path)
        downloads = Path(downloads_path).expanduser().resolve()
    else:
        downloads = LocalLibrary.initialize_downloads(downloads_path)
    server = LocalServer(("127.0.0.1", port), Handler)
    server.transport, server.dist, server.session = (
        transport,
        dist,
        secrets.token_urlsafe(32),
    )
    server.library = LocalLibrary(Path(library_path) if library_path else downloads,downloads=downloads)
    server.remote_library = ServerLibrary(transport)
    server.voice_encoder = LocalVoiceEncoder()
    server.voice_catalog = LocalVoiceCatalog(server.voice_encoder)
    server.local_synthesis = LocalSynthesisEngine()
    server.voice_catalog.set_libra_available(server.local_synthesis.libra_ready)

    def offline_health():
        disk = shutil.disk_usage(ROOT)
        return {
            "api": "ready",
            "initialization": "explicit-import-only",
            "remote_online": bool(transport.online),
            "workers": {"local": {"alive": True, "engine": server.local_synthesis.status["engine"]}},
            "disks": [
                {"kind": "data", "free_bytes": disk.free, "total_bytes": disk.total},
            ],
            "min_free_bytes": 256 * 1024 * 1024,
            "can_accept_work": server.local_synthesis.ready,
            "book_count": len(server.library.books()),
            "models": {
                "voice_clone_ready": server.local_synthesis.ready,
                "local_tts": server.local_synthesis.status,
            },
        }

    def offline_estimate(payload):
        try:
            chapters = server.library.payload(payload["book_id"], payload["chapter_ids"])
            total = sum(
                1
                for chapter in chapters
                for segment in chapter["segments"]
                if segment["sentence_index"] >= 0 and has_spoken_content(segment["spoken_text"])
            )
        except (KeyError, ValueError):
            total = 0
        return {
            "segments": total,
            "reused": 0,
            "missing": min(total, 1),
            "skipped": max(0, total - 1),
            "characters": 0,
            "estimated_seconds": None,
            "estimate_source": "offline-preview-only",
            "guaranteed": False,
        }

    server.offline_health = offline_health
    server.offline_estimate = offline_estimate
    return server


def main():
    parser = argparse.ArgumentParser(description="山页本地语音工作台")
    parser.add_argument("--host", default=DEFAULT_TTS_HOST)
    parser.add_argument("--port", type=int, default=17861)
    parser.add_argument("--tunnel-port", type=int, default=17860)
    parser.add_argument("--remote-port", type=int, default=17860)
    parser.add_argument("--remote-state", default=DEFAULT_REMOTE_STATE)
    parser.add_argument("--token-file", type=Path)
    parser.add_argument(
        "--direct", action="store_true", help="Connect a local API for development"
    )
    parser.add_argument(
        "--offline", action="store_true", help="只启动本地书库和离线试听，不连接或重试服务器"
    )
    parser.add_argument("--open", action="store_true")
    parser.add_argument("--library", type=Path, help="可选的只读阅读器 SQLite；不指定时使用本地拉取书库")
    parser.add_argument("--downloads",type=Path,default=DEFAULT_DOWNLOADS,help="从服务器拉取的原文缓存数据库")
    args = parser.parse_args()
    transport = Transport(
        args.host,
        args.tunnel_port,
        args.remote_port,
        args.remote_state,
        args.token_file,
        args.direct,
        args.offline,
    )
    # Bind UI first; do not create a tunnel if the UI port is occupied.
    server = make_server(transport, args.port, library_path=args.library,downloads_path=args.downloads)
    try:
        connected = transport.start()
        url = f"http://127.0.0.1:{server.server_address[1]}"
        print(f"山页语音工作台：{url}", flush=True)
        if not connected:
            print(
                "已进入本地模式；"
                + ("不会连接服务器。" if args.offline else "服务器连接将在后台重试。")
                + "本地书库和预览仍可使用。",
                file=sys.stderr,
                flush=True,
            )
        if args.open:
            webbrowser.open(url)
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        return 0
    except RuntimeError as exc:
        print(f"工作台启动失败：{exc}", file=sys.stderr)
        return 1
    finally:
        server.server_close()
        server.local_synthesis.close()
        transport.close()


if __name__ == "__main__":
    raise SystemExit(main())
