"""Text planning and waveform joins shared by both OmniVoice inference paths."""
import re

import numpy as np

from tts.audio import quiet_edge
from tts.common import CLOSERS, has_spoken_content
from .prosody import pause_fragments
from .text_normalization import normalize_tts_text

LEGACY_SPEECH_PLAN = "omnivoice-bounded96-v1"
CLAUSE48_SPEECH_PLAN = "omnivoice-clause48-v2"
SOFT64_SPEECH_PLAN = "omnivoice-clause48-soft64-v3"
COMMA200_SPEECH_PLAN = "omnivoice-comma200-v4"
BOUNDED_PAUSES_SPEECH_PLAN = "omnivoice-bounded-pauses-v5"
SENTENCE_SPEECH_PLAN = "omnivoice-sentence-phrasing-v6"
OMNIVOICE_SPEECH_PLAN = "omnivoice-dialogue-phrasing-v7"
SENTENCE_PLANS = (SENTENCE_SPEECH_PLAN, OMNIVOICE_SPEECH_PLAN)
BOUNDED_JOIN_PLANS = (BOUNDED_PAUSES_SPEECH_PLAN, *SENTENCE_PLANS)
COMMA_PLANS = (COMMA200_SPEECH_PLAN, *BOUNDED_JOIN_PLANS)
SUPPORTED_PLANS = (LEGACY_SPEECH_PLAN, CLAUSE48_SPEECH_PLAN, SOFT64_SPEECH_PLAN, *COMMA_PLANS)
GENERATION_MAX_CHARS = 48
_GROUPED_NUMBER = re.compile(r"(?<!\d)\d{1,3}(?:[，,]\d{3})+(?!\d)")
JOIN_PAUSE_MS = {
    "，,﹐、､﹑": 250,
    "；;﹔": 400,
    "：:﹕": 300,
    "。｡": 500,
    "！!﹗": 500,
    "？?﹖": 500,
    "…⋯": 500,
}
DEFAULT_JOIN_PAUSE_MS = 120


def _sentence_takes(clauses):
    # Keep short sentences in one model call. For longer sentences choose a
    # balanced punctuation boundary so a short final clause is not stranded.
    sentence = "".join(clauses)
    if len(sentence) <= GENERATION_MAX_CHARS or len(clauses) < 2:
        return [sentence]
    offset = 0
    cuts = []
    for index, clause in enumerate(clauses[:-1], start=1):
        offset += len(clause)
        if not clause.endswith(("、", "､", "﹑")):
            cuts.append((abs(2 * offset - len(sentence)), index))
    if not cuts:
        return [sentence]
    _, boundary = min(cuts)
    return _sentence_takes(clauses[:boundary]) + _sentence_takes(clauses[boundary:])


def _dialogue_take(text):
    # Only mark the transition when narrator and dialogue share a take.
    # A catalogue sentence can end before the original closing quote.
    lead, opener, speech = text.partition("“")
    if not opener:
        return text
    speech = speech.replace("“", "")
    if not has_spoken_content(lead) or not has_spoken_content(speech):
        return lead + speech
    return f"{lead.rstrip()}“{speech.lstrip()}”"


def narration_fragments(text, speech_plan=OMNIVOICE_SPEECH_PLAN):
    text = normalize_tts_text(text, keep_dialogue_openers=speech_plan == OMNIVOICE_SPEECH_PLAN)
    if not has_spoken_content(text):
        return []
    if speech_plan == LEGACY_SPEECH_PLAN:
        from .zonos_runtime import bounded_generation_texts
        return bounded_generation_texts(text, 96)
    if speech_plan not in SUPPORTED_PLANS:
        raise ValueError(f"未知的 OmniVoice 朗读策略 {speech_plan}")

    explicit_commas = speech_plan in COMMA_PLANS
    if explicit_commas:
        text = _GROUPED_NUMBER.sub(lambda match: match[0].replace("，", ","), text)
    if speech_plan in SENTENCE_PLANS:
        groups = []
        sentence = []
        for clause in pause_fragments(text):
            sentence.append(clause["text"])
            if clause["reason"] in ("sentence", None):
                groups.extend(_sentence_takes(sentence))
                sentence = []
        if speech_plan == OMNIVOICE_SPEECH_PLAN:
            return [_dialogue_take(take) for take in groups]
        return groups
    soft_limit = GENERATION_MAX_CHARS if speech_plan == CLAUSE48_SPEECH_PLAN else 64
    long_take = len(text) > soft_limit
    if not long_take and not explicit_commas:
        return [text]

    groups = []
    current = ""
    clause_count = 0
    for clause in pause_fragments(text):
        piece = clause["text"]
        at_clause_limit = speech_plan != CLAUSE48_SPEECH_PLAN and clause_count == 4
        if long_take and current and (len(current) + len(piece) > GENERATION_MAX_CHARS or at_clause_limit):
            groups.append(current)
            current = ""
            clause_count = 0
        current += piece
        clause_count += 1
        # Local previews can contain multiple catalog sentences in one input.
        if explicit_commas and (piece.endswith("，") or clause["reason"] == "sentence"):
            groups.append(current)
            current = ""
            clause_count = 0
    if current:
        groups.append(current)
    return groups


def _join_mark(text):
    tail = text.rstrip()
    while tail and tail[-1] in CLOSERS:
        tail = tail[:-1]
    return tail[-1:]


def join_pause_ms(text, speech_plan=OMNIVOICE_SPEECH_PLAN):
    mark = _join_mark(text)
    if mark == "，" and speech_plan in COMMA_PLANS:
        return 200
    for group, pause in JOIN_PAUSE_MS.items():
        if mark and mark in group:
            return pause
    return DEFAULT_JOIN_PAUSE_MS


def _quiet_edge(samples, rate):
    """Count consecutive quiet 5 ms frames from the join towards speech."""
    width = max(1, rate // 200)
    size = len(samples) // width * width
    frames = samples[:size].reshape(-1, width)
    threshold = 10 ** (-45 / 10)
    audible = np.flatnonzero((frames ** 2).mean(axis=1) >= threshold)
    if audible.size:
        return int(audible[0]) * width
    remainder = samples[size:]
    if remainder.size and (remainder ** 2).mean() >= threshold:
        return size
    return len(samples)


def _trimmable_edge(samples, quiet, rate):
    # Preserve 50 ms next to speech, even on a very soft attack or release.
    # An entirely low-level fragment may itself be a whispered word.
    guard = round(rate * 0.05)
    if quiet == len(samples) or quiet <= guard:
        return 0
    # Only remove contiguous near-silent samples, including no transient peaks.
    peaks = np.flatnonzero(np.abs(samples[:quiet]) >= 10 ** (-48 / 20))
    safe = int(peaks[0]) if peaks.size else quiet
    return max(0, safe - guard)


def _trim_join(left, right, tail, head, excess, rate):
    # Prefer the incoming lead-in over the trailing pause. Each cut gets a 3 ms fade
    # entirely inside the retained guard to avoid a step at the splice.
    left_room = _trimmable_edge(left[::-1], tail, rate)
    right_room = _trimmable_edge(right, head, rate)
    remove = min(excess, left_room + right_room)
    cut_right = min(right_room, remove)
    cut_left = remove - cut_right
    fade = max(1, round(rate * 0.003))
    if cut_left:
        left = left[:-cut_left].copy()
        width = min(len(left), fade)
        left[-width:] *= np.linspace(1, 0, width, dtype=np.float32)
    if cut_right:
        right = right[cut_right:].copy()
        width = min(len(right), fade)
        right[:width] *= np.linspace(0, 1, width, dtype=np.float32)
    return left, right, remove


def _shorten_quiet_intervals(text, samples, rate):
    # Only soften long internal holds in a continuous, comma-linked utterance.
    # Leave sentence ends, explicit stronger punctuation and unpunctuated takes alone.
    boundaries = [clause["reason"] for clause in pause_fragments(text)[:-1]]
    if not boundaries or any(reason != "comma" for reason in boundaries):
        return samples
    width = max(1, rate // 200)
    frames = samples[:len(samples) // width * width].reshape(-1, width)
    quiet = np.max(np.abs(frames), axis=1) < 10 ** (-48 / 20)
    runs = np.flatnonzero(np.diff(np.r_[False, quiet, False])).reshape(-1, 2)
    start_speech = _quiet_edge(samples, rate)
    end_speech = len(samples) - _quiet_edge(samples[::-1], rate)
    # Keep the longest holds, up to the number of punctuation boundaries, as
    # candidates. Every sample we remove is below the peak threshold.
    holds = [(a * width, b * width) for a, b in runs
             if (b - a) * width > rate * .20 and a * width > start_speech and b * width < end_speech]
    if not holds:
        return samples
    selected = sorted(holds, key=lambda span: span[1] - span[0], reverse=True)[:len(boundaries)]
    pieces, cursor = [], 0
    blend = np.linspace(0, 1, max(1, round(.003 * rate)), dtype=np.float32)
    fade = len(blend)
    for start, end in sorted(selected):
        length = end - start
        # Preserve the first 200 ms and a fifth of the excess. A 600 ms
        # silent hold becomes 280 ms, with both original boundaries intact.
        keep = round(rate * .20 + (length - rate * .20) / 5)
        mid = start + keep // 2
        resume = mid + length - keep
        pieces.extend((samples[cursor:mid], samples[mid:mid + fade] * (1 - blend)
                       + samples[resume:resume + fade] * blend))
        cursor = resume + fade
    pieces.append(samples[cursor:])
    return np.concatenate(pieces)


def join_clips(fragments, clips, speech_plan=OMNIVOICE_SPEECH_PLAN, rate=24000):
    if speech_plan in SENTENCE_PLANS:
        clips = [_shorten_quiet_intervals(text, clips[i], rate) for i, text in enumerate(fragments)]
    arrays = [clips[0]]
    joins = []
    for position, previous in enumerate(fragments[:-1]):
        left, right = arrays[-1], clips[position + 1]
        reason = _join_mark(previous) or "space"
        target = join_pause_ms(previous, speech_plan)
        removed = 0
        if speech_plan in BOUNDED_JOIN_PLANS:
            tail = _quiet_edge(left[::-1], rate)
            head = _quiet_edge(right, rate)
            existing = tail + head
            # Keep the model's variation within a 150 ms window above the
            # punctuation floor. Excess can be removed only from safe edges.
            excess = existing - round((target + 150) * rate / 1000)
            if excess > 0:
                arrays[-1], right, removed = _trim_join(left, right, tail, head, excess, rate)
        elif speech_plan == COMMA200_SPEECH_PLAN and reason == "，":
            existing = _quiet_edge(left[::-1], rate) + _quiet_edge(right, rate)
        else:
            existing = quiet_edge(left, rate, tail=True)
            if speech_plan != LEGACY_SPEECH_PLAN:
                existing += quiet_edge(right, rate)
        insert = max(0, round(target * rate / 1000) - existing)
        if insert:
            arrays.append(np.zeros(insert, dtype=np.float32))
        arrays.append(right)
        join = dict(after_part=position, reason=reason, target_ms=target,
                    existing_ms=round(existing * 1000 / rate), inserted_ms=round(insert * 1000 / rate))
        if speech_plan in BOUNDED_JOIN_PLANS:
            join["trimmed_ms"] = round(removed * 1000 / rate)
        joins.append(join)
    return np.concatenate(arrays), joins
