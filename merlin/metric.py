"""CPU retrieval with MobileNet features. Independent of the training runtime."""

from pathlib import Path
import numpy as np
import cv2

OUT = Path(__file__).resolve().parents[1] / "dataset" / "hero_metric"
ENCODER = Path(__file__).resolve().parent / "models" / "hero_encoder.onnx"


def portrait(card):
    # Keep hair, eyes and the lower face. Avoid the level text and frame.
    scaled = cv2.resize(card, (128, 176), interpolation=cv2.INTER_LINEAR)
    return scaled[36:132, 16:112, ::-1].copy()


def inputs(images):
    x = np.stack(images).astype(np.float32) / 255
    x = (x - np.float32([0.485, 0.456, 0.406])) / np.float32([0.229, 0.224, 0.225])
    return np.ascontiguousarray(x.transpose(0, 3, 1, 2))


def unit(x):
    return x / np.maximum(np.linalg.norm(x, axis=1, keepdims=True), 1e-8)


class LocalAlignment:
    """Lab 192px branch. Only the central window is expanded for the full bank."""

    def __init__(self, codes, names):
        if codes.shape != (len(names), 12, 12, 48) or codes.dtype != np.int8 or len(names) < 2:
            raise ValueError("局部角色库格式错误")
        self.codes = codes
        self.labels, self.index = np.unique(names, return_inverse=True)
        self.index = self.index.ravel()
        y, x = np.mgrid[:10, :10]
        self.weights = np.exp(-.5*((x-4.5)**2 + (y-4.5)**2)/3.6**2).astype(np.float32)
        self.center = self.window(codes, 1, 1)

    def window(self, a, dy, dx):
        patch = a[:, dy:dy+10, dx:dx+10, :] * self.weights[None, :, :, None]
        return np.ascontiguousarray(unit(patch.reshape(len(a), -1)))

    def rank(self, features):
        maps = features.transpose(0, 2, 3, 1).copy()
        maps -= maps.mean((1, 2), keepdims=True)
        windows = np.vstack([self.window(maps, y, x) for y in range(3) for x in range(3)])
        forward = cv2.gemm(windows, self.center, 1, None, 0, flags=cv2.GEMM_2_T)
        forward = forward.reshape(9, len(maps), -1).max(0)
        result = []
        for i, row in enumerate(forward):
            # Reverse alignment only for the strongest candidates. Include
            # the runner-up class even when one class dominates the gallery.
            order = (-row).argsort()
            candidates = order[:32]
            other = order[self.index[order] != self.index[order[0]]]
            if other.size and other[0] not in candidates:
                candidates = np.append(candidates, other[0])
            bank = self.codes[candidates]
            reverse = np.full(len(bank), -1, np.float32)
            query = windows[4*len(maps)+i]
            for dy in range(3):
                for dx in range(3):
                    sim = np.einsum("ij,j->i", self.window(bank, dy, dx), query)
                    np.maximum(reverse, sim, out=reverse)
            scores = np.full(len(self.labels), -1, np.float32)
            np.maximum.at(scores, self.index[candidates], .5*(row[candidates]+reverse))
            result.append([(str(self.labels[j]), float(scores[j])) for j in (-scores).argsort()[:2]])
        return result


MODES = ("按需复核", "双路对照", "仅轮廓")


def needs_review(ranks):
    if len(ranks) < 2:
        return True
    return ranks[0][1] < 0.85 or ranks[0][1] - ranks[1][1] < 0.02


def recommend(shape, neural):
    """Return a tentative name or None. Never compare unlike scores directly."""
    if not needs_review(shape):
        return shape[0][0]
    if not neural or len(neural) < 2:
        return None
    name, score = neural[0]
    if score >= 0.40 and score - neural[1][1] >= 0.08:
        return name
    if name == shape[0][0] and score >= 0.32:
        return name
    return None


class MetricClassifier:
    """Frozen spatial descriptor with optional ArcFace projection for experiments."""

    def __init__(self, folder=OUT, arc=False, gallery=None):
        path = folder / "encoder.onnx"
        if folder == OUT and (not path.is_file() or (gallery is not None and ENCODER.is_file())):
            path = ENCODER
        data = np.frombuffer(path.read_bytes(), dtype=np.uint8)
        self.net = cv2.dnn.readNetFromONNX(data)
        self.local = None
        with np.load(gallery or folder / "gallery.npz", allow_pickle=False) as bank:
            self.mean = bank["mean"]
            self.projection = bank["projection"] if arc else None
            raw = bank["raw"]
            names = bank["names"]
            if not arc and "local_codes" in bank:
                self.local = LocalAlignment(bank["local_codes"], bank["local_names"])
        if (
            raw.shape != (names.size, 1728)
            or not names.size
            or self.mean.shape != (1728,)
            or not np.isfinite(raw).all()
            or not np.isfinite(self.mean).all()
        ):
            raise ValueError("网络特征库不匹配")
        self.labels, idx = np.unique(names, return_inverse=True)
        self.index = idx.ravel()
        if self.local and not np.array_equal(self.local.labels, self.labels):
            raise ValueError("局部角色库的名单不一致")
        self.gallery = self.transform(raw)

    def transform(self, x):
        z = x - self.mean
        if self.projection is not None:
            z = z @ self.projection.T
        return np.ascontiguousarray(unit(z), dtype=np.float32)

    def rank_batch(self, cards):
        if not cards:
            return []
        if self.local is not None:
            out = []
            for off in range(0, len(cards), 5):
                batch = [cv2.resize(portrait(c), (192, 192)) for c in cards[off:off+5]]
                self.net.setInput(inputs(batch))
                out.extend(self.local.rank(self.net.forward()))
            return out
        self.net.setInput(inputs([portrait(c) for c in cards]))
        v = self.transform(self.net.forward().reshape(len(cards), -1))
        sim = cv2.gemm(v, self.gallery, 1, None, 0, flags=cv2.GEMM_2_T)
        ranked = []
        for row in sim:
            scores = np.full(len(self.labels), -np.inf)
            np.maximum.at(scores, self.index, row)
            ranked.append(
                [
                    (str(self.labels[i]), float(scores[i]))
                    for i in (-scores).argsort()[:2]
                ]
            )
        return ranked
