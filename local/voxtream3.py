"""Mandarin VoXtream3 preview worker. Keep model imports out of the launcher."""

import argparse
from contextlib import closing, nullcontext
from functools import lru_cache
from itertools import repeat
import json
import math
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

from local.preview_passages import speech_units
from local.reference_audio import read_reference, reference_pace


ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / ".workbench" / "voxtream3"
PYTHON = RUNTIME / ".venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
ENCODER = RUNTIME / "redimnet2"
MODEL_ID = "herimor/voxtream3"
MIMI = "tokenizer-e351c8d8-checkpoint125.safetensors"
SPEAKER = "b3-vb2+vox2+cnc2_v0-lm.pt"
WEIGHTS = ("config.json", "phoneme_vocab.json", "model.safetensors")
NLTK_FILES = ("taggers/averaged_perceptron_tagger.zip", "corpora/cmudict.zip")
MODEL_FILES = (*WEIGHTS, MIMI, SPEAKER, *NLTK_FILES)
SAMPLE_RATE = 24000
DEFAULT_RATE = 4.0


def find_model():
    default = ROOT / ".workbench" / "models" / "voxtream3"
    return Path(os.environ.get("SHANYE_VOXTREAM3_MODEL_DIR") or default).expanduser().resolve()


def encoder_ready():
    return (ENCODER / "redimnet2" / "redimnet2.py").is_file()


def model_ready(path):
    try:
        return all((path / name).is_file() and (path / name).stat().st_size > 1024 for name in MODEL_FILES)
    except OSError:
        return False


@lru_cache(maxsize=64)
def _reference_rate(audio, stamp, transcript):
    # Only cache the scalar, keyed by the recording revision and transcript.
    samples = read_reference(audio, SAMPLE_RATE)
    return SAMPLE_RATE / reference_pace(samples, SAMPLE_RATE, transcript)


def validate_sps(value):
    if isinstance(value, bool) or not isinstance(value, (float, int)) or not 2 <= value <= 6:
        raise ValueError("VoXtream3 目标语速必须在每秒 2–6 个音节之间")
    return float(value)


def preview_rate(entry, export):
    enabled = export.get("use_speaking_rate_control", True)
    if not isinstance(enabled, bool):
        raise ValueError("语速控制开关必须是布尔值")
    if not enabled:
        return None
    if "speaking_rate_sps" in export:
        # The demo slider supplies an absolute target, independent of the prompt.
        return validate_sps(export["speaking_rate_sps"])
    speed = float(export.get("speed", 1))
    if not math.isfinite(speed) or speed <= 0:
        raise ValueError("试听语速必须是正数")
    units_per_second = DEFAULT_RATE
    if entry.get("audio") and entry.get("text") and entry.get("transcript_available", True):
        try:
            transcript = entry["text"].read_text(encoding="utf-8-sig")
            if speech_units(transcript):
                audio = entry["audio"]
                units_per_second = _reference_rate(audio, audio.stat().st_mtime_ns, transcript)
        except (OSError, UnicodeError, subprocess.SubprocessError) as exc:
            raise ValueError("无法读取 VoXtream3 参考录音或逐字稿") from exc
    # The packaged speaking_rate.json interpolates between 2 and 6 syllables/s.
    return min(6.0, max(2.0, units_per_second * speed))


def live_rates(initial, control):
    """Like the demo's speaking_rate_values, take the latest target each frame.

    The launcher appends one line per adjustment to this job's local file.
    Reading at EOF never blocks synthesis while waiting for a slider change.
    """
    with control.open("rb") as updates:
        target = initial
        while True:
            lines = updates.read().splitlines()
            if lines:
                target = validate_sps(float(lines[-1]))
            yield target


def generate_frames(engine, prompt, text, target, control):
    if target is None:
        source = nullcontext(None)
    elif control is None:
        source = nullcontext(repeat(validate_sps(target)))
    else:
        source = closing(live_rates(validate_sps(target), control))
    frames, changes = [], []
    with source as rates:
        stream = engine.generate_stream(
            prompt_audio_path=prompt, text=text, language="cmn",
            speaking_rate=rates, enhance_prompt=False, return_progress=True,
        )
        for frame, _, progress in stream:
            applied = progress["speaking_rate"]
            if applied is not None and (not changes or changes[-1]["sps"] != applied):
                changes.append({"start_ms": len(frames) * engine.config.mimi_frame_ms, "sps": applied})
            frames.append(frame)
    return frames, changes


def _load_generator(model):
    import torch
    from moshi.models import loaders
    from voxtream import generator
    from voxtream.resources import resource_path
    from voxtream.utils.generator import set_seed

    sys.path.insert(0, str(ENCODER))
    from redimnet2 import ReDimNet2Wrap

    def load_speaker_encoder(config, device, dtype):
        checkpoint = torch.load(model / SPEAKER, map_location="cpu", weights_only=True)
        encoder = ReDimNet2Wrap(**checkpoint["model_config"])
        encoder.load_state_dict(checkpoint["state_dict"])
        encoder.to(device, dtype=dtype)
        encoder.spec.float()
        encoder.bn.float()
        return encoder.eval()

    def load_mimi_model(config, device, dtype, num_codebooks, gguf=None):
        mimi = loaders.get_mimi(filename=str(model / MIMI), device=device, num_codebooks=num_codebooks)
        return mimi.eval().to(dtype=dtype)

    # VoXtream 0.3.0 loads these via torch.hub and HF even for a local repo.
    # These overrides live only in the single-use worker. Plain cmn text goes
    # through the Mandarin frontend and never needs the English eSpeak CLI.
    generator.load_speaker_encoder = load_speaker_encoder
    generator.load_mimi_model = load_mimi_model
    generator.ESpeak = lambda **kwargs: None
    config = generator.SpeechGeneratorConfig(**json.loads(
        resource_path("configs/generator.json").read_text(encoding="utf-8")
    ))
    config.model_repo = str(model)
    config.gguf = False
    rates = json.loads(resource_path("configs/speaking_rate.json").read_text(encoding="utf-8"))
    set_seed(42)
    return generator.SpeechGenerator(config, rates)


def synthesize(args):
    if not model_ready(args.model) or not encoder_ready():
        raise ValueError("VoXtream3 本地资源不完整，请运行 python -m local.setup_voxtream3")
    # Moshi otherwise attempts to compile RoPE with Triton on Windows.
    os.environ.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", HF_DATASETS_OFFLINE="1",
                      NLTK_DATA=str(args.model), NO_TORCH_COMPILE="1")
    if args.device == "cpu":
        os.environ["CUDA_VISIBLE_DEVICES"] = ""
    import numpy as np
    import soundfile as sf
    import torch

    if args.device == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("VoXtream3 指定了 CUDA，但当前 PyTorch 无法使用 GPU")
    samples = read_reference(args.ref_audio, SAMPLE_RATE)
    target = args.speaking_rate
    engine = _load_generator(args.model)
    print(f"VoXtream3 {engine.ctx.device}, speaking_rate={target}", flush=True)
    with TemporaryDirectory() as directory:
        prompt = Path(directory) / "reference.wav"
        sf.write(prompt, samples, SAMPLE_RATE, subtype="FLOAT")
        frames, changes = generate_frames(engine, prompt, args.text, target, args.rate_control)
    if not frames:
        raise RuntimeError("VoXtream3 未生成语音")
    audio = np.concatenate(frames)
    if not np.isfinite(audio).all() or not audio.any():
        raise RuntimeError("VoXtream3 返回无效音频")
    sf.write(args.output, audio, engine.config.mimi_sr, subtype="PCM_16")
    if args.rate_control is not None:
        args.rate_control.with_suffix(".json").write_text(json.dumps(changes), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, default=find_model())
    parser.add_argument("--text", required=True)
    parser.add_argument("--ref-audio", type=Path, required=True)
    parser.add_argument("--speaking-rate", type=float, help="Target syllables/s. Omit for uncontrolled generation.")
    parser.add_argument("--rate-control", type=Path, help="Local file for live target changes")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--device", choices=("auto", "cuda", "cpu"), default="auto")
    synthesize(parser.parse_args())


if __name__ == "__main__":
    main()
