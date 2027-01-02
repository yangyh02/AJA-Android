"""Home and workshop controls on the normalized game screen."""

from pathlib import Path
import json
import re
import cv2
import numpy as np
from recognition import (
    Hit,
    Observation,
    DISMISS,
    EXIT,
    crop,
    match_template,
    read_image,
)

WISH = "愿望单"
CRAFT = {"锻造工坊": "开始锻造", "厨房": "开始烹饪", "炼金工坊": "开始炼金"}
RAW = ("冶炼", "精炼", "加工")
SHORT = "资源不足"
ENOUGH = "已足够提交"
HALO = "光环助手"
OPTIONS = "光环设置"
ATLAS = (
    Path(__file__).resolve().parents[1]
    / "resources/scenes/d922a2c3003e4bcbbef1797f53e4a923"
)


class HomeVision:
    def __init__(self):
        self.data = {}
        self.progress_cache = None
        self.reader = None
        if ATLAS.is_dir():
            for entry in json.loads((ATLAS / "labels.json").read_text("utf8"))["items"]:
                self.data[entry["name"]] = (
                    entry["box"],
                    read_image(ATLAS / entry["file"]),
                )

    def hit(self, f, key, area=None, threshold=0.86, name=None):
        if key not in self.data:
            return None
        (x, y, w, h), pic = self.data[key]
        if area is None:
            left, top = max(0, x - 8), max(0, y - 8)
            area = (left, top, min(720, x + w + 8) - left, min(1280, y + h + 8) - top)
        score, box = match_template(f, pic, area)
        if score >= threshold:
            return Hit(name or key, score, threshold, box, ("操作按钮",))

    def text(self, img):
        if self.reader is None:
            from rapidocr_onnxruntime import RapidOCR

            self.reader = RapidOCR(
                use_text_det=False, use_angle_cls=False
            ).text_recognizer
        result = self.reader([img])[0]
        if not result or result[0][1] < 0.60:
            return ""
        return result[0][0].strip().replace(" ", "")

    def hourglass(self, f):
        glass = self.hit(f, "沙漏", threshold=.77)
        if glass or "沙漏" not in self.data:
            return glass
        # The sparkle moves over the base. Match the quieter upper half.
        (x, y, w, h), icon = self.data["沙漏"]
        score, box = match_template(f, icon[:32, 4:-4], (x-4, y-8, w+8, 48))
        if box and score >= .85:
            return Hit("沙漏", score, .85, (box[0]-4, box[1], w, h), ("操作按钮",))

    def free_mark(self, f):
        # A diamond excludes the whole action, including during a price transition.
        if self.hit(f, "付费钻石", threshold=.77):
            return 0
        return self.hit(f, "免费标志", threshold=.84)

    def free_hourglass(self, f):
        """Return 0 for a diamond, None for an unreadable price. Never infer free from absence."""
        if f.shape[:2] != (1280,720):
            return None
        mark = self.free_mark(f)
        if not mark:
            return mark
        if self.hit(f,"免费三次",threshold=.96):
            return 3
        x, y, w, h = mark.box
        for area in ((x-5, y-8, 37, 23), (x-6, y-10, 45, 27)):
            value = self.text(crop(f, area))
            if re.fullmatch(r"[xX×][123]", value):
                return int(value[1])
        # A one-character OCR result has a maximum raw score of 0.5.
        # Keep the separately verified x, require two matching digit crops.
        digits = []
        for margin in (0, 1):
            patch = crop(f, (x+w+margin, y-7, 17-2*margin, 23))
            value, score = self.reader([patch])[0][0]
            value = value.strip()
            if value not in ("1", "2", "3") or score < .40:
                return None
            digits.append(value)
        if digits[0] == digits[1]:
            return int(digits[0])
        return None

    def same_free_hourglass(self, before, after):
        """Recheck the free marker, price and icon immediately before Android taps."""
        if before.shape != after.shape or after.shape[:2] != (1280, 720):
            return False
        mark = self.free_mark(after)
        if not mark or not self.hourglass(after):
            return False
        x, y, w, h = mark.box
        # Ignore sparks at the far left of the plaque. Keep the complete xN
        # and the icon's core, even when the surrounding animation is bright.
        price = np.s_[y-9:y+h+2, x-6:x+w+21]
        core = np.s_[913:946,612:665]
        return (cv2.norm(before[price], after[price], cv2.NORM_INF) <= 12
                and cv2.absdiff(before[core], after[core]).mean() < 16)

    def speed(self, f):
        if self.hit(f, "满速", threshold=0.97):
            return 15.0
        s = self.text(f[540:620, 250:470])
        m = re.fullmatch(r"[Xx×]?([0-9]{1,2}(?:[.,][0-9]+)?)", s)
        if m:
            value = float(m[1].replace(",", "."))
            if 0 < value <= 15:
                return value
        return None

    def bubble(self, f):
        # Edge labels are narrow. The round control may be anywhere on the screen.
        for x in (0, 640):
            hit = self.hit(f, "光环贴边", (x, 0, 80, 1280), 0.91)
            if hit:
                return hit
        if "光环球" not in self.data:
            return None
        small = cv2.resize(f, (360, 640), interpolation=cv2.INTER_AREA)
        tpl = cv2.resize(self.data["光环球"][1], (35, 38), interpolation=cv2.INTER_AREA)
        score, (x, y, _, _) = match_template(small, tpl, (0, 0, 360, 640))
        if score >= 0.74:
            left, top = max(0, x * 2 - 5), max(0, y * 2 - 5)
            return self.hit(
                f, "光环球", (left, top, min(82, 720 - left), min(88, 1280 - top)), 0.80
            )
        return None

    def halo_controls(self, f, pending=False):
        """A modal owns the frame even if the game title/button is still visible."""
        if self.hit(f, HALO) and (settings := self.hit(f, "设置")):
            return HALO, settings, None
        # An opaque white sheet spans the screen. Both bands are empty on
        # the settings sheet, independent of the game or the edge toggle.
        if min(cv2.mean(f[414:506:5, 60:660:5])[:3]) < 239:
            return None, None, None
        lower = min(cv2.mean(f[818:921:5, 60:660:5])[:3]) >= 239
        title = self.hit(f, "功能设置", (78, 300, 215, 116), .67)
        back = self.hit(f, "返回光环", (18, 296, 100, 120), .79)
        if not lower or not (title or back):
            return (OPTIONS if pending else None), None, None
        # Android fonts differ from MuMu. Match just the symbol, then
        # verify the title/arrow independently before returning a target.
        hide = None
        if "隐藏图标" in self.data:
            (x, y, w, _), picture = self.data["隐藏图标"]
            icon = picture[:round(w * .77)]
            score, box = match_template(f, icon, (x - 36, y - 52, w + 72, icon.shape[0] + 104))
            if score >= .90 and (title or (pending and back)):
                hide = Hit("隐藏图标", score, .90, box, ("操作按钮",))
        if (title and back) or hide or pending:
            return OPTIONS, hide, back
        return None, None, None

    def panel(self, f):
        return self.halo_controls(f)[0]

    def inspect(self, f, *, chase_result=False):
        if f.shape[:2] != (1280, 720) or not self.data:
            return None

        def page(name, *hits):
            data = [h for h in hits if h]
            return Observation(
                name, [(name, len(data), min(h.score for h in data))], data, []
            )

        def dismiss(hit, title):
            hint = Hit(DISMISS, hit.score, hit.threshold, hit.box, ("操作按钮",))
            return Observation(
                None, [], [hint], [], dismiss_hint=hint, context_note=title
            )

        match = lambda *a, **kw: self.hit(f, *a, **kw)
        start = match("马上启程", threshold=0.92)
        if start:
            return dismiss(start, "马上启程")
        if match("赛季战区") and match("战区分组"):
            # Tap the dark margin below the modal, never a visible menu item.
            return dismiss(
                Hit(DISMISS, 1, 0.9, (316, 1045, 88, 44), ("操作按钮",)), "战区分组"
            )
        for key, anchor in (("厅堂首次关闭", "新赛季养成"), ("招募关闭", "招募开启")):
            hint = match(key, threshold=0.91)
            if hint and match(anchor):
                return dismiss(hint, key)
        chase = match("迷梦追猎")
        if chase:
            return page(
                "迷梦追猎", chase, match("五连追猎"), match("追猎退出", name=EXIT)
            )
        form = match("迷梦追猎布阵")
        if form:
            return page(
                "迷梦追猎布阵",
                form,
                match("跳过战斗"),
                match("追猎布阵退出", name=EXIT),
            )
        stats = match("追猎统计") if chase_result else None
        if stats and (close := match("追猎关闭", name=EXIT)):
            return page("迷梦追猎战斗结束", stats, close)
        short = match(SHORT, (145, 370, 430, 300))
        if short:
            return page(SHORT, short, match("前往", (527, 565, 138, 320)))
        enough = match("库存已足够")
        if enough:
            return page(ENOUGH, enough, match("前往愿望单"))
        title = match("愿望单标题")
        if title and match("愿望单需求", (84, 485, 244, 240)):
            # The numerator is earned progress. The denominator changes after claims.
            done = match("愿望完成", threshold=0.91)
            reward = match("奖励宝箱")
            seventy = match("进度七十", (66, 96, 52, 28), 0.93)
            # A red/orange full bar is necessary for a 70-point claim.
            # Always exclude the denominator from the template search.
            if not done and reward and not seventy and f[106, 145, 2] > 195:
                digits = f[97:122, 58:150]
                cached = self.progress_cache
                if cached is None or not np.array_equal(cached[0], digits):
                    self.progress_cache = (digits.copy(), self.text(digits))
                if re.match(r"70[/／]", self.progress_cache[1]):
                    seventy = Hit("进度七十", 1, 0.9, (65, 98, 82, 24), ("状态",))
            claim = (
                Hit("领取奖励", 1, 0.9, reward.box, ("操作按钮",))
                if seventy and reward
                else None
            )
            return page(
                WISH,
                title,
                done,
                claim,
                match("一键选择", (300, 960, 245, 184)),
                match("交付", (327, 960, 170, 184)),
                match("愿望退出", name=EXIT),
            )
        if match("获得材料") and match("材料减号"):
            for name in RAW:
                make = match(name)
                if make:
                    # Find the green-bordered quantity thumb, including nonzero values.
                    band = f[1015:1099, 102:539]
                    b, g, r = cv2.split(band.astype(np.int16))
                    mask = ((g - r > 26) & (g - b > 22) & (g > 95)).astype(np.uint8)
                    contours = cv2.findContours(
                        mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE
                    )[0]
                    thumb = None
                    for c in contours:
                        x, y, w, h = cv2.boundingRect(c)
                        if 54 <= w <= 108 and 36 <= h <= 66:
                            thumb = Hit(
                                "数量滑块",
                                1,
                                0.9,
                                (x + 102, y + 1015, w, h),
                                ("操作按钮",),
                            )
                            break
                    return page(
                        name,
                        make,
                        thumb,
                        match("零数量", threshold=0.95),
                        match("材料退出", name=EXIT),
                    )
        for name, action in CRAFT.items():
            title = match(name)
            if not title:
                continue
            make = match(action)
            b, g, r = cv2.mean(f[1090:1155, 166:225])[:3]
            auto = match("自动开启" if g - r > 20 and g - b > 20 else "自动未开")
            return page(
                name,
                title,
                make,
                match("工坊退出", (0, 1100, 148, 180), name=EXIT),
                auto,
                *(match(k, threshold=0.84) for k in ("倍率-1", "倍率-5", "倍率-10")),
            )
        return None


class HaloSetup:
    """Run on the existing game frames. Do not grant access to any other app."""

    def __init__(self, target):
        self.target = target
        self.done = False
        self.next_scan = self.wait = self.attempts = self.tries = 0
        self.last = None
        self.pending_until = 0
        self.clear_since = None
        self.settings_tries = self.hide_tries = 0

    def step(self, vision, f, now):
        if self.done or f is None or f.shape[:2] != (1280, 720) or not vision.data:
            return None
        if now < self.wait:
            return False
        pending = self.last in ("设置", "隐藏图标")
        panel, target, back = vision.halo_controls(f, pending)
        if not panel:
            if pending:
                # Wait out the transition. Missing one frame of the sheet
                # must not permit a tap on the login button beneath it.
                if self.clear_since is None:
                    self.clear_since = now
                    return False
                if now - self.clear_since < .25 or now < self.pending_until:
                    return False
            if now < self.next_scan:
                return None
            self.next_scan = now + 1.5
            hit = vision.bubble(f)
            if not hit:
                self.done = self.last == "隐藏图标"
                self.last = None
                return None
            if self.tries >= 3:
                raise RuntimeError("未能展开光环助手，请手动隐藏图标后重试")
            return hit
        self.clear_since = None
        if panel == OPTIONS:
            if not pending:
                # Started with the sheet already open. Verify the configured
                # speed on the main panel before hiding the helper.
                return back or False
            if self.hide_tries >= 3:
                raise RuntimeError("光环设置仍在前台，请手动隐藏图标后重试")
            return target or False
        state = max(
            (vision.hit(f, k, threshold=-1) for k in ("已开启", "已关闭")),
            key=lambda h: h.score,
        )
        if state.score < 0.94:
            return False
        if state.name == "已关闭":
            return state
        current = vision.speed(f)
        if current is None:
            return False
        if current == self.target:
            if self.settings_tries >= 3:
                raise RuntimeError("光环设置未打开，请手动隐藏图标后重试")
            return target or False
        return vision.hit(f, "加速" if current < self.target else "减速") or False

    def sent(self, hit, now):
        self.last = hit.name
        self.tries += int(hit.name in ("光环球", "光环贴边"))
        self.settings_tries += int(hit.name == "设置")
        self.hide_tries += int(hit.name == "隐藏图标")
        self.attempts += 1
        if self.attempts > 45:
            raise RuntimeError("光环倍速未稳定，请检查助手界面")
        self.wait = now + (
            0.85 if hit.name in ("设置", "隐藏图标", "光环球", "光环贴边") else 0.32
        )
        self.next_scan = self.wait
        self.clear_since = None
        self.pending_until = now + (2.5 if hit.name == "设置" else .85)
