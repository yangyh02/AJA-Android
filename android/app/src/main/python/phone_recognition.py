"""Android entry point. Keep the same task API and evidence rules as the desktop."""

import cv2
import weakref
from dataclasses import replace

if __package__:  # Desktop imports the engine as a package.
    from recognition import *
    from recognition import Recognizer as DesktopRecognizer
    from .phone_layout import content, landmarks, register
    from .phone_hall import hall_view
else:  # APK entry point, exported under the name recognition.
    from desktop_recognition import *
    from desktop_recognition import Recognizer as DesktopRecognizer
    from phone_layout import content, landmarks, register
    from phone_hall import hall_view
from merlin.screen import HEIGHT, WIDTH, ScreenMapper, Viewport
from merlin.search import Pyramid, intersect, nearby, peak


FAIL = "战斗结束-失败"
MENU = "目录"
FAIL_TITLE = "战斗结束失败"
MAIL_STATES = ("阅读全部", "已经领取全部")
SIZE = WIDTH, HEIGHT
TOP_SEAM, _, _, BOTTOM_SEAM = Viewport().bands
# These are non-clickable labels, scoped by scene (the menu's "邮件" is a
# different, actionable element). A weak label needs TWO strong controls.
CORROBORATED_LABELS = {(MAIL, MAIL), (MAIL, "已经领取全部"), (FAIL, FAIL_TITLE)}
PANELS = {FAIL: (FAIL_TITLE, ("再次挑战",)), FRIENDS: ("好友", ("赠礼已完成", "一键赠礼并收取"))}


class PhoneScreenMapper(ScreenMapper):
    """Choose a mapping before any gesture. These gray hints never authorize a tap."""

    def __init__(self, examples):
        super().__init__(examples)
        self.landmarks = tuple(landmarks(examples))
        self.last_fit = None
        self.panel = None
        self.panels = {}
        for scene, size, items in examples:
            if size == SIZE and scene in PANELS:
                self.panels[scene] = {
                    i["name"]: (i, roles, t, cv2.resize(cv2.cvtColor(t, cv2.COLOR_BGR2GRAY),
                                None, fx=.25, fy=.25, interpolation=cv2.INTER_AREA))
                    for i, roles, t in items if t is not None
                }

    def _panel_view(self, frame):
        """Locate independent header and footer controls before reusing a combat layout."""
        h, w = frame.shape[:2]
        extra = round(h * WIDTH / w) - HEIGHT
        if w < 540 or extra < 0 or h / w > 2.5:
            return None
        tiny = cv2.resize(cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY),
                          (WIDTH//4, round((HEIGHT+extra)/4)), interpolation=cv2.INTER_AREA)
        bounds = (0, 0, tiny.shape[1], tiny.shape[0])
        for scene, entries in self.panels.items():
            title, states = PANELS[scene]
            guesses = {}
            for name in (title, EXIT, *states):
                if name not in entries:
                    continue
                item, _, _, patch = entries[name]
                x, y, tw, th = item["box"]
                offset = 0 if name == title else extra
                rect = ((x-48)//4, (y+offset-155)//4, (tw+96)//4, (th+310)//4)
                quality, pos = peak(tiny, patch, intersect(bounds, rect))
                if pos and quality >= .58:
                    guesses[name] = (4*pos[0], 4*pos[1]-offset, tw, th)
                elif name in (title, EXIT):
                    break
            if title not in guesses or EXIT not in guesses or not guesses.keys() & set(states):
                continue
            head = guesses[title]
            upper = max(TOP_SEAM, head[1]+head[3]+10)
            lower = min(BOTTOM_SEAM, min(b[1] for n,b in guesses.items() if n != title)-10)
            if upper+32 >= lower:
                continue
            view = Viewport(0, 0, w, h, extra, (upper, upper+16, lower-16, lower))
            image = view.image(frame)
            hits = []
            for name, guess in guesses.items():
                item, roles, template, _ = entries[name]
                threshold = max(item["threshold"], .85 if name == title else .90)
                score, box = peak(image, template, intersect(item["roi"], nearby(guess, 8)))
                if box and score >= threshold and cv2.absdiff(crop(image, box), template).mean() < 28:
                    hits.append(Hit(name, score, threshold, box, roles))
            names = {hit.name for hit in hits}
            if {title, EXIT} <= names and len(names & set(states)) == 1:
                self.panel = weakref.ref(image), scene, hits
                return image, view
        return None

    def _support(self, image):
        gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
        matches = super()._evidence(gray)
        points = []
        for (x, y), (score, _, _) in sorted(matches.items(), key=lambda p: -p[1][0]):
            if score < .89 or any(abs(x-a) <= 2 and abs(y-b) <= 2 for a,b,_ in points):
                continue
            points.append((x, y, score))
        return sum(s for _, _, s in points[:6])

    def prepare_fixed(self, frame):
        """The app's own display already has the exact reference dimensions."""
        self.last_fit = self.panel = None
        return self._panel_view(frame) or (frame, Viewport())

    def prepare(self, frame):
        h, w = frame.shape[:2]
        self.panel = None
        panel = self._panel_view(frame)
        if panel is not None:
            self.last_fit = None
            return panel
        hall = hall_view(frame)
        if hall is not None:
            self.last_fit = None
            return hall.image(frame), hall
        if self.last_fit is not None and (w, h) == (self.last_fit.width, self.last_fit.height):
            # Reuse only geometry, never last frame's scene, buttons or actions.
            cached = self.last_fit.image(frame)
            if self._support(cached) >= 1.85:
                return cached, self.last_fit
        self.last_fit = None
        bounds = content(frame)
        if bounds:
            x, y, cw, ch = bounds
            self._aligned = False
            cropped, view = super().prepare(frame[y:y+ch, x:x+cw])
            if self._support(cropped) >= 1.80:
                return cropped, replace(view, left=x+view.left, top=y+view.top)
        self._aligned = False
        image, view = super().prepare(frame)
        support = self._support(image)
        if support >= 1.85:
            return image, view
        for candidate in register(frame, self.landmarks):
            aligned = candidate.image(frame)
            if self._support(aligned) >= max(1.80, support+.08):
                self.last_fit = candidate
                return aligned, candidate
        return image, view

    def score(self, image):
        found = self._evidence(cv2.cvtColor(image, cv2.COLOR_BGR2GRAY))
        # A high-quality match on opposite edges rules out a differently
        # stretched viewport. Several nearby copies of Back are one clue.
        upper = any(s >= 0.95 and end < HEIGHT // 3 for s, _, end in found.values())
        lower = any(s >= 0.95 and top > HEIGHT * 2 // 3 for s, top, _ in found.values())
        return self._score(found) + (6 if upper and lower else 0)

    def _evidence(self, gray, offset=0, *, edges=False):
        found = super()._evidence(gray, offset, edges=edges)
        # The shared mapper scores stretched and centered layouts first. Do
        # not let a loose edge search overrule their precise aligned matches.
        if not edges:
            if self._score(found) >= 1.5:
                self._aligned = True
            return found
        # Several labels for one footer can fill the evidence budget while the
        # title is still missing. Its inset can put the bottom of the title
        # inside the compression band. Check the other edge before choosing
        # the bands, even if the stretched layout also scored well.
        strict = self._aligned or len(found) >= 4
        strong_top = any(s >= 0.90 and end < HEIGHT // 2 for s, _, end in found.values())
        strong_bottom = any(s >= 0.90 and top > HEIGHT // 2 for s, top, _ in found.values())
        if strict and not (strong_top or strong_bottom):
            return found
        # A notch and the gesture bar shift opposing edges independently. The
        # desktop's +/-4 px probes can otherwise select a squashed full frame.
        # Do not let an edge marker also count as a centered marker.
        radius = min(158 if strict else 88, offset // 2 - 6)
        if radius <= 4:
            return found
        small = cv2.resize(gray, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA)
        for x, y, patch, top, end in self.markers:
            h, w = patch.shape
            key = ((x + w // 2) // 24, (y + h // 2) // 24)
            if key in found or w < 32 or h < 20:
                continue
            if strict:
                if end < HEIGHT // 2:
                    if not strong_bottom or end + radius < TOP_SEAM:
                        continue
                elif not strong_top or top - radius > BOTTOM_SEAM:
                    continue
            row = y if end < HEIGHT // 2 else y + offset
            roi = intersect((x - 36, row - radius, w + 72, h + 2 * radius),
                            (0, 0, gray.shape[1], gray.shape[0]))
            coarse = cv2.resize(patch, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA)
            score, pos = peak(small, coarse, tuple(n // 2 for n in roi))
            if score < 0.79 or not pos:
                continue
            guess = (2 * pos[0], 2 * pos[1], w, h)
            quality, box = peak(gray, patch, intersect(roi, nearby(guess, 3)))
            if box and quality >= (0.91 if strict else 0.82):
                # Keep the entire shifted button on its side of the seam.
                dy = box[1] - row
                found[key] = (quality, max(0, top + dy), min(HEIGHT, end + dy))
        return found


class Recognizer(DesktopRecognizer):
    """Recover controls displaced by the phone's safe insets after normal probing."""

    def clear_probes(self):
        self._pixels = None
        self._previous = {}
        self._collect = None
        self._unchanged = False

    def observe(self, frame, *args, **kwargs):
        # One reusable normalized buffer (2.64 MiB). Overlapping search
        # regions would otherwise retain many copies of the same pixels.
        if frame.shape != (HEIGHT, WIDTH, 3) or frame.dtype != "uint8":
            self.clear_probes()
            return super().observe(frame, *args, **kwargs)
        self._unchanged = (self._pixels is not None and
                           cv2.norm(frame, self._pixels, cv2.NORM_INF) == 0)
        self._collect = {}
        try:
            result = super().observe(frame, *args, **kwargs)
            if self._pixels is None:
                self._pixels = frame.copy()
            elif not self._unchanged:
                self._pixels[:] = frame
            self._previous = self._collect
            return result
        finally:
            self._collect = None

    def _probe(self, frame, item, roles, template):
        # Only reuse a raw peak for exactly the same immutable template,
        # search bounds and every BGR pixel. Never cache Hit or Observation.
        if self._collect is None:
            return super()._probe(frame, item, roles, template)
        area = probe_area(item)
        key = id(template), area
        old = self._previous.get(key)
        if old is not None and old[0] is template and (self._unchanged or
                cv2.norm(crop(frame, area), crop(self._pixels, area), cv2.NORM_INF) == 0):
            _, score, box = old
        else:
            score, box = match_template(frame, template, area)
        if len(self._collect) < 256:
            self._collect[key] = template, score, box
        return Hit(item["name"], score, item["threshold"], box, roles)

    def _match_scene(self, frame, search, scene, elements, expected, rescue):
        matches = super()._match_scene(frame, search, scene, elements, expected, rescue)
        if scene != LINEUP or frame.shape[1::-1] != SIZE:
            return matches
        visible = {name for name, h in matches.items() if h.accepted}
        if "阵容筛选标题" not in visible or "只显示已拥有阵容已开启" not in visible:
            return matches
        # The arrow may overlap a floating widget and button decoration can
        # change. Require the intact glyphs in the correct area and color.
        for item, roles, template in elements:
            name = item["name"]
            if name not in ("一键采用", "下一阵容") or matches[name].accepted:
                continue
            x, y, w, h = item["box"]
            tw, th = (38, 53) if name == "下一阵容" else (160, 50)
            if w < tw or h < th:
                continue
            dx, dy = (w-tw)//2, (h-th)//2
            core = template[dy:dy+th, dx:dx+tw]
            area = intersect(item["roi"], nearby((x+dx, y+dy, tw, th), 46))
            score, point = peak(frame, core, area)
            threshold = max(.92, matches[name].threshold)
            if not point or score < threshold or cv2.absdiff(crop(frame, point), core).mean() > 24:
                continue
            box = point[0]-dx, point[1]-dy, w, h
            if intersect(box, (0, 0, WIDTH, HEIGHT)) == box:
                matches[name] = Hit(name, score, threshold, box, roles)
        return matches

    def __init__(self, *args, **kwargs):
        self.clear_probes()
        super().__init__(*args, **kwargs)
        self.screen = PhoneScreenMapper(self.examples)
        self.phone_entries = {
            scene: {item["name"]: (item, roles, t) for item, roles, t in entries
                    if t is not None}
            for scene, size, entries in self.examples if size == SIZE
            and scene in (MAIL, FAIL, MENU, "家园")
        }

    def _scene(self, frame, *args, **kwargs):
        # Use only the exact frame which passed all three color checks. Keep
        # the shared loading, overlay and navigation checks in observe().
        panel = self.screen.panel
        if panel and panel[0]() is frame:
            _, scene, hits = panel
            score = sum(h.score for h in hits) / len(hits)
            return Observation(scene, [(scene, len(hits), score)], list(hits), [])
        obs = super()._scene(frame, *args, **kwargs)
        if frame.shape[1::-1] != SIZE or obs.context_note or obs.dismiss_hint:
            return obs
        if obs.scene in self.phone_entries:
            return self._recover(frame, obs.scene, obs) or obs
        if obs.scene or obs.candidates or kwargs.get("rescue"):
            return obs
        only = kwargs.get("only")
        expected = kwargs.get("expected", ())
        # Unknown pages may use familiar buttons. A unique title and an
        # independent matching control are both mandatory for recovery.
        for scene in sorted(self.phone_entries, key=lambda name: name not in expected):
            if only is None or scene in only:
                recovered = self._recover(frame, scene)
                if recovered:
                    return recovered
        return obs

    def _recover(self, frame, scene, obs=None):
        entries = self.phone_entries[scene]
        hits = {h.name: h for h in obs.elements if h.accepted} if obs else {}
        search = Pyramid(frame)

        def locate(name):
            if name in hits:
                return True
            if name not in entries:
                return False
            spec, roles, template = entries[name]
            threshold = max(spec["threshold"], 0.90 if name in EXIT_CONTROLS else 0.85)
            roi = intersect(spec["roi"], nearby(spec["box"], 158))
            # A uniformly scaled title supplies a cheap size proposal for the
            # footer. The control must still pass its own full-color check.
            score, box = -1.0, None
            anchor = next((n for n in (FAIL_TITLE, MAIL, WORLD)
                           if n in hits and n in entries and hits[n].box), None)
            if anchor:
                factor = hits[anchor].box[2] / entries[anchor][0]["box"][2]
                if 0.86 <= factor <= 1.14 and abs(factor - 1) >= 0.02:
                    candidate = cv2.resize(template, None, fx=factor, fy=factor)
                    score, box = peak(frame, candidate, intersect(roi, nearby(spec["box"], 90)))
            if score < 0.64:
                score, box = search.locate(template, roi, spec["box"], threshold, wide=False)
            if score < 0.64:
                score, box = search.locate(template, roi, spec["box"], threshold)
            # Titles can be moved independently by game updates. Expand only
            # the non-actionable title, and only after a plausible footer.
            # Keep a menu entry named "邮件" confined to the menu.
            if (score < .75 and (scene, name) in {(MAIL, MAIL), (FAIL, FAIL_TITLE)}
                    and "操作按钮" not in roles):
                controls = MAIL_STATES if scene == MAIL else ("再次挑战",)
                if any(locate(c) for c in controls):
                    wide = (0, 0, WIDTH, HEIGHT)
                    full_score, full_box = search.locate(template, wide, spec["box"], threshold)
                    if full_score > score:
                        roi, score, box = wide, full_score, full_box
            if box and 0.64 <= score < threshold:
                # Long headings are sensitive even to a 2% scale error. Refine
                # only the strongest location; never lower the color threshold.
                x, y, w, h = box
                for scale in (0.98, 1.02):
                    tw, th = round(w * scale), round(h * scale)
                    guess = (x + (w - tw) // 2, y + (h - th) // 2, tw, th)
                    candidate = cv2.resize(template, (tw, th))
                    s, b = peak(frame, candidate, intersect(roi, nearby(guess, 9)))
                    if s > score:
                        score, box = s, b
                    if score >= threshold:
                        break
            # Always try to improve the alignment first. Do not change the
            # broad matcher or lower a threshold a user explicitly raised.
            if (scene, name) in CORROBORATED_LABELS and threshold == 0.85 and score < threshold:
                threshold = 0.75 if name in (MAIL, FAIL_TITLE) else 0.80
            if box and score >= threshold:
                # NCC alone also accepts a dimmed button behind an overlay.
                expected = cv2.resize(template, box[2:])
                if sum(cv2.mean(cv2.absdiff(crop(frame, box), expected))[:3]) > 3 * 38:
                    return False
                hits[name] = Hit(name, score, threshold, box, roles)
                return True
            return False

        if scene == MAIL:
            if not locate(MAIL):
                return None
            if not (hits.keys() & set(MAIL_STATES) or any(locate(name) for name in MAIL_STATES)):
                return None
            if not locate("返回"):
                return None
        elif scene == FAIL:
            if not locate(FAIL_TITLE):
                return None
            locate("再次挑战")
            locate(EXIT)
            if "再次挑战" not in hits and EXIT not in hits:
                return None
        elif scene == MENU:
            if not locate(MAIL) or not (locate("社交") or locate("背包")):
                return None
            locate("返回")
        else:
            if not obs and not (locate(WORLD) and locate("愿望单")):
                return None
            for name in (MENU, DIRECTORY, "英雄厅堂"):
                locate(name)
            if not hits.keys() & {MENU, DIRECTORY, "英雄厅堂"}:
                return None
        # A weak title or gray state may only corroborate this exact layout.
        # Neither two weak hits nor a repeated generic arrow count as support.
        weak = {n for n, h in hits.items() if h.score < 0.85 and
                (scene, n) in CORROBORATED_LABELS}
        if weak:
            minimum = .95 if any(hits[n].score < .80 for n in weak) else .90
            strong = {n for n, h in hits.items() if h.score >= minimum}
            if scene == MAIL:
                states = hits.keys() & set(MAIL_STATES)
                if len(states) != 1 or len(weak) != 1 or not (
                    ({MAIL, "返回"} | states) - weak <= strong
                ):
                    return None
            elif not {"再次挑战", EXIT} <= strong:
                return None
        if obs:
            obs.elements = [h for h in obs.elements if h.name not in hits] + list(hits.values())
            return obs
        mean = sum(h.score for h in hits.values()) / len(hits)
        return Observation(scene, [(scene, len(hits), mean)], list(hits.values()), [])
