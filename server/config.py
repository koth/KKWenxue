from __future__ import annotations

from dataclasses import dataclass, field
import os
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[1]
MODEL = "Zyphra/ZONOS3-Mini"
REVISION = "2921b8821772b0bd10a04456863d21abf9d2f283"
ENGINE = "zonos3-mini-ggml-cuda"
OMNIVOICE_ENGINE = "omnivoice-0.2.1-cuda"
OMNIVOICE_MODEL = "k2-fsa/OmniVoice"
OMNIVOICE_REVISION = "omnivoice-resident-batch-v3"
NORMALIZATION = "reader-canonical+OpenCC-t2s-v1"
SEGMENTATION = "reader-sentence-bounded160-v1"


@dataclass
class Settings:
    state: Path = field(
        default_factory=lambda: Path(
            os.environ.get("SHANYE_STATE", "~/.local/share/shanye-tts")
        ).expanduser()
    )
    audio: Path = field(
        default_factory=lambda: Path(
            os.environ.get("SHANYE_AUDIO", "~/.local/share/shanye-tts/audio")
        ).expanduser()
    )
    cosyvoice_repo: Path = field(
        default_factory=lambda: Path(
            os.environ.get("SHANYE_COSYVOICE_REPO", "~/workspace/CosyVoice")
        ).expanduser()
    )
    cosyvoice_model_path: Path = field(
        default_factory=lambda: Path(
            os.environ.get(
                "SHANYE_COSYVOICE_MODEL_PATH",
                "~/workspace/CosyVoice/pretrained_models/Fun-CosyVoice3-0.5B",
            )
        ).expanduser()
    )
    min_free_bytes: int = 5 * 2**30
    lease_seconds: int = 30
    batch_size: int = 4
    bundle_ttl: int = 86400
    tts_engine: str = field(default_factory=lambda: os.environ.get("SHANYE_TTS_ENGINE", ENGINE))
    zonos_root: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_ZONOS_ROOT', '~/workspace/zonos3-mini')).expanduser())
    zonos_port: int = field(default_factory=lambda: int(os.environ.get('SHANYE_ZONOS_PORT', '17868')))
    zonos_timeout: int = field(default_factory=lambda: int(os.environ.get('SHANYE_ZONOS_TIMEOUT', '180')))
    speech_verify: bool = field(default_factory=lambda: os.environ.get('SHANYE_SPEECH_VERIFY', '1') == '1')
    speech_verify_python: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_SPEECH_VERIFY_PYTHON', '~/workspace/shanye-tts-service/.qa-venv/bin/python')).expanduser())
    speech_verify_model: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_SPEECH_VERIFY_MODEL', '~/workspace/sensevoice-int8-20240717')).expanduser())
    speech_verify_threads: int = 2
    speech_verify_timeout: int = 60
    omnivoice_python: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_OMNIVOICE_PYTHON', '~/workspace/shanye-tts-service/.omnivoice-venv/bin/python')).expanduser())
    omnivoice_model_path: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_OMNIVOICE_MODEL_PATH', '~/workspace/omnivoice-model')).expanduser())
    omnivoice_device: str = field(default_factory=lambda: os.environ.get(
        'SHANYE_OMNIVOICE_DEVICE', 'cuda:0'))
    omnivoice_audio_tokenizer_device: str = field(default_factory=lambda: os.environ.get(
        'SHANYE_OMNIVOICE_AUDIO_TOKENIZER_DEVICE', 'cpu'))
    omnivoice_steps: int = field(default_factory=lambda: int(os.environ.get(
        'SHANYE_OMNIVOICE_STEPS', '16')))
    omnivoice_batch_size: int = field(default_factory=lambda: int(os.environ.get(
        'SHANYE_OMNIVOICE_BATCH_SIZE', '1')))
    omnivoice_flashinfer: bool = field(default_factory=lambda: os.environ.get(
        'SHANYE_OMNIVOICE_FLASHINFER', '1') == '1')
    omnivoice_cuda_graph: bool = field(default_factory=lambda: os.environ.get(
        'SHANYE_OMNIVOICE_CUDA_GRAPH', '0') == '1')
    omnivoice_cuda_graph_buckets: tuple[float, ...] = field(default_factory=lambda: tuple(
        float(value.strip()) for value in os.environ.get(
            'SHANYE_OMNIVOICE_CUDA_GRAPH_BUCKETS', '16').split(',') if value.strip()
    ))
    omnivoice_timeout: int = field(default_factory=lambda: int(os.environ.get(
        'SHANYE_OMNIVOICE_TIMEOUT', '900')))

    @property
    def zonos_binary(self):
        return self.zonos_root / 'bin/zonos3-server'

    @property
    def zonos_model_path(self):
        return self.zonos_root / 'models'

    @property
    def zonos_voice_path(self):
        return self.audio / 'zonos3-voices'

    @property
    def zonos_ready(self):
        return (self.zonos_binary.is_file() and os.access(self.zonos_binary, os.X_OK)
                and all((self.zonos_model_path / name).is_file() for name in
                        ('backbone-ptq.gguf', 'zac-keep2.gguf'))
                and (self.zonos_root / 'zh-heads.json').is_file())

    @property
    def omnivoice_python_ready(self):
        return self.omnivoice_python.is_file() or shutil.which(str(self.omnivoice_python)) is not None

    @property
    def omnivoice_ready(self):
        return (self.omnivoice_python_ready and self.omnivoice_model_path.is_dir()
                and (self.omnivoice_model_path / 'config.json').is_file()
                and (self.omnivoice_model_path / 'model.safetensors').is_file()
                and (self.omnivoice_model_path / 'audio_tokenizer' / 'model.safetensors').is_file())

    @property
    def active_engine(self):
        if self.tts_engine not in (ENGINE, OMNIVOICE_ENGINE):
            raise ValueError(f'不支持的 SHANYE_TTS_ENGINE: {self.tts_engine}')
        return self.tts_engine
    cosyvoice_low_memory: bool = field(
        default_factory=lambda: os.environ.get("SHANYE_COSYVOICE_LOW_MEMORY", "0") == "1"
    )
    cosyvoice_decoder_only: bool = field(
        default_factory=lambda: os.environ.get("SHANYE_COSYVOICE_DECODER_ONLY", "1") == "1"
    )
    cosyvoice_cuda_graph: bool = field(
        default_factory=lambda: os.environ.get("SHANYE_COSYVOICE_CUDA_GRAPH", "0") == "1"
    )
    audio8_binary: Path = field(default_factory=lambda: Path(os.environ.get(
        "SHANYE_AUDIO8_BINARY", "~/workspace/audio8-cpp/build/audio8-tts")).expanduser())
    audio8_model_path: Path = field(default_factory=lambda: Path(os.environ.get(
        "SHANYE_AUDIO8_MODEL_PATH", "~/workspace/Audio8-TTS-Realistic-Air")).expanduser())
    audio8_codec_path: Path = field(default_factory=lambda: Path(os.environ.get(
        "SHANYE_AUDIO8_CODEC_PATH", "~/workspace/Audio8-TTS-Realistic-Air/codec-decoder-bf16.safetensors")).expanduser())
    audio8_python: str = field(default_factory=lambda: os.environ.get(
        "SHANYE_AUDIO8_PYTHON", "python3"))
    audio8_cuda_graph: bool = field(default_factory=lambda: os.environ.get(
        "SHANYE_AUDIO8_CUDA_GRAPH", "1") == "1")
    audio8_fused_kernels: bool = field(default_factory=lambda: os.environ.get(
        "SHANYE_AUDIO8_FUSED_KERNELS", "0") == "1")
    audio8_timeout: int = field(default_factory=lambda: int(os.environ.get(
        "SHANYE_AUDIO8_TIMEOUT", "600")))
    audio8_verify: bool = field(default_factory=lambda: os.environ.get('SHANYE_AUDIO8_VERIFY', '1') == '1')
    audio8_verify_python: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_AUDIO8_VERIFY_PYTHON', '~/workspace/shanye-tts-service/.qa-venv/bin/python')).expanduser())
    audio8_verify_model: Path = field(default_factory=lambda: Path(os.environ.get(
        'SHANYE_AUDIO8_VERIFY_MODEL', '~/workspace/sensevoice-int8-20240717')).expanduser())
    audio8_verify_threads: int = field(default_factory=lambda: int(os.environ.get('SHANYE_AUDIO8_VERIFY_THREADS', '2')))
    audio8_verify_timeout: int = field(default_factory=lambda: int(os.environ.get('SHANYE_AUDIO8_VERIFY_TIMEOUT', '60')))

    @property
    def audio8_inference_revision(self):
        return "fused-decode-v6" if self.audio8_fused_kernels else "expanded-kv-v3"

    @property
    def audio8_ready(self):
        return (self.audio8_binary.is_file()
                and os.access(self.audio8_binary, os.X_OK)
                and self.audio8_codec_path.is_file()
                and all((self.audio8_model_path / name).is_file() for name in
                        ("config.json", "tokenizer.json", "model.safetensors", "codec.pth",
                         "modeling_arktts_codec.py")))

    @property
    def db(self):
        return self.state / "service.sqlite"

    @property
    def token_file(self):
        return self.state / "api-token"

    @property
    def cosyvoice_ready(self):
        """Whether the complete CosyVoice3 zero-shot runtime is installed."""
        required = (
            "cosyvoice3.yaml",
            "llm.pt",
            "flow.pt",
            "hift.pt",
            "campplus.onnx",
            "speech_tokenizer_v3.onnx",
            "CosyVoice-BlankEN/config.json",
            "CosyVoice-BlankEN/model.safetensors",
        )
        return (
            self.cosyvoice_repo.is_dir()
            and (self.cosyvoice_repo / "cosyvoice/cli/cosyvoice.py").is_file()
            and all((self.cosyvoice_model_path / name).is_file() for name in required)
        )

    @property
    def clone_model_ready(self):
        """Compatibility name used by the existing health/UI payload."""
        return self.zonos_ready or self.omnivoice_ready

    def prepare(self):
        self.state.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.audio.mkdir(parents=True, exist_ok=True)
