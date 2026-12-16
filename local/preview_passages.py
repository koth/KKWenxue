"""Plan minute-long offline previews while retaining the catalogue's source cues."""
from bisect import bisect_left
from dataclasses import dataclass
import math
import re

from tts.common import CLOSERS, digest, has_spoken_content


def speech_units(text):
    # Count a Latin word as one spoken word, not one syllable per letter.
    words = re.findall(r"[A-Za-z]+|[^\W_]", text)
    return sum(1.5 if word.isascii() and word.isalpha() else 1 for word in words)


@dataclass
class PreviewPassage:
    items: list
    seconds: float

    @property
    def id(self):
        return digest(self.items[0]["id"] + ":" + self.items[-1]["id"])

    def summary(self, number):
        return {"id": self.id, "number": number, "estimated_seconds": max(1, round(self.seconds)),
                "text": "".join(item["spoken_text"].strip() for item in self.items)}


def preview_passages(chapter, *, units_per_second, speed=1.0, rate_includes_pauses=False):
    if not math.isfinite(speed) or speed <= 0:
        raise ValueError("试听语速必须是正数")
    def seconds(text):
        duration = speech_units(text) / units_per_second
        if not rate_includes_pauses:
            duration += sum(0.35 if ch in "。！？!?" else 0.18 for ch in text if ch in "。！？!?，,；;：:")
        return duration / speed

    items = [s for s in chapter["segments"] if s["sentence_index"] >= 0 and has_spoken_content(s["spoken_text"])]
    if not items:
        return []

    # Some original sentences span multiple catalogue rows. A hard catalogue
    # length limit inside a word is never a boundary between listening passages.
    boundaries = [0]
    elapsed = [0.0]
    total = seconds(chapter["title"])
    for i, item in enumerate(items, 1):
        text = item["spoken_text"].strip()
        total += seconds(text)
        tail = text.rstrip("".join(CLOSERS)).rstrip()
        if (i == len(items) or item["sentence_index"] != items[i]["sentence_index"]
                or tail.endswith(("，", "、", "；", "：", ";", ":"))
                or (tail.endswith(",") and not (tail[-2:-1].isdigit() and items[i]["spoken_text"][:1].isdigit()))):
            boundaries.append(i)
            elapsed.append(total)

    # Share the remainder across the chapter instead of leaving a tiny last clip.
    count = min(len(boundaries) - 1, max(1, math.floor(total / 60 + 0.5)))
    passages = []
    start = 0
    for remaining in range(count, 0, -1):
        last = len(boundaries) - remaining
        target = elapsed[start] + (total - elapsed[start]) / remaining
        end = bisect_left(elapsed, target, start + 1, last + 1)
        end = min(end, last)
        if end > start + 1 and target - elapsed[end - 1] < elapsed[end] - target:
            end -= 1
        passages.append(PreviewPassage(items[boundaries[start]:boundaries[end]], elapsed[end] - elapsed[start]))
        start = end
    return passages
