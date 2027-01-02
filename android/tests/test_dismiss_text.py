"""Pulse the bundled close prompt on a blank canvas, without game captures."""
from pathlib import Path
import sys
import unittest

import cv2
import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from recognition import DISMISS, EXIT, Hit, Observation, Recognizer
from navigation import TransitionGuard


class DismissTextTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.vision = Recognizer(ROOT / "dataset", ROOT / "templates")
        t = next(t for _, item, t, _ in cls.vision.dismiss_templates
                 if item["name"] == "点击空白处关闭" and t.shape[1] >= 215)
        h, w = t.shape
        cls.letters = t[h//2-11:h//2+11, w//2-78:w//2+78].astype(float)

    def find(self, noise, missing=None, y=1120):
        canvas = np.full((1280, 720), 30, np.uint8)
        text = canvas[y:y+22, 282:438]
        jitter = np.random.default_rng(23).normal(0, noise, text.shape)
        text[:] = np.clip(30 + .5 * (self.letters - self.letters.mean()) + jitter, 0, 255)
        if missing is not None:
            text[:, missing*52:(missing+1)*52] = 30
        return self.vision.find_dismiss(cv2.cvtColor(canvas, cv2.COLOR_GRAY2BGR), (720, 1280))

    def test_dim_footer_without_ornaments(self):
        hit = self.find(14)
        self.assertEqual(hit.name, DISMISS)
        self.assertEqual(hit.threshold, .80)
        self.assertTrue(.80 <= hit.score < .85)
        self.assertEqual(hit.box, (282, 1120, 156, 22))
        self.assertIsNone(self.find(15))

    def test_partial_phrase_and_non_footer_do_not_match(self):
        for part in range(3):
            with self.subTest(part=part):
                self.assertIsNone(self.find(0, missing=part))
        self.assertIsNone(self.find(8, y=240))

    def test_pulsing_hint_needs_a_stable_center(self):
        guard = TransitionGuard()
        def observe(hit, now):
            obs = Observation(None, [], [hit], [], dismiss_hint=hit)
            return guard.overlay_action(obs, now)
        strip = Hit(DISMISS, .96, .90, (222, 1109, 276, 45), ("操作按钮",))
        self.assertIsNone(observe(strip, 1))
        self.assertEqual(observe(self.find(13), 2), EXIT)
        self.assertIsNone(observe(self.find(13, y=1090), 3))
