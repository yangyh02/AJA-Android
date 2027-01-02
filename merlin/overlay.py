"""Last-resort dismissal of a bright panel surrounded by a dim backdrop."""
import cv2
import numpy as np


EDGE_HINT = "弹窗外围暗区"
MAX_TRIES = 3
RIM = 14  # in quarter-resolution pixels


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
    # A 92 px square around each tap must be low-texture and dim all the
    # way out to the rim. Exclude the outermost pixels and system edges.
    kernel = np.ones((23, 23), np.uint8)
    low = cv2.erode(gray, kernel)
    high = cv2.dilate(gray, kernel)
    b, g, r = cv2.split(small)
    chroma = cv2.dilate(cv2.max(cv2.max(b, g), r) - cv2.min(cv2.min(b, g), r), kernel)
    eligible = (low >= 5) & (high <= 84) & (high - low <= 14) & (chroma <= 38)
    inner = RIM + 1
    eligible[inner:-inner, inner:-inner] = False
    eligible[:RIM] = eligible[-RIM:] = False
    eligible[:, :RIM] = eligible[:, -RIM:] = False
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
        if y//4 in (RIM, len(ok)-1-RIM):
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
    mean = cv2.boxFilter(gray, cv2.CV_32F, (23, 23))
    contrast = cv2.absdiff(gray, cv2.blur(gray, (7, 7)))
    cost = mean + cv2.boxFilter(contrast, cv2.CV_32F, (23, 23))
    _, _, (x, y), _ = cv2.minMaxLoc(cost, mask=ok.astype(np.uint8))
    return (4*x, 4*y, 4, 4), small


class EdgeRecovery:
    """Bound attempts across queue entries on the same mobile display."""
    def __init__(self):
        self.reset()

    def reset(self):
        self.candidate = self.reference = None
        self.tried = []
        self.stopped = False

    def interrupt(self):
        self.candidate = None
        if self.tried:
            self.stopped = True
            self.reference = None

    def locate(self, frame):
        if self.stopped:
            return None
        target = edge_target(frame, self.candidate, self.tried)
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
    old, fresh = _panel(before), _panel(after)
    return bool(old and fresh and _stable(old[0], fresh[0])
                and (reference is None or _stable(reference, fresh[0]))
                and _blank_ring(*old)[y//4, x//4] and _blank_ring(*fresh)[y//4, x//4])
