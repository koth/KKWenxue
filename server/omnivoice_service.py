from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys


def emit(value):
    sys.stdout.write(json.dumps(value, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def load_model(args):
    import torch
    from transformers import HiggsAudioV2TokenizerModel
    from omnivoice import OmniVoice

    original_loader = HiggsAudioV2TokenizerModel.from_pretrained

    def load_tokenizer_without_remote_kernels(*loader_args, **loader_kwargs):
        loader_kwargs["use_kernels"] = False
        tokenizer_device = getattr(args, "audio_tokenizer_device", "")
        if tokenizer_device:
            # On unified-memory Jetson, keeping the tokenizer on CPU avoids the
            # CUDA allocator peak during reference-prompt encoding and decode.
            loader_kwargs["device_map"] = tokenizer_device
        return original_loader(*loader_args, **loader_kwargs)

    HiggsAudioV2TokenizerModel.from_pretrained = load_tokenizer_without_remote_kernels
    device = args.device
    if device.startswith("cuda") and not torch.cuda.is_available():
        device = "cpu"
    dtype = torch.float32 if device == "cpu" else torch.float16
    torch.set_float32_matmul_precision("high")
    if device.startswith("cuda"):
        torch.backends.cuda.matmul.allow_tf32 = True
        torch.backends.cudnn.benchmark = True
    model = OmniVoice.from_pretrained(
        args.model,
        device_map=device,
        dtype=dtype,
        use_kernels=False,
    )
    flashinfer = False
    if args.flashinfer == "1" and device.startswith("cuda"):
        try:
            from omnivoice.models.omnivoice_flashinfer import apply_flashinfer

            use_graph = args.cuda_graph == "1"
            buckets = [
                float(value.strip())
                for value in getattr(args, "cuda_graph_buckets", "16").split(",")
                if value.strip()
            ] if use_graph else None
            # A single duration bucket prevents unbounded one-graph-per-length
            # growth on long chapters. Oversized inputs use the eager fallback.
            apply_flashinfer(model, enable_cuda_graph=use_graph, cuda_graph_buckets=buckets)
            flashinfer = True
        except Exception as exc:
            print(f"FlashInfer disabled: {exc}", file=sys.stderr, flush=True)
    return model, device, flashinfer


def generate(model, request, prompt_cache):
    import numpy as np
    import torch

    ref_audio = str(Path(request["ref_audio"]).resolve())
    ref_text = request.get("ref_text", "")
    cache_key = (ref_audio, ref_text)
    prompt = prompt_cache.get(cache_key)
    prompt_cache_hit = prompt is not None
    if prompt is None:
        prompt = model.create_voice_clone_prompt(ref_audio=ref_audio, ref_text=ref_text)
        prompt_cache[cache_key] = prompt
    if str(model.device).startswith("cuda"):
        # Release reference-encoding workspaces before iterative decoding.
        torch.cuda.empty_cache()
    texts = request["texts"]
    speeds = request.get("speeds") or [request.get("speed", 1.0)] * len(texts)
    if request.get("seed") is not None:
        torch.manual_seed(int(request["seed"]))
        if torch.cuda.is_available():
            torch.cuda.manual_seed_all(int(request["seed"]))
    outputs = model.generate(
        text=texts,
        voice_clone_prompt=prompt,
        speed=speeds,
        num_step=int(request.get("steps", 16)),
    )
    if len(outputs) != len(texts):
        raise RuntimeError("OmniVoice 返回数量与请求不一致")
    files = []
    for index, audio in enumerate(outputs):
        samples = np.asarray(audio, dtype=np.float32)
        if samples.ndim != 1 or samples.size == 0 or not np.isfinite(samples).all():
            raise RuntimeError("OmniVoice 返回了无效音频")
        path = Path(request["outputs"][index])
        path.parent.mkdir(parents=True, exist_ok=True)
        np.save(path, samples, allow_pickle=False)
        files.append(str(path))
    return files, prompt_cache_hit


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--device", default="cuda:0")
    parser.add_argument("--audio-tokenizer-device", default="cpu")
    parser.add_argument("--steps", type=int, default=16)
    parser.add_argument("--flashinfer", choices=["0", "1"], default="1")
    parser.add_argument("--cuda-graph", choices=["0", "1"], default="0")
    parser.add_argument("--cuda-graph-buckets", default="16")
    args = parser.parse_args()
    try:
        model, device, flashinfer = load_model(args)
        emit({
            "event": "ready",
            "device": device,
            "flashinfer": flashinfer,
            "cuda_graph": flashinfer and args.cuda_graph == "1",
            "audio_tokenizer_device": str(model.audio_tokenizer.device),
            "cuda_graph_buckets": [
                float(value.strip()) for value in args.cuda_graph_buckets.split(",") if value.strip()
            ] if flashinfer and args.cuda_graph == "1" else [],
        })
        prompt_cache = {}
        for line in sys.stdin:
            if not line.strip():
                continue
            try:
                request = json.loads(line)
                if request.get("op") != "generate":
                    raise ValueError("未知 OmniVoice 请求")
                files, prompt_cache_hit = generate(model, request, prompt_cache)
                emit({"ok": True, "files": files,
                      "prompt_cache_hit": prompt_cache_hit,
                      "prompt_cache_size": len(prompt_cache)})
            except Exception as exc:
                emit({"ok": False, "error": str(exc)})
    except Exception as exc:
        emit({"event": "failed", "error": str(exc)})
        raise


if __name__ == "__main__":
    main()
