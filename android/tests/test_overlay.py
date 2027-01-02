"""Synthetic game frames only. No personal screenshots or emulator needed."""
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from merlin.overlay import EDGE_HINT, edge_target, verify_edge
from navigation import Navigator, TransitionGuard
from recognition import AUTO_BATTLE, BACK_HINT, DISMISS, EXIT, Hit, Observation


class EdgeTest(unittest.TestCase):
    def setUp(self):
        self.panel = np.full((1280, 720, 3), 38, dtype=np.uint8)
        self.panel[240:1080, 20:700] = 229
        self.panel[976:1060, 453:672] = 9  # dark ranking button
        self.panel[1130:1270, 10:170] = 19
        self.vision = Mock()
        self.nav = Navigator("邮件")

    def see(self, scene=None, **kw):
        self.vision.observe.return_value = Observation(scene, [], [], [], **kw)
        return self.nav.observe(self.vision, self.panel)

    def test_darker_outside_only(self):
        box, _ = edge_target(self.panel)
        x, y = box[:2]
        self.assertTrue(x < 130 and y > 1170)
        self.assertTrue(verify_edge(self.panel, self.panel, box))
        self.assertFalse(verify_edge(self.panel, self.panel, (532, 1000, 4, 4)))
        self.panel[1130:1270, 10:170] = (15, 10, 76)
        self.assertNotEqual(edge_target(self.panel)[0], box)

    def test_reject_blank_bars_and_text(self):
        for value in (0, 32, 225):
            self.assertIsNone(edge_target(np.full_like(self.panel, value)))
        self.assertIsNone(edge_target(self.panel[120:]))
        self.panel[::20, :] = 245
        self.assertIsNone(edge_target(self.panel))

    def test_native_and_context_always_win(self):
        for name in (DISMISS, BACK_HINT):
            native = Hit(name, 1, .8, (65, 1170, 10, 10), ("操作按钮",))
            self.assertIs(self.see(dismiss_hint=native).dismiss_hint, native)
        self.assertIsNone(self.see(context_note="等待切换").dismiss_hint)
        self.assertIsNone(self.see("家园").dismiss_hint)
        self.assertIsNone(self.see(AUTO_BATTLE).dismiss_hint)
        self.assertIsNone(self.see().dismiss_hint)
        self.nav.submitted(self.see("竞技场"), "开始挑战")
        self.assertIsNone(self.see().dismiss_hint)

    def test_stable_then_stop_on_change_and_resume(self):
        guard = TransitionGuard()
        first = self.see()
        self.assertEqual(first.dismiss_hint.name, EDGE_HINT)
        self.assertIsNone(guard.overlay_action(first, 1))
        self.panel[310:570, 120:530] = 41
        self.assertIsNone(self.see().dismiss_hint)
        guard.last_box = None  # a missing hint clears daily task stability
        self.assertIsNone(guard.overlay_action(self.see(), 3))
        second = self.see()
        self.assertEqual(guard.overlay_action(second, 4), EXIT)
        self.nav.submitted(second, EXIT, 4)
        guard.sent(4)
        self.panel[310:570, 120:530] = 229
        self.assertIsNone(self.see().dismiss_hint)
        self.assertTrue(self.nav.resuming)
        self.see("家园")
        self.assertIn("继续邮件", self.nav.route_note)
        self.assertFalse(self.nav.resuming)

    def test_unchanged_panel_tries_distinct_margins_then_stops(self):
        guard = TransitionGuard()
        points = []
        for t in (0, 5, 10):
            self.assertIsNone(guard.overlay_action(self.see(), t))
            second = self.see()
            self.assertEqual(guard.overlay_action(second, t + 1), EXIT)
            x, y, _, _ = second.dismiss_hint.box
            self.assertTrue(all((x-a)**2 + (y-b)**2 >= 200**2 for a, b in points))
            points.append((x, y))
            self.nav.submitted(second, EXIT, t + 1)
            guard.sent(t + 1)
            self.assertIsNone(guard.overlay_action(self.see(), t + 2))
        self.assertLess(points[1][1], 640)
        self.assertIsNone(self.see().dismiss_hint)
        # Starting the next queued task does not reset a stuck popup.
        old = self.nav
        self.nav = Navigator("好友列表")
        self.nav.edges = old.edges
        self.assertIsNone(self.see().dismiss_hint)
        self.nav.submitted(self.see("家园"), "目录")
        self.assertEqual(self.see().dismiss_hint.name, EDGE_HINT)


if __name__ == "__main__":
    unittest.main()
