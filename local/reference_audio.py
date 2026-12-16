"""Reference audio and speaking rate for local preview workers."""

import math
import subprocess

from local.preview_passages import speech_units
from tts.audio import quiet_edge


def read_reference(path, rate):
    import numpy as np

    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-nostdin", "-protocol_whitelist", "file,pipe",
         "-i", str(path), "-t", "31", "-ac", "1", "-ar", str(rate), "-f", "f32le", "pipe:1"],
        stdout=subprocess.PIPE, check=True, timeout=60,
    ).stdout
    audio = np.frombuffer(raw, dtype="<f4")
    if not 3 * rate <= audio.size <= 30 * rate or not np.isfinite(audio).all() or not audio.any():
        raise ValueError("需要 3–30 秒非静音参考录音")
    return audio.copy()


def reference_pace(samples, rate, text):
    """Frames per spoken unit, including natural pauses but excluding recording padding."""
    units = speech_units(text)
    frames = len(samples) - quiet_edge(samples, rate) - quiet_edge(samples, rate, tail=True)
    if not units or frames <= 0:
        raise ValueError("需要有效的参考录音和逐字稿")
    return frames / units


def match_pace(parts, clips, rate, pace, speed):
    """Anchor 1× to the reference, applying user speed in the same pitch-preserving pass."""
    import numpy as np

    if not math.isfinite(speed) or speed <= 0:
        raise ValueError("试听语速必须是正数")
    unit_counts = [speech_units(part) for part in parts]
    overall = sum(map(len, clips)) / sum(unit_counts)
    adjusted = []
    for units, clip in zip(unit_counts, clips, strict=True):
        # Short interjections are dominated by pauses. Use the passage average
        # for them, and limit corrections for atypical phrasing or bad transcripts.
        actual = len(clip) / units if units >= 8 else overall
        correction = min(1.30, max(0.72, actual / pace))
        tempo = speed * correction
        if abs(tempo - 1) < 0.01:
            adjusted.append(clip)
            continue
        raw = subprocess.run(
            ["ffmpeg", "-v", "error", "-nostdin", "-f", "f32le", "-ar", str(rate),
             "-ac", "1", "-i", "pipe:0", "-af", f"atempo={tempo}", "-f", "f32le", "pipe:1"],
            input=clip.astype("<f4", copy=False).tobytes(), stdout=subprocess.PIPE, check=True, timeout=60,
        ).stdout
        samples = np.frombuffer(raw, dtype="<f4")
        if not samples.size or not np.isfinite(samples).all():
            raise RuntimeError("语速校准失败")
        adjusted.append(samples)
    return np.concatenate(adjusted)
