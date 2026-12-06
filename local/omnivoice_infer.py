from __future__ import annotations

import argparse
import os
from pathlib import Path
import sys


def resolve_device(requested, *, mps_available, cuda_available):
    if requested == "auto":
        return "mps" if mps_available else "cuda:0" if cuda_available else "cpu"
    if requested.startswith("mps") and not mps_available:
        return "cpu"
    if requested.startswith("cuda") and not cuda_available:
        return "cpu"
    return requested


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--text", required=True)
    parser.add_argument("--ref-audio", required=True)
    parser.add_argument("--ref-text", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--device", default="auto")
    parser.add_argument("--steps", type=int, default=32)
    parser.add_argument("--speed", type=float, default=1.0)
    args = parser.parse_args()

    os.environ.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1")
    if sys.platform == "darwin":
        os.environ.setdefault("PYTORCH_ENABLE_MPS_FALLBACK", "1")

    import numpy as np
    import soundfile as sf
    import torch
    from transformers import HiggsAudioV2TokenizerModel

    from omnivoice import OmniVoice

    device = resolve_device(
        args.device,
        mps_available=torch.backends.mps.is_available(),
        cuda_available=torch.cuda.is_available(),
    )
    # Some Apple Silicon devices produce garbled audio with FP16/SDPA
    # (k2-fsa/OmniVoice#172). Favor stability for offline previews.
    is_mps = device.startswith("mps")
    dtype = torch.float32 if device == "cpu" or is_mps else torch.float16
    model_options = {"attn_implementation": "eager"} if is_mps else {}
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
        **model_options,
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
