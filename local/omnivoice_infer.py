from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np
import soundfile as sf
import torch
from transformers import HiggsAudioV2TokenizerModel

from omnivoice import OmniVoice


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--text", required=True)
    parser.add_argument("--ref-audio", required=True)
    parser.add_argument("--ref-text", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--device", default="cuda:0")
    parser.add_argument("--steps", type=int, default=32)
    parser.add_argument("--speed", type=float, default=1.0)
    args = parser.parse_args()

    device = args.device
    if device.startswith("cuda") and not torch.cuda.is_available():
        device = "cpu"
    dtype = torch.float32 if device == "cpu" else torch.float16
    original_tokenizer_loader = HiggsAudioV2TokenizerModel.from_pretrained

    def load_tokenizer_without_remote_kernels(*args, **kwargs):
        kwargs["use_kernels"] = False
        return original_tokenizer_loader(*args, **kwargs)

    HiggsAudioV2TokenizerModel.from_pretrained = load_tokenizer_without_remote_kernels
    model = OmniVoice.from_pretrained(
        args.model,
        device_map=device,
        dtype=dtype,
        use_kernels=False,
    )
    audio = model.generate(
        text=args.text,
        ref_audio=args.ref_audio,
        ref_text=args.ref_text,
        num_step=args.steps,
        speed=args.speed,
    )[0]
    samples = np.asarray(audio, dtype=np.float32)
    if samples.ndim != 1 or samples.size == 0 or not np.isfinite(samples).all():
        raise RuntimeError("OmniVoice 返回了无效音频")
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    sf.write(output, samples, 24000, subtype="PCM_16")


if __name__ == "__main__":
    main()
