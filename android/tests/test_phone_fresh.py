"""Replay slow Android recognition, with no device or foreground permissions."""
from pathlib import Path
import struct
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from android.app.src.main.python.phone_device import AdbDevice, RECHECK_LIMIT, RECHECK_MS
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

    def draw_dismiss(self, age=2700):
        self.image[:] = (54, 34, 25)
        self.image[480:1190, 55:665] = (210, 230, 240)
        box = (230, 1170, 260, 40)
        self.caption = self.image[1330:1370, 230:490]
        cv2.putText(self.caption, "TAP TO EXIT", (53, 28), cv2.FONT_HERSHEY_SIMPLEX,
                    .83, (114, 110, 107), 2, cv2.LINE_AA)
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.bridge.frameAge.side_effect = [age, 15]
        return box

    def test_dismiss_pulsing_text_and_particles(self):
        for label, box in (
            ("未知弹窗 · 通用关闭提示", (282, 1179, 156, 22)),
            ("未知弹窗 · 退出（通用关闭提示）  连续失败 2", (222, 1168, 276, 45)),
            ("未知页面 · 通用关闭提示 · 异常恢复", (230, 1170, 260, 40)),
        ):
            self.draw_dismiss()
            self.image[340:360, 501:520] = 255
            self.caption[:, 1:15] = 155
            self.caption[:, 45:-45] = cv2.convertScaleAbs(self.caption[:, 45:-45], alpha=1.7)
            self.bridge.refreshFrame.return_value = encode(self.image)
            self.assertTrue(self.dev.tap(box, label=label))
        self.assertEqual(self.bridge.refreshFrame.call_count, 3)
        self.assertEqual(self.bridge.gesture.call_count, 3)

    def test_dismiss_rejects_missing_changed_or_moved_text_even_on_fast_frames(self):
        for mode in ("gone", "changed", "moved"):
            box = self.draw_dismiss(25)
            if mode == "gone":
                self.caption[:] = (54, 34, 25)
            elif mode == "changed":
                self.caption[:, 90:116] = (54, 34, 25)
            else:
                self.caption[:] = np.roll(self.caption, 4, axis=0)
            self.bridge.refreshFrame.return_value = encode(self.image)
            self.assertFalse(self.dev.tap(box, label="未知弹窗 · 通用关闭提示"))
        self.assertEqual(self.bridge.refreshFrame.call_count, 3)
        self.bridge.gesture.assert_not_called()

    def test_dismiss_does_not_transfer_to_another_scene_or_action(self):
        box = self.draw_dismiss()
        self.image[490:890, 92:590] = 53
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.dev.tap(box, label="未知弹窗 · 退出（通用关闭提示）  连续失败 2"))
        box = self.draw_dismiss()
        self.image[245:253, 70:90] = 215
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.dev.tap(box, label="购票 · 确认 · 通用关闭提示"))
        self.bridge.gesture.assert_not_called()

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

    def test_last_resort_corner_rechecked_after_a_control_appears(self):
        self.image[:] = (42, 28, 22)
        for x in range(160, 560, 16):
            self.image[360:1230, x:x+4] = 250
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.bridge.frameAge.side_effect = [5, 10, 5, 10]
        box = self.dev.edge_recovery.locate(self.frame)
        self.assertTrue(self.dev.edge_recovery.corner)
        label = "未知弹窗 · " + EDGE_HINT + " · 边角空白"
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertTrue(self.dev.tap(box, label=label))
        self.image[180:200, 20:40] = 240
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.assertFalse(self.dev.tap(box, label=label))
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
        from merlin.home import HomeVision
        self.vision.home = HomeVision()
        for key in ("沙漏","免费三次"):
            (x,y,w,h), patch = self.vision.home.data[key]
            self.image[160+y:160+y+h,x:x+w] = patch
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.assertEqual(self.vision.home.free_hourglass(self.frame), 3)
        self.image[160 + 983, 632] = 0
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25, 55]
        self.assertFalse(self.dev.tap((609,909,62,53), label="挂机关卡 · 免费快速挂机"))
        self.bridge.refreshFrame.assert_called_once_with(7)
        self.bridge.gesture.assert_not_called()

    def test_free_price_ignores_glow_but_vetoes_diamond(self):
        from merlin.home import HomeVision
        self.vision.home = HomeVision()
        for key in ("沙漏","免费三次"):
            (x,y,w,h), patch = self.vision.home.data[key]
            self.image[160+y:160+y+h,x:x+w] = patch
        self.bridge.frame.return_value = encode(self.image)
        self.frame = self.dev.read(self.vision)
        self.image[160+976:160+994,591:600] = (80,245,255)
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25,55]
        self.assertTrue(self.dev.tap((609,909,62,53), label="挂机关卡 · 免费快速挂机"))
        self.frame = self.dev.read(self.vision)
        (x,y,w,h), diamond = self.vision.home.data["付费钻石"]
        self.image[160+y:160+y+h,x:x+w] = diamond
        self.bridge.refreshFrame.return_value = encode(self.image)
        self.bridge.frameAge.side_effect = [25,55]
        self.assertFalse(self.dev.tap((609,909,62,53), label="挂机关卡 · 免费快速挂机"))
        self.bridge.gesture.assert_called_once()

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
