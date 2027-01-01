"""Recover a reference view from current-screen landmarks. Never authorize taps here."""
from dataclasses import dataclass, field
from statistics import median

import cv2
import numpy as np

from merlin.screen import WIDTH, HEIGHT, supported
from merlin.search import intersect, peak

# Work at a fraction of the capture resolution until a hypothesis is plausible.
STEP = 5
SCALES = (1.0, .92, 1.08, .84, 1.16)


def content(frame):
    """Only strip nearly solid black outer rows/columns. Verify the result later."""
    h, w = frame.shape[:2]
    if min(frame[0].max(), frame[-1].max(), frame[:, 0].max(), frame[:, -1].max()) > 12:
        return None
    mask = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY) > 12
    # Tolerate isolated codec artifacts in an otherwise black bar.
    cols = np.flatnonzero(mask.sum(axis=0) > h // 200)
    rows = np.flatnonzero(mask.sum(axis=1) > w // 200)
    if not len(cols) or not len(rows):
        return None
    x, y = int(cols[0]), int(rows[0])
    cw, ch = int(cols[-1]) + 1 - x, int(rows[-1]) + 1 - y
    if (cw == w and ch == h) or cw < .72*w or ch < .65*h or not supported(cw, ch):
        return None
    return x, y, cw, ch


@dataclass(frozen=True, eq=False)
class RegisteredView:
    """Sampling and taps share the same two monotone coordinate arrays."""
    width: int
    height: int
    cols: np.ndarray = field(repr=False)
    rows: np.ndarray = field(repr=False)

    def point(self, x, y):
        if not (0 <= x < WIDTH and 0 <= y < HEIGHT):
            raise ValueError("操作位置超出游戏画面")
        u, v = round(float(self.cols[x])), round(float(self.rows[y]))
        if not (0 <= u < self.width and 0 <= v < self.height):
            raise ValueError("控件位于游戏画面之外，未提交操作")
        return u, v

    def image(self, frame):
        mx, my = np.meshgrid(self.cols, self.rows)
        # Avoid fake black edges through a partially clipped UI background.
        # Never extrapolate missing buttons. point() rejects invisible targets.
        out = cv2.remap(frame, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
        margin = 18 * self.width / WIDTH
        out[:, (self.cols < -margin) | (self.cols >= self.width + margin)] = 0
        out[(self.rows < -margin) | (self.rows >= self.height + margin)] = 0
        return out


@dataclass(frozen=True)
class Landmark:
    scene: str
    name: str
    cx: int
    cy: int
    top: int
    bottom: int
    patch: np.ndarray
    small: np.ndarray
    wide: bool


@dataclass(frozen=True)
class Match:
    marker: Landmark
    x: float
    y: float
    scale: float
    score: float


def landmarks(examples):
    for scene, size, entries in examples:
        if size != (WIDTH, HEIGHT):
            continue
        for spec, roles, template in entries:
            if template is None or min(template.shape[:2]) < 26:
                continue
            x, y, w, h = spec["box"]
            tw, th = min(90, w // 2 * 2), min(60, h // 2 * 2)
            cx, cy = w // 2, h // 2
            patch = template[cy-th//2:cy+th//2, cx-tw//2:cx+tw//2]
            mono = cv2.cvtColor(patch, cv2.COLOR_BGR2GRAY)
            if mono.std() < 15:
                continue
            small = cv2.resize(mono, (round(tw/STEP), round(th/STEP)), interpolation=cv2.INTER_AREA)
            wide = "场景锚点" in roles or spec["name"] in {"战斗结束失败", "战斗结束胜利", "邮件", "社交", "背包"}
            yield Landmark(scene, spec["name"], x+cx, y+cy, y, y+h, mono, small, wide)


def _refine(gray, marker, x, y):
    """Estimate scale with gray patches only. Full templates are checked by the recognizer."""
    h, w = marker.patch.shape
    bounds = (0, 0, gray.shape[1], gray.shape[0])
    best = None
    for step in (None, .04, .02):
        steps = SCALES if step is None else (best.scale - step, best.scale + step)
        for ratio in steps:
            tw, th = round(w*ratio), round(h*ratio)
            patch = cv2.resize(marker.patch, (tw, th))
            rect = (round(x - tw/2)-7, round(y - th/2)-7, tw+14, th+14)
            score, box = peak(gray, patch, intersect(bounds, rect))
            if box and (best is None or score > best.score):
                best = Match(marker, box[0]+tw/2, box[1]+th/2, ratio, score)
        if best is None or best.score < .75 or best.score > .987:
            break
    return best


def _consistent(matches):
    # Combine only controls from the same sample scene, at distinct locations.
    # Back aliases, shared check marks and duplicated template variants count once.
    kept = []
    for match in sorted(matches, key=lambda m: -m.score):
        x, y = match.x, match.y
        if any(m.marker.name == match.marker.name or
               (abs(m.x-x) < 55 and abs(m.y-y) < 45) for m in kept):
            continue
        if kept and abs(match.scale - median(m.scale for m in kept)) > .065:
            continue
        kept.append(match)
    return kept


def _fit(matches, width, height):
    # Infer scale more precisely when separated controls also agree on distance.
    scale = median(m.scale for m in matches)
    slopes = []
    for a in matches:
        for b in matches:
            dx = a.marker.cx - b.marker.cx
            if dx > 110 and abs((a.x-b.x)/dx - scale) < .035:
                slopes.append((a.x-b.x)/dx)
    if slopes:
        scale = median(slopes)
    else:
        # A title and arrow in the same column constrain vertical scale much
        # better than the rounded width of a small patch. Only use their
        # separation when consistent with one uniformly scaled panel.
        slopes = [(a.y - b.y) / (a.marker.cy - b.marker.cy)
                  for a in matches for b in matches
                  if a.marker.cy - b.marker.cy > 400]
        if slopes and abs(median(slopes) - scale) <= .018:
            scale = median(slopes)
    scale = round(scale, 5)
    if not .80 <= scale <= 1.20:
        return None
    left = median(m.x - scale*m.marker.cx for m in matches)
    if abs(left + (scale-1)*WIDTH/2) > 80:
        return None
    if any(abs(m.x - scale*m.marker.cx - left) > 18 for m in matches):
        return None
    # A phone can pin the header and footer to different safe insets. Group
    # consistent vertical offsets and put interpolation BETWEEN whole controls.
    groups = []
    for m in sorted(matches, key=lambda a: a.marker.cy):
        dy = m.y - scale*m.marker.cy
        if not groups or abs(median(groups[-1][2])-dy) > 14:
            if groups and (m.marker.top <= groups[-1][1] or dy < median(groups[-1][2])):
                return None
            groups.append([m.marker.top, m.marker.bottom, [dy]])
        else:
            groups[-1][0] = min(groups[-1][0], m.marker.top)
            groups[-1][1] = max(groups[-1][1], m.marker.bottom)
            groups[-1][2].append(dy)
    if len(groups) > 3:
        return None
    xs, shifts = [], []
    for start, end, values in groups:
        xs.extend((start, end))
        shifts.extend((median(values),)*2)
    factor = width / WIDTH
    columns = ((np.arange(WIDTH)+.5)*scale + left)*factor - .5
    rows = np.arange(HEIGHT)+.5
    rows = (rows*scale + np.interp(rows, xs, shifts))*factor - .5
    return RegisteredView(width, height, columns.astype('f'), rows.astype('f'))


def _matches(gray, tiny, markers, factor):
    gh = len(gray)
    area = (0, 0, tiny.shape[1], tiny.shape[0])
    candidates = []
    for m in markers:
        if m.wide:
            region = area
        else:
            # Common shapes are useful for geometry near their usual position
            # only. Their position never decides which action to take.
            y = round(m.cy * gh / HEIGHT)
            pad = abs(gh - HEIGHT)//2 + 150
            region = intersect(area, ((m.cx-145)//STEP, (y-pad)//STEP, 290//STEP, 2*pad//STEP))
        patch = m.small if factor == 1 else cv2.resize(m.small, None, fx=factor, fy=factor)
        strength, box = peak(tiny, patch, region)
        if box and strength >= .59:
            candidates.append((strength, m, box))
    for _, m, (x, y, tw, th) in sorted(candidates, key=lambda a: -a[0])[:36]:
        hit = _refine(gray, m, (x+tw/2)*STEP, (y+th/2)*gh/len(tiny))
        if hit and hit.score >= .88:
            yield hit


def register(frame, markers):
    """Locate distinctive landmarks across the full visible frame, without cutting it."""
    h, w = frame.shape[:2]
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    if w != WIDTH:
        gray = cv2.resize(gray, (WIDTH, round(h*WIDTH/w)), interpolation=cv2.INTER_AREA)
    gh = len(gray)
    tiny = cv2.resize(gray, (WIDTH//STEP, round(gh/STEP)), interpolation=cv2.INTER_AREA)
    groups = {}
    for factor in (1, .84, 1.16):
        # A second pass is worthwhile only for distinctive anchors or a scene
        # that has already contributed a verified patch. Stop at the first
        # geometry confirmed independently by the regular template probes.
        subset = markers if factor == 1 else [m for m in markers if m.wide or m.scene in groups]
        changed = set()
        for hit in _matches(gray, tiny, subset, factor):
            group = groups.setdefault(hit.marker.scene, {})
            old = group.get(hit.marker.name)
            if not old or old.score < hit.score:
                group[hit.marker.name] = hit
                changed.add(hit.marker.scene)
        proposals = [_consistent(groups[name].values()) for name in sorted(changed)]
        for matches in sorted(proposals, key=lambda g: -sum(m.score for m in g)):
            if len(matches) < 2:
                continue
            view = _fit(matches, w, h)
            if view is not None:
                yield view
