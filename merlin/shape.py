"""Lightweight portrait descriptors for training and the read-only monitor."""

from pathlib import Path

import cv2
import numpy as np

DATA = Path(__file__).resolve().parents[1] / "dataset"
LIVE_BANK = DATA / "hero_live.npz"


def active_bank():
    for bank in (LIVE_BANK, DATA / "glow_619" / "bank.npz"):
        if bank.is_file():
            return bank
    return DATA.parent / "resources" / "hero_live.npz"


def bloom(image, rng, sides):
    h, w = image.shape[:2]
    y, x = np.ogrid[:h, :w]
    alpha = np.zeros((h, w), np.float32)
    for right in sides:
        cx = rng.uniform(-0.08, 0.04)
        cy = rng.uniform(0.13, 0.4)
        dx = (1 - x / w if right else x / w) - cx
        dy = y / h - cy
        field = np.exp(
            -0.5
            * (
                (dx / rng.uniform(0.13, 0.28)) ** 2
                + (dy / rng.uniform(0.08, 0.22)) ** 2
            )
        )
        alpha = np.maximum(alpha, field * rng.uniform(0.5, 0.98))
    return np.uint8(image + (255 - image) * alpha[:, :, None])


def normalize(x):
    return x / np.maximum(np.linalg.norm(x, axis=-1, keepdims=True), 1e-8)


def shape_features(bgr):
    gray = cv2.cvtColor(
        cv2.resize(bgr, (64, 96), interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2GRAY
    )
    # Keep contours independent of color. Pool unsigned gradient orientations.
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1)
    mag, angle = cv2.cartToPolar(gx, gy)
    bins = angle * (8 / np.pi)
    delta = np.abs((bins[:, :, None] - np.arange(8, dtype=np.float32) + 4) % 8 - 4)
    hist = np.maximum(1 - delta, 0) * mag[:, :, None]
    return normalize(
        np.stack(
            [
                np.sqrt(
                    hist[y : y + 40, x : x + 42].reshape(8, 5, 7, 6, 8).sum((1, 3))
                ).flatten()
                for y in (22, 25, 28)
                for x in (9, 12, 15)
            ]
        )
    )


class ShapeClassifier:
    def __init__(
        self,
        path=Path(__file__).resolve().parents[1]
        / "dataset"
        / "hero_appearance"
        / "bank.npz",
    ):
        with np.load(path, allow_pickle=False) as data:
            self.names = data["names"]
            self.shapes = data["shapes"]
        if (
            self.shapes.ndim != 3
            or self.shapes.shape[2] != 448
            or not self.shapes.size
            or self.names.shape != (len(self.shapes),)
            or not np.isfinite(self.shapes).all()
        ):
            raise ValueError("轮廓特征库格式不匹配")
        self.labels, self.index = np.unique(self.names, return_inverse=True)
        self.index = self.index.ravel()

    def rank(self, card, limit=2):
        # The bank already includes nine shifts per reference. Query the center only.
        scores = (self.shapes @ shape_features(card)[4]).max(axis=1)
        best = np.full(len(self.labels), -np.inf)
        np.maximum.at(best, self.index, scores)
        return [
            (str(self.labels[i]), float(best[i])) for i in (-best).argsort()[:limit]
        ]

    def predict(self, bgr):
        return self.rank(bgr, 1)[0]
