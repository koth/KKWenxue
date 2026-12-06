"""Small offline Libra-TTS adapter used by the local workbench."""

from __future__ import annotations

import argparse
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--backend", default="auto")
    parser.add_argument("--text", required=True)
    parser.add_argument("--voice", default="bob")
    parser.add_argument("--style")
    parser.add_argument("--pace", choices=("slow", "fast"))
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()

    from libra_tts import LibraTTS

    tts = LibraTTS(model=args.model, backend=args.backend, compile=False)
    audio = tts.synthesize(
        args.text,
        voice=args.voice,
        style=args.style,
        pace=args.pace,
        seed=args.seed,
    )
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    tts.save(str(output), audio)


if __name__ == "__main__":
    main()
