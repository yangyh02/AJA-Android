"""Replay slow Android recognition, with no device or foreground permissions."""
from pathlib import Path
import struct
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from phone_device import AdbDevice, RECHECK_LIMIT, RECHECK_MS
from merlin.overlay import EDGE_HINT, edge_target


class View:
    left = top = extra = 0
    width, height = 720, 1280

    def image(self, bgr):
        # Simulate a cropped long display, verifying coordinates against the
        # same input mapping used for the original decision.
        return bgr[160:-160]

    def point(self, x, y):
        return x, y+160


def encode(bgr, token=7):
    return struct.pack("<iiq", bgr.shape[1], bgr.shape[0], token) + cv2.cvtColor(
        bgr, cv2.COLOR_BGR2RGBA).tobytes()


class FreshTest(unittest.TestCase):
    def setUp(self):
        self.image = np.full((1600, 720, 3), 120, np.uint8)
        self.box = (20, 1157, 92, 65)
        self.image[1330:1359, 35:70] = (18, 28, 40)
        self.bridge = Mock()
        self.bridge.frame.return_value = encode(self.image)
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [2700, 80]
        self.bridge.gesture.return_value = True
        self.dev = AdbDevice(self.bridge)
        self.view = View()
        self.vision = SimpleNamespace(screen=SimpleNamespace(
            prepare=lambda bgr: (self.view.image(bgr), self.view)))
        self.frame = self.dev.read(self.vision)

    def tap(self):
        return self.dev.tap(self.box, label="好友列表 · 退出")

    def edge_panel(self):
        self.image[:] = 37
        self.image[400:1240, 20:700] = 225
        self.image[1290:1430, 10:170] = 18
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.bridge.frameAge.side_effect = [5, 10]
        return edge_target(self.frame)[0]

    def test_edge_checks_fresh_frame_even_if_fast(self):
        box = self.edge_panel()
        self.image[190:207, 621:638] = 190  # spark on the opposite side
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertTrue(self.dev.tap(box, label="未知弹窗 · " + EDGE_HINT))
        self.bridge.refreshFrame.assert_called_once()
        self.bridge.gesture.assert_called_once()

    def test_edge_rejects_vanished_panel_or_new_target(self):
        for vanish in (False, True):
            box = self.edge_panel()
            x, y = box[:2]
            if vanish:
                self.image[:] = 35
            else:
                self.image[160+y:174+y, x:x+14] = 235
            self.bridge.refreshFrame.return_value = encode(self.image)
            self.assertFalse(self.dev.tap(box, label="未知弹窗 · " + EDGE_HINT))
        self.bridge.gesture.assert_not_called()

    def test_flip_rechecks_even_fast_frames_and_ignores_card_changes(self):
        self.image[1190:1277,160:560] = (75,165,85)
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.image[480:650,260:400] = 230
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25, 50]
        self.assertTrue(self.dev.tap((335,1112,44,8), label="任务-翻翻乐 · 翻牌"))
        self.bridge.refreshFrame.assert_called_once_with(7)
        self.bridge.gesture.assert_called_once()

    def test_flip_rejects_event_replacing_button(self):
        self.image[1190:1277,160:560] = (75,165,85)
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.image[1190:1277,160:560] = (229,234,237)
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25, 50]
        self.assertFalse(self.dev.tap((335,1112,44,8), label="任务-翻翻乐 · 翻牌"))
        self.bridge.gesture.assert_not_called()

    def test_free_price_changes_before_fast_tap(self):
        self.image[160 + 983, 632] = 0
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25, 55]
        self.assertFalse(self.dev.tap((609,909,62,53), label="挂机关卡 · 免费快速挂机"))
        self.bridge.refreshFrame.assert_called_once_with(7)
        self.bridge.gesture.assert_not_called()

    def test_gate_reset_between_jobs(self):
        self.dev._skips = RECHECK_LIMIT
        self.dev.reset_rejections()
        self.assertEqual(self.dev._skips, 0)
        self.bridge.resetRejections.assert_called_once()

    def test_fast_hit_needs_no_extra_frame(self):
        self.bridge.frameAge.side_effect = [RECHECK_MS-1]
        self.assertTrue(self.tap())
        self.bridge.refreshFrame.assert_not_called()
        self.bridge.gesture.assert_called_once()

    def test_fixed_layout_only_for_virtual_screen_and_recover_on_misses(self):
        self.bridge.isVirtualScreen.return_value = True
        self.bridge.frame.return_value = encode(self.image[:1280])
        device = AdbDevice(self.bridge)
        screen = Mock()
        screen.prepare_fixed.side_effect = screen.prepare.side_effect = lambda bgr: (bgr, self.view)
        vision = SimpleNamespace(screen=screen)
        unknown = SimpleNamespace(scene=None, dismiss_hint=SimpleNamespace(name="通用返回"), elements=[])
        for _ in range(2):
            device.diagnose(unknown, device.read(vision))
        self.assertEqual(screen.prepare_fixed.call_count, 2)
        self.assertFalse(screen.prepare.called)
        device.diagnose(SimpleNamespace(scene="邮件"), device.read(vision))
        self.assertEqual(screen.prepare.call_count, 1)
        device.read(vision)
        self.assertEqual(screen.prepare_fixed.call_count, 3)
        self.bridge.isVirtualScreen.return_value = False
        AdbDevice(self.bridge).read(vision)
        self.assertEqual(screen.prepare.call_count, 2)

    def test_slow_hit_reuses_only_one_verified_position(self):
        self.assertTrue(self.tap())
        self.assertFalse(self.tap())
        self.bridge.refreshFrame.assert_called_once_with(7)
        self.bridge.gesture.assert_called_once()
        token, x, y, u, v, duration, label = self.bridge.gesture.call_args.args
        self.assertEqual((token, duration), (7, 0))
        self.assertEqual((x, y), (u, v))
        self.assertAlmostEqual(x, 66.5/720)
        self.assertAlmostEqual(y, 1349.5/1600)
        self.assertIn("新画面已核对", label)

    def test_target_obscured_even_by_small_badge(self):
        self.image[1346:1353, 63:70] = 0
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.tap())
        self.bridge.gesture.assert_not_called()

    def test_same_arrow_after_scene_switch_does_not_allow_exit(self):
        self.image[200:1200, 60:550] = 155
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.tap())
        self.bridge.gesture.assert_not_called()

    def test_small_price_change_and_scroll_motion_are_rejected(self):
        self.image[330:340, 120:133] = 245
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.dev.tap(self.box, label="购票 · 确认"))
        self.frame = self.dev.read(self.vision)
        self.bridge.frameAge.side_effect = [2900, 86]
        self.assertFalse(self.dev.swipe(450, 820, 450, 380, 500))
        self.bridge.gesture.assert_not_called()

    def test_changed_token_shape_or_window_replans(self):
        for fresh in (encode(self.image, token=8), encode(self.image[8:]), None):
            self.frame = self.dev.read(self.vision)
            self.bridge.frameAge.side_effect = [3308, 15]
            self.bridge.refreshFrame.return_value = fresh
            self.assertFalse(self.tap())
        self.bridge.gesture.assert_not_called()

    def test_paused_stopped_or_old_refresh_never_uses_original_decision(self):
        for ages in ([-1], [2884, -1], [2800, 2501]):
            self.frame = self.dev.read(self.vision)
            self.bridge.frameAge.side_effect = ages
            self.assertFalse(self.tap())
        self.bridge.gesture.assert_not_called()

    def test_persistent_instability_stops(self):
        self.image[1330:1359, 35:70] = 230
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [2800, 93]*RECHECK_LIMIT
        for _ in range(RECHECK_LIMIT-1):
            self.frame = self.dev.read(self.vision)
            self.assertFalse(self.tap())
        self.frame = self.dev.read(self.vision)
        with self.assertRaisesRegex(RuntimeError, "连续"):
            self.tap()
        self.bridge.gesture.assert_not_called()


if __name__ == "__main__":
    unittest.main()
