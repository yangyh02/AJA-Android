"""Phone transport for the shared task loops. No subprocess or ADB connection."""
from pathlib import Path
import struct
import time
import weakref

import cv2
import numpy as np
from merlin.overlay import EDGE_HINT, EdgeRecovery, verify_edge

ROOT = Path(__file__).resolve().parents[1] / "dataset"
ADB = Path("android")
RECHECK_MS = 2100  # Leave room for dispatch before Java's 2500 ms hard stop.
RECHECK_LIMIT = 4
DISMISS_ACTIONS = {"通用关闭提示", "点击空白处关闭", "点击空白关闭", "点击屏幕退出"}


def sample_ms(scene, dismiss, misses):
    """Time between captures. An accepted gesture overrides the next read."""
    if dismiss and dismiss.name != "通用返回":
        return 200
    if not scene or dismiss:
        return min(1500, 500 + 250 * misses)
    if scene == "加载过场":
        return 1000
    if scene in ("战斗中", "战斗中（无自动）", "迷梦战斗中"):
        return 800
    if scene.startswith("通关阵容"):
        return 200
    return 300


class LandscapeError(ValueError):
    pass


def detect(adb):
    return "android"


def for_task(control, adb, serial):
    return control.device


def _dismiss_label(label):
    # Daily and recovery use the control name, push wraps it in the action.
    action = label.partition(" · ")[2].split(" ", 1)[0]
    return action in DISMISS_ACTIONS or (
        action.startswith("退出（") and action.endswith("）") and action[3:-1] in DISMISS_ACTIONS
    )


def _same_dismiss(before, after):
    """Check the previously recognized text at exactly its original location."""
    h, w = before.shape[:2]
    if w < 80 or h < 12:
        return False
    # Ignore the animated ornaments. Removing the local background and
    # normalizing each third preserves strokes as the hint pulses in opacity.
    cx, cy = w//2, h//2
    dx, dy = min(cx, 78), min(cy, 13)
    def strokes(image):
        gray = cv2.cvtColor(image[cy-dy:cy+dy, cx-dx:cx+dx], cv2.COLOR_BGR2GRAY)
        gray = gray.astype(np.float32)
        return np.array_split(gray - cv2.GaussianBlur(gray, (9, 9), 2), 3, axis=1)

    for a, b in zip(strokes(before), strokes(after)):
        if min(a.std(), b.std()) < 4 or cv2.matchTemplate(a, b, cv2.TM_CCOEFF_NORMED)[0, 0] < .93:
            return False
    return True


def _same_page(diff):
    if max(cv2.mean(diff)[:3]) > 3:
        return False
    stable = cv2.inRange(diff, (0, 0, 0), (20, 20, 20))
    return cv2.countNonZero(stable) >= .98 * stable.size


def _same_target(before, after, box, label):
    """Only an unchanged control on a stable screen can reuse the decision.

    Exits may have small animated decorations elsewhere. For other actions
    (including swipes and purchases), even a small changed number matters.
    """
    if before.shape != after.shape:
        return False
    diff = cv2.absdiff(before, after)
    if box is None:
        return cv2.norm(diff, cv2.NORM_INF) <= 12
    x, y, w, h = map(int, box)
    height, width = diff.shape[:2]
    if w <= 0 or h <= 0 or x < 0 or y < 0 or x+w > width or y+h > height:
        return False
    if _dismiss_label(label):
        area = np.s_[y:y+h, x:x+w]
        return _same_page(diff) and _same_dismiss(before[area], after[area])
    region = np.s_[max(0, y-10):y+h+10, max(0, x-10):x+w+10]
    if cv2.norm(diff[region], cv2.NORM_INF) > 12:
        return False
    if cv2.meanStdDev(after[region])[1].max() < 4:
        return False
    action = label.partition(" · ")[2].split("（", 1)[0].split(" ", 1)[0]
    # In the guild hall the particles alone can change over 2% of a frame.
    # This exception is limited to a known hall sign or a lower-left return.
    # The arrow/sign plus its margins above must be unchanged in both cases.
    hall_back = (
        (label.startswith("公会内 · 退出") or label.startswith("未知页面 · 通用返回"))
        and x + w <= 160 and y >= 1126
    )
    if (height, width) == (1280, 720) and (hall_back or label.startswith("公会内 · 狩猎悬赏")):
        # Require two unchanged, nonblank controls as independent evidence.
        if max(cv2.mean(diff)[:3]) > 3:
            return False
        for area in (np.s_[1060:1147,490:595], np.s_[1176:1268,510:570]):
            if cv2.norm(diff[area], cv2.NORM_INF) > 20 or cv2.meanStdDev(after[area])[1].max() < 8:
                return False
        return (diff.max(axis=2) > 20).mean() <= .05
    if action not in {"退出", "返回", "通用返回"}:
        return cv2.norm(diff, cv2.NORM_INF) <= 12
    return _same_page(diff)


class AdbDevice:
    """Compatibility name for the original task API. Receives a single-use session."""
    def __init__(self, bridge):
        self.bridge = bridge
        self.edge_recovery = EdgeRecovery()
        self.virtual = getattr(bridge, "isVirtualScreen", lambda: False)()
        self.progress = None
        self.next_diagnostic = 0
        self.hidden = 0
        self.last_layout = None
        self.layout_log_at = 0
        self._reference = None
        self._skips = 0
        self.generation = None
        self.interval_ms = 300

    def read(self, vision):
        # Last frame's gesture is finished. Optional OCR cannot age the next tap.
        if self.progress:
            self.progress.flush()
        self._reference = None
        if self.generation is not None and not self.bridge.awaitSample(self.generation, self.interval_ms):
            return None
        frame = self.bridge.frame()
        if frame is None:
            return None
        self.received = time.monotonic()
        raw = bytes(frame)
        self.w, self.h, generation = struct.unpack_from("<iiq", raw)
        if generation != self.generation:
            self._skips = 0
            self.hidden = 0
            self.interval_ms = 300
            if hasattr(vision, "clear_probes"):
                vision.clear_probes()
            self.last_layout = None
            self.layout_log_at = 0
            if hasattr(vision.screen, "last_fit"):
                vision.screen.last_fit = None
        self.generation = generation
        if self.w < 540 or not 1.25 <= self.h / self.w <= 2.5:
            raise LandscapeError("请将游戏切回全屏竖屏")
        image = np.frombuffer(raw, np.uint8, offset=16).reshape(self.h, self.w, 4)
        bgr = cv2.cvtColor(image, cv2.COLOR_RGBA2BGR)
        if self.virtual and (self.w, self.h) == (720, 1280) and self.hidden < 2:
            result, self.view = vision.screen.prepare_fixed(bgr)
        else:
            result, self.view = vision.screen.prepare(bgr)
        # The task already owns this frame. Do not keep it alive across tasks.
        self._reference = weakref.ref(result)
        self.captured = time.monotonic()
        self._describe_layout()
        return result

    def _describe_layout(self):
        if self.captured < self.layout_log_at:
            return
        view = self.view
        if hasattr(view, "cols"):
            sx = float(view.cols[-1] - view.cols[0]) / (len(view.cols)-1)
            x, y = round(float(view.cols[0])), round(float(view.rows[0]))
            text = f"多点定位 · 相对屏宽缩放 {sx * 720 / self.w:.0%} · 左上偏移 ({x},{y})"
        else:
            mode = "上下贴边" if view.extra else (
                "等比" if abs(view.width * 1280 / 720 - view.height) <= 2 else "整屏拉伸"
            )
            sx, sy = view.width / 720, view.height / (1280 + view.extra)
            text = f"{mode} · 映射倍率 {sx:.2f}×{sy:.2f} · 左上偏移 ({view.left},{view.top})"
        message = f"识别画面 {self.w}×{self.h} · {text}"
        if message != self.last_layout:
            self.last_layout = message
            self.layout_log_at = self.captured + 4
            self.bridge.report(message)

    def diagnose(self, obs, result):
        self.interval_ms = sample_ms(obs.scene, getattr(obs, "dismiss_hint", None), self.hidden)
        if self.progress and not obs.dismiss_hint:
            self.progress.sample(obs.scene, result, self.generation)
        if obs.scene or (obs.dismiss_hint and obs.dismiss_hint.name != "通用返回"):
            self.hidden = 0
            return
        self.hidden += 1
        now = time.monotonic()
        if self.hidden < 2 or now < self.next_diagnostic:
            return
        self.next_diagnostic = now + 6
        gray = cv2.cvtColor(result[::6, ::6], cv2.COLOR_BGR2GRAY)
        top = sorted((h for h in obs.elements if h.name != "通用返回"), key=lambda h: -h.score)[:2]
        hits = "、".join(f"{h.name} {h.score:.0%}" for h in top)
        quality = "未收到有效游戏图像" if gray.std() < 5 else "场景不明"
        self.bridge.report(f"{quality} · {self.w}×{self.h} · 亮度 {gray.mean():.0f} ± {gray.std():.0f}"
                           f" · 画面适配 {self.captured-self.received:.2f} 秒 · 匹配 {now-self.captured:.2f} 秒 {hits}")

    def point(self, x, y):
        u, v = self.view.point(int(x), int(y))
        return (u + 0.5) / self.w, (v + 0.5) / self.h

    def reset_rejections(self):
        self._skips=0
        self.bridge.resetRejections()

    def _skip(self, label, reason):
        self._skips += 1
        self.bridge.report(f"未提交 · {label} · {reason} · 重新识别 {self._skips}/{RECHECK_LIMIT}")
        if self._skips >= RECHECK_LIMIT:
            raise RuntimeError(f"连续 {RECHECK_LIMIT} 次无法用新画面确认操作，停止当前任务")
        return False

    def _submit(self, start, end, duration, label, box=None):
        reference, self._reference = self._reference, None
        if reference is None:
            return False
        token = self.generation
        age = self.bridge.frameAge(token)
        if age < 0:
            return False
        free_tap = label.startswith("挂机关卡 · 免费快速挂机")
        flip_tap = label.startswith("任务-翻翻乐 · 翻牌")
        edge_tap = EDGE_HINT in label
        if age >= RECHECK_MS or free_tap or flip_tap or edge_tap or _dismiss_label(label):
            before = reference()
            if before is None:
                return self._skip(label, "原画面已释放")
            fresh = self.bridge.refreshFrame(token)
            if fresh is None:
                if self.bridge.frameAge(token) < 0:
                    return False
                return self._skip(label, "窗口变化或无法取得新画面")
            raw = bytes(fresh)
            if (len(raw) != 16 + 4*self.w*self.h
                    or struct.unpack_from("<iiq", raw) != (self.w, self.h, token)):
                return self._skip(label, "画面尺寸或会话已变化")
            rgba = np.frombuffer(raw, np.uint8, offset=16).reshape(self.h, self.w, 4)
            # Use the exact previous mapping. Refitting here could hide a moved button.
            after = self.view.image(cv2.cvtColor(rgba, cv2.COLOR_RGBA2BGR))
            if edge_tap:
                # A blank margin has no template texture. Recheck the whole
                # panel and the chosen patch, even on the fastest devices.
                unchanged = verify_edge(before, after, box, self.edge_recovery.reference)
                if not unchanged:
                    self.edge_recovery.interrupt()
                    self.bridge.report("弹窗或外围空白已变化，已取消点击，重新识别")
                    return False
            elif flip_tap:
                # Recheck the footer, even on fast devices. A card event can
                # cover the board between scene recognition and dispatch.
                unchanged = (before.shape == after.shape and before.shape[:2] == (1280,720)
                             and cv2.mean(after[1030:1110,160:560])[1] >= 143
                             and cv2.absdiff(before[1030:1117,240:480],after[1030:1117,240:480]).mean() < 9
                             and cv2.absdiff(before[947:973,288:456],after[947:973,288:456]).mean() < 8)
            elif free_tap:
                # Keep the icon and the entire price row. Ignore sparks around the chest.
                unchanged = before.shape == after.shape and before.shape[:2] == (1280,720) and cv2.norm(
                    before[973:996,585:660],after[973:996,585:660],cv2.NORM_INF) <= 12 and cv2.absdiff(
                    before[908:962,609:671],after[908:962,609:671]).mean()<12
            else:
                unchanged = _same_target(before, after, box, label)
            fresh_age = self.bridge.frameAge(token)
            if fresh_age < 0:
                return False
            if fresh_age >= RECHECK_MS:
                return self._skip(label, f"新画面复核超时 {fresh_age} ms")
            if not unchanged:
                return self._skip(label, "画面或目标已变化")
            label += f" · 新画面已核对 {fresh_age} ms"
        self._skips = 0
        sent = self.bridge.gesture(token, *start, *end, duration, label)
        if sent:
            self.interval_ms = 200
            self.hidden = 0
        return sent

    def tap(self, box, *, label="点击"):
        x, y, w, h = box
        point = self.point(x + w // 2, y + h // 2)
        return self._submit(point, point, 0, label, box)

    def swipe(self, x, y, u, v, duration, *, label="滑动"):
        return self._submit(self.point(x, y), self.point(u, v), int(duration), label)
