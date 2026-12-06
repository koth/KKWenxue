"""Small stdlib-only MiniMax Voice Design/T2A adapter for the local workbench."""

from __future__ import annotations

import base64
import binascii
import json
from dataclasses import dataclass
from urllib.error import HTTPError, URLError
from urllib.parse import urlparse
from urllib.request import Request, urlopen


DEFAULT_ENDPOINT = "https://api.minimax.io"
ALLOWED_HOSTS = {"api.minimax.io", "api.minimaxi.com"}
MAX_PREVIEW_TEXT = 500
MAX_SYNTHESIS_TEXT = 10_000


class MiniMaxError(ValueError):
    """A user-facing MiniMax request error."""


@dataclass(frozen=True)
class MiniMaxAudio:
    voice_id: str
    audio_base64: str


class MiniMaxVoiceDesign:
    def __init__(self, endpoint: str = DEFAULT_ENDPOINT):
        self.endpoint = self._validate_endpoint(endpoint)

    @staticmethod
    def _validate_endpoint(endpoint: str) -> str:
        value = (endpoint or DEFAULT_ENDPOINT).strip().rstrip("/")
        parsed = urlparse(value)
        try:
            port = parsed.port
        except ValueError as exc:
            raise MiniMaxError("MiniMax 接口地址无效") from exc
        if (
            parsed.scheme != "https"
            or parsed.hostname not in ALLOWED_HOSTS
            or parsed.path
            or parsed.query
            or parsed.fragment
            or parsed.username
            or parsed.password
            or port not in (None, 443)
        ):
            raise MiniMaxError("MiniMax 接口地址必须是 https://api.minimax.io 或 https://api.minimaxi.com")
        return value

    @staticmethod
    def _decode_audio(value: object) -> str:
        if not isinstance(value, str) or not value:
            raise MiniMaxError("MiniMax 没有返回音频")
        try:
            raw = binascii.unhexlify(value.strip())
        except (binascii.Error, ValueError) as exc:
            raise MiniMaxError("MiniMax 返回的音频格式无效") from exc
        if not raw:
            raise MiniMaxError("MiniMax 返回了空音频")
        return base64.b64encode(raw).decode("ascii")

    def _post(self, path: str, api_key: str, payload: dict) -> dict:
        token = (api_key or "").strip()
        if not token:
            raise MiniMaxError("请先填写 MiniMax API Key")
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request = Request(
            self.endpoint + path,
            data=body,
            method="POST",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
                "Accept": "application/json",
            },
        )
        try:
            with urlopen(request, timeout=90) as response:
                raw = response.read(32 * 1024 * 1024 + 1)
        except HTTPError as exc:
            detail = exc.read(4096).decode("utf-8", "replace")
            raise MiniMaxError(f"MiniMax 请求失败（HTTP {exc.code}）{detail[:180]}") from exc
        except (URLError, TimeoutError, OSError) as exc:
            raise MiniMaxError(f"无法连接 MiniMax：{exc}") from exc
        if len(raw) > 32 * 1024 * 1024:
            raise MiniMaxError("MiniMax 返回内容过大")
        try:
            result = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise MiniMaxError("MiniMax 返回了无法解析的响应") from exc
        base_resp = result.get("base_resp") or {}
        if base_resp.get("status_code", 0) != 0:
            raise MiniMaxError(f"MiniMax：{base_resp.get('status_msg') or '请求失败'}")
        return result

    def design(self, api_key: str, prompt: str, preview_text: str, voice_id: str = "") -> MiniMaxAudio:
        if not isinstance(prompt, str) or not prompt.strip():
            raise MiniMaxError("请输入音色描述")
        if not isinstance(preview_text, str) or not preview_text.strip():
            raise MiniMaxError("请输入试听文本")
        if len(preview_text) > MAX_PREVIEW_TEXT:
            raise MiniMaxError("试听文本最多 500 个字符")
        payload = {"prompt": prompt.strip(), "preview_text": preview_text.strip()}
        if isinstance(voice_id, str) and voice_id.strip():
            payload["voice_id"] = voice_id.strip()
        result = self._post("/v1/voice_design", api_key, payload)
        generated_id = result.get("voice_id")
        if not isinstance(generated_id, str) or not generated_id:
            raise MiniMaxError("MiniMax 没有返回 voice_id")
        return MiniMaxAudio(generated_id, self._decode_audio(result.get("trial_audio")))

    def synthesize(
        self,
        api_key: str,
        voice_id: str,
        text: str,
        model: str = "speech-2.8-hd",
        speed: float = 1.0,
        pitch: int = 0,
        volume: float = 1.0,
    ) -> MiniMaxAudio:
        if not isinstance(voice_id, str) or not voice_id.strip():
            raise MiniMaxError("请先生成音色")
        if not isinstance(text, str) or not text.strip():
            raise MiniMaxError("请输入朗读文本")
        if len(text) > MAX_SYNTHESIS_TEXT:
            raise MiniMaxError("朗读文本最多 10000 个字符")
        if model not in {"speech-2.8-hd", "speech-2.8-turbo"}:
            raise MiniMaxError("请选择有效的 MiniMax Speech 模型")
        try:
            speed = float(speed)
            pitch = int(pitch)
            volume = float(volume)
        except (TypeError, ValueError) as exc:
            raise MiniMaxError("语速、音调或音量参数无效") from exc
        if not 0.5 <= speed <= 2.0:
            raise MiniMaxError("生成语速需在 0.5–2.0 倍之间")
        if not -12 <= pitch <= 12:
            raise MiniMaxError("生成音调需在 -12–12 之间")
        if not 0 <= volume <= 10:
            raise MiniMaxError("生成音量需在 0–10 之间")
        result = self._post(
            "/v1/t2a_v2",
            api_key,
            {
                "model": model,
                "text": text,
                "stream": False,
                "language_boost": "auto",
                "output_format": "hex",
                "voice_setting": {
                    "voice_id": voice_id.strip(),
                    "speed": speed,
                    "vol": volume,
                    "pitch": pitch,
                },
                "audio_setting": {
                    "sample_rate": 32_000,
                    "bitrate": 128_000,
                    "format": "mp3",
                    "channel": 1,
                },
            },
        )
        data = result.get("data") or {}
        return MiniMaxAudio(voice_id.strip(), self._decode_audio(data.get("audio")))
