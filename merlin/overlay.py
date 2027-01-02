"""Bounded attempts at empty margins, then blank corners of an unknown overlay."""
import cv2
import numpy as np


EDGE_HINT = "弹窗外围暗区"
MAX_TRIES = 4  # shared by both strategies
RING_TRIES = 3
CORNER_BOXES = ((28, 28, 4, 4), (688, 1248, 4, 4),
                (688, 28, 4, 4), (28, 1248, 4, 4))
RIM_MIN, RIM_MAX = 10, 14  # 42–58 px from a screen edge, measured to tap center
PATCH = (17, 17)  # 68 x 68 at game resolution
_KERNEL = np.ones(PATCH, np.uint8)


def _panel(frame):
    if frame is None or frame.shape != (1280, 720, 3) or frame.dtype != np.uint8:
        return None
    small = cv2.resize(frame, (180, 320), interpolation=cv2.INTER_AREA)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    # Require a broad, bright sheet with dark space on BOTH sides at
    # the same height. Skip fades, full-screen menus and letterboxing.
    middle = gray[62:258]
    left = middle[:, 1:4].mean(axis=1)
    right = middle[:, -4:-1].mean(axis=1)
    center = middle[:, 24:-24]
    rows = ((left < 95) & (right < 95)
            & (center.mean(axis=1) > np.maximum(left, right) + 75)
            & ((center > 155).mean(axis=1) > .55))
    if rows.sum() < 70 or (center > 205).mean() < .20:
        return None
    if any((strip < 90).mean() < .55 for strip in (gray[3:20], gray[-20:-3])):
        return None
    return small, gray


def _blank_ring(small, gray):
    # On a short display the top/bottom margins can be narrow. Require a
    # continuous patch with no sharp edges in *any* channel, including text
    # or a colored icon with the same brightness as the background.
    low = cv2.erode(gray, _KERNEL)
    high = cv2.dilate(gray, _KERNEL)
    detail = cv2.absdiff(small, cv2.blur(small, (7, 7)))
    b, g, r = cv2.split(detail)
    texture = cv2.dilate(cv2.max(cv2.max(b, g), r), _KERNEL)
    b, g, r = cv2.split(small)
    peak = cv2.max(cv2.max(b, g), r)
    chroma = cv2.dilate(peak - cv2.min(cv2.min(b, g), r), _KERNEL)
    neutral = (high <= 84) & (high - low <= 14) & (chroma <= 38)
    # A dark blue vignette can have a large difference between R and B.
    # Accept its smooth gradient only if even the brightest channel is dim.
    dark = (cv2.dilate(peak, _KERNEL) <= 72) & (high <= 60) & (high - low <= 25)
    eligible = (low >= 5) & (texture <= 5) & (neutral | dark)
    inner = RIM_MAX + 1
    eligible[inner:-inner, inner:-inner] = False
    eligible[:RIM_MIN] = eligible[-RIM_MIN:] = False
    eligible[:, :RIM_MIN] = eligible[:, -RIM_MIN:] = False
    return eligible


def _stable(a, b):
    diff = cv2.absdiff(a, b)
    return diff.mean() < 5 and (diff.max(axis=2) > 28).mean() < .035


def edge_target(frame, previous=None, tried=()):
    """Return a tap box and small reference. Keep a stable point through sparkles."""
    panel = _panel(frame)
    if panel is None:
        return None
    small, gray = panel
    ok = _blank_ring(small, gray)
    if tried:
        # Do not tap along the same short stretch of rim. Prefer the
        # opposite half if it has a safe patch, then another corner.
        ys, xs = np.nonzero(ok)
        for x, y, _, _ in tried:
            near = (xs*4-x)**2 + (ys*4-y)**2 < 200**2
            ok[ys[near], xs[near]] = False
        x, y = tried[-1][:2]
        if y//4 <= RIM_MAX or y//4 >= len(ok)-1-RIM_MAX:
            same_side = (ys < 160) == (y < 640)
        else:
            same_side = (xs < 90) == (x < 360)
        if ok[ys[~same_side], xs[~same_side]].any():
            ok[ys[same_side], xs[same_side]] = False
    if previous is not None:
        box, old = previous
        if not _stable(old, small):
            return None
        if ok[box[1] // 4, box[0] // 4]:
            return box, small
    if not ok.any():
        return None
    # Prefer the darkest patch on the outer ring, never a dark pixel or
    # a dark button inside the card. Use local contrast to break ties.
    mean = cv2.boxFilter(gray, cv2.CV_32F, PATCH)
    contrast = cv2.absdiff(gray, cv2.blur(gray, (7, 7)))
    cost = mean + cv2.boxFilter(contrast, cv2.CV_32F, PATCH)
    _, _, (x, y), _ = cv2.minMaxLoc(cost, mask=ok.astype(np.uint8))
    return (4*x, 4*y, 4, 4), small


def _corner_patch(small, box):
    x, y = box[0] // 4, box[1] // 4
    return small[y-5:y+6, x-5:x+6]


def _corners(frame):
    """Look for matching empty margins without assuming a bright sheet."""
    if frame is None or frame.shape != (1280, 720, 3) or frame.dtype != np.uint8:
        return None, ()
    small = cv2.resize(frame, (180, 320), interpolation=cv2.INTER_AREA)
    center = cv2.cvtColor(small[40:280, 24:156], cv2.COLOR_BGR2GRAY)
    # Exclude loading screens, fades and tiny centered logos.
    if (center.std(axis=1) > 35).mean() < .30:
        return small, ()
    detail = cv2.absdiff(small, cv2.blur(small, (7, 7)))
    colors = {}
    for box in CORNER_BOXES:
        patch = _corner_patch(small, box)
        mean = patch.mean(axis=(0, 1))
        if mean.min() < 5 or patch.max() > 72 or np.ptp(cv2.cvtColor(patch, cv2.COLOR_BGR2GRAY)) > 24:
            continue
        if _corner_patch(detail, box).max() <= 5:
            colors[box] = mean
    # A lone empty corner could be part of the game world.
    return small, [box for box, color in colors.items()
                   if any(other != box and np.max(np.abs(color - shade)) <= 24
                          for other, shade in colors.items())]


class EdgeRecovery:
    """Bound attempts across queue entries on the same mobile display."""
    def __init__(self):
        self.reset()

    def reset(self):
        self.candidate = self.reference = None
        self.tried = []
        self.stopped = False
        self.corner = False

    def interrupt(self):
        self.candidate = None
        self.corner = False
        if self.tried:
            self.stopped = True
            self.reference = None

    def locate(self, frame):
        if self.stopped:
            return None
        target = None
        if not self.corner and len(self.tried) < RING_TRIES:
            target = edge_target(frame, self.candidate, self.tried)
        if target is None:
            small, corners = _corners(frame)
            for box in corners:
                if any((box[0]-x)**2 + (box[1]-y)**2 < 200**2 for x, y, _, _ in self.tried):
                    continue
                if self.candidate and not _stable(self.candidate[1], small):
                    break
                self.corner = True
                target = box, small
                break
        if target is None or (self.reference is not None and not _stable(self.reference, target[1])):
            self.interrupt()
            return None
        self.candidate = target
        return target[0]

    def sent(self):
        box, small = self.candidate
        self.tried.append(box)
        if self.reference is None:
            self.reference = small
        self.candidate = None
        if len(self.tried) >= MAX_TRIES:
            self.interrupt()


def verify_edge(before, after, box, reference=None):
    """Re-evaluate the actual tap position on the fresh phone capture."""
    if not box:
        return False
    x, y, w, h = box
    if (w, h) != (4, 4) or not (0 <= x <= 716 and 0 <= y <= 1276):
        return False
    if box in CORNER_BOXES:
        old, initial = _corners(before)
        fresh, current = _corners(after)
        return bool(box in initial and box in current and _stable(old, fresh)
                    and (reference is None or _stable(reference, fresh))
                    and cv2.absdiff(_corner_patch(old, box), _corner_patch(fresh, box)).max() <= 12)
    old, fresh = _panel(before), _panel(after)
    return bool(old and fresh and _stable(old[0], fresh[0])
                and (reference is None or _stable(reference, fresh[0]))
                and _blank_ring(*old)[y//4, x//4] and _blank_ring(*fresh)[y//4, x//4])
