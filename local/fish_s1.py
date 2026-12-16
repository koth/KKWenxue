"""Fish Audio S1-mini offline preview. Only the worker imports PyTorch."""

import argparse
import os
from pathlib import Path

from local.reference_audio import match_pace, read_reference, reference_pace
from tts.common import bounded_spans, has_spoken_content, sentence_spans


ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / ".workbench" / "fish-s1"
PYTHON = RUNTIME / ".venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
MODEL_ID = "fishaudio/s1-mini"
MODEL_FILES = ("config.json", "model.pth", "codec.pth", "tokenizer.tiktoken", "special_tokens.json")
DEFAULT_MODEL = ROOT / ".workbench" / "models" / "s1-mini"
MAX_NEW_TOKENS = 1024


def model_ready(path):
    try:
        for name in MODEL_FILES:
            file = path / name
            # A Git LFS pointer is a small text file, not a usable checkpoint.
            if not file.is_file() or file.stat().st_size <= (1024 if name.endswith(".pth") else 0):
                return False
        return True
    except OSError:
        return False


def find_model():
    configured = os.environ.get("SHANYE_FISH_S1_MODEL_DIR")
    if configured:
        return Path(configured).expanduser().resolve()
    home = Path(os.environ.get("HF_HOME", "~/.cache/huggingface")).expanduser()
    hub = Path(os.environ.get("HF_HUB_CACHE") or home / "hub").expanduser()
    candidates = [DEFAULT_MODEL, ROOT / "tmp" / "s1-mini"]
    for name in ("s1-mini", "openaudio-s1-mini"):
        snapshots = hub / f"models--fishaudio--{name}" / "snapshots"
        if snapshots.is_dir():
            candidates.extend(sorted(snapshots.iterdir(), reverse=True))
    return next((path.resolve() for path in candidates if model_ready(path)), DEFAULT_MODEL)


def chunks(text, limit=80):
    # S1's generate_long encodes the entire input in one pass, even with chunk_length.
    pending = ""
    for start, end in sentence_spans(text):
        for left, right in bounded_spans(text, start, end, limit):
            piece = text[left:right]
            if len(pending) + len(piece) > limit and has_spoken_content(pending) and has_spoken_content(piece):
                yield pending
                pending = ""
            pending += piece
    if has_spoken_content(pending):
        yield pending


def synthesize(args):
    import numpy as np
    import soundfile as sf
    import torch
    from fish_speech.models.dac.inference import load_model
    from fish_speech.models.text2semantic.inference import generate_long, init_model

    device = args.device
    if device == "auto":
        device = "cuda" if torch.cuda.is_available() else "cpu"
    precision = torch.float32
    if device.startswith("cuda"):
        precision = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
    torch.manual_seed(42)
    codec = load_model("modded_dac_vq", args.model / "codec.pth", device=device)
    rate = codec.sample_rate
    samples = read_reference(args.ref_audio, rate)
    pace = reference_pace(samples, rate, args.ref_text)
    reference = torch.from_numpy(samples).to(device)
    with torch.inference_mode():
        lengths = torch.tensor([reference.numel()], device=device)
        prompt = codec.encode(reference[None, None], lengths)[0][0].cpu()

    model, decode = init_model(args.model, device, precision, compile=False)
    parts = list(chunks(args.text))
    encoded_parts = []
    with torch.inference_mode():
        for part in parts:
            results = generate_long(
                model=model, device=device, decode_one_token=decode, text=part,
                prompt_text=[args.ref_text], prompt_tokens=[prompt], max_new_tokens=MAX_NEW_TOKENS,
            )
            codes = [result.codes for result in results if result.action == "sample"]
            if not codes:
                raise RuntimeError("S1-mini 未生成语音编码")
            tokens = torch.cat(codes, dim=1)
            # generate_long discards the final token, assuming it was end-of-speech.
            if not 0 < tokens.shape[1] < MAX_NEW_TOKENS - 1:
                raise RuntimeError("S1-mini 返回空语音或达到生成长度上限，请缩短试听文本")
            encoded_parts.append(tokens)

        # Free the transformer and its cache before the memory-intensive DAC pass.
        del model, decode
        clips = []
        for tokens in encoded_parts:
            lengths = torch.tensor([tokens.shape[1]], device=device)
            audio = codec.decode(tokens[None], lengths)[0][0, 0].float().cpu().numpy()
            if not np.isfinite(audio).all() or not audio.any():
                raise RuntimeError("S1-mini 返回无效音频")
            clips.append(audio)
    if not clips:
        raise ValueError("当前分段没有可朗读文本")
    audio = match_pace(parts, clips, rate, pace, args.speed)
    sf.write(args.output, audio, rate, subtype="PCM_16")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--text", required=True)
    parser.add_argument("--ref-audio", type=Path, required=True)
    parser.add_argument("--ref-text", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--device", default="auto")
    parser.add_argument("--speed", type=float, default=1.0)
    args = parser.parse_args()
    os.environ.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", HF_DATASETS_OFFLINE="1")
    synthesize(args)


if __name__ == "__main__":
    main()
