"""Read-only push progress. Never use a progress estimate to choose a tap."""

from functools import lru_cache
import re

import cv2
import numpy as np


_LINEUPS = {"通关阵容", "通关阵容（普通挑战）", "通关阵容（幻灵挑战）"}
_BATTLES = {"幻灵挑战", "普通挑战", "战斗中", "战斗中（无自动）"}
_STAGE = re.compile(
    r"(幻灵先锋|赛季幻灵|幻灵|赛季先锋|赛季挂机|挂机)关卡([1-9][0-9]{0,4})"
)
_COUNT = re.compile(r"通过([1-9][0-9]{0,4})关")
_TOTAL = re.compile(r"([0-9]{1,6})[》〉＞>»→›]+([1-9][0-9]{0,5})")


@lru_cache(maxsize=1)
def _recognizer():
    from rapidocr_onnxruntime import RapidOCR

    return RapidOCR(use_text_det=False, use_angle_cls=False).text_recognizer


def _text(crop, minimum):
    # The Android reader pads every crop to the longest image in a batch.
    # Read individually so the narrow digit crop remains cheap.
    text, score = _recognizer()([crop])[0][0]
    # Do not convert circled information icons such as ① into digits.
    return "".join(text.split()) if text and score >= minimum else ""


def _band(frame, x0, y0, x1, y1):
    """Use the normalized 720×1280 coordinates without resizing the full frame."""
    if not isinstance(frame, np.ndarray) or frame.ndim != 3 or frame.shape[2] != 3:
        return None
    h, w = frame.shape[:2]
    if h < 480 or abs(w / h - 9 / 16) > 0.01:
        return None
    patch = frame[
        round(y0 * h / 1280) : round(y1 * h / 1280),
        round(x0 * w / 720) : round(x1 * w / 720),
    ]
    if (h, w) != (1280, 720):
        patch = cv2.resize(patch, (x1 - x0, y1 - y0), interpolation=cv2.INTER_AREA)
    return patch


def read_stage_title(frame_bgr, scene: str) -> tuple[str, int] | None:
    """Return the mode and current stage, never an aggregate map milestone."""
    lineup = scene in _LINEUPS
    if not lineup and scene not in _BATTLES:
        return None
    bar = (
        _band(frame_bgr, 150, 90, 570, 142)
        if lineup
        else _band(frame_bgr, 180, 22, 540, 62)
    )
    if bar is None:
        return None

    # Find the entire title and the numeric run by horizontal projection.
    # The round 'i' icon on the preparation screen otherwise reads as an
    # extra 0 or 1. Lineup titles have larger gold/white gradient lettering.
    ink = bar[5:-5, :, 2] if lineup else bar[5:-5].min(axis=2)
    cutoff = int(ink.max()) * (0.55 if lineup else 0.65)
    cols = np.flatnonzero(ink.max(axis=0) > max(cutoff, 100))
    groups = np.split(cols, np.flatnonzero(np.diff(cols) > (7 if lineup else 5)) + 1)
    for label, digits in zip(groups, groups[1:]):
        x, end = int(label[0]), int(label[-1]) + 1
        a, b = int(digits[0]), int(digits[-1]) + 1
        if not (80 <= end - x <= 210 and a - end <= 18 and 4 <= b - a <= 110):
            continue
        if x < 4 or b + 4 > bar.shape[1]:
            continue
        title = _STAGE.fullmatch(_text(bar[:, x - 4 : b + 4], 0.70))
        if title is None:
            continue
        name, number = title.groups()
        # Reject truncation and disagreements between contextual and digit-only OCR.
        if b - a > len(number) * (22 if lineup else 15):
            return None
        if _text(bar[5:-5, a - 4 : b + 4], 0.38) != number:
            return None
        return ("幻灵" if "幻灵" in name else "普通"), int(number)
    return None


def read_stage(frame_bgr, scene: str) -> int | None:
    title = read_stage_title(frame_bgr, scene)
    return title[1] if title is not None else None


def read_settlement(frame_bgr) -> tuple[int, int, int] | None:
    """Confirm completed stages using both '通过 N 关' and the combined before/after."""
    count = _band(frame_bgr, 255, 374, 465, 424)
    if count is None:
        return None
    passed = _COUNT.fullmatch(_text(count, 0.56).strip(".．·…"))
    if not passed:
        return None
    totals = _band(frame_bgr, 228, 560, 550, 610)
    joined = _text(totals, 0.61)
    progress = _TOTAL.fullmatch(joined)
    n = int(passed.group(1))
    if progress is None:
        # A low-contrast chevron can disappear completely in compressed frames.
        # Check an equal-width split or one newly gained decimal place.
        if not re.fullmatch(r"[0-9]{2,12}", joined):
            return None
        mid = len(joined) // 2
        if joined[mid] == "0" or (mid > 1 and joined[0] == "0"):
            return None
        before, after = int(joined[:mid]), int(joined[mid:])
    else:
        before, after = map(int, progress.groups())
    return (before, after, n) if after - before == n else None


def read_cleared(frame_bgr, scene: str) -> int | None:
    if scene != "战斗结束-胜利":
        return None
    result = read_settlement(frame_bgr)
    return result[2] if result is not None else None
