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

    import soundfile as sf
    import torch
    # The workbench invokes this file by absolute path with the model's Python.
    if not __package__:
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from server.omnivoice_narration import join_clips, narration_fragments
    from server.omnivoice_service import generate_clips, load_model

    args.device = resolve_device(
        args.device,
        mps_available=torch.backends.mps.is_available(),
        cuda_available=torch.cuda.is_available(),
    )
    fragments = narration_fragments(args.text)
    if not fragments:
        raise ValueError("当前分段没有可朗读文本")
    model, _, _ = load_model(args)
    clips, _ = generate_clips(
        model, fragments, ref_audio=args.ref_audio, ref_text=args.ref_text,
        steps=args.steps, speed=args.speed, seed=42, prompt_cache={},
    )
    samples, _ = join_clips(fragments, clips, rate=model.sampling_rate)
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    sf.write(output, samples, model.sampling_rate, subtype="PCM_16")


if __name__ == "__main__":
    main()
