"""PP-OCRv3 cropped text adapter for AJA's local Android runtime.

Match RapidOCR 1.2.3 preprocessing and confidence calibration. No text
detection or orientation model is required by the three game readers.
"""

from collections import OrderedDict
from functools import lru_cache
from pathlib import Path
from time import monotonic
import math

import cv2
import numpy as np
from onnxruntime import run


MODEL = Path(__file__).resolve().parent / "merlin/models/ch_PP-OCRv3_rec_infer.onnx"


@lru_cache(maxsize=1)
def alphabet():
    # This model's protobuf metadata ends with a UTF-8 character map. Read the
    # value directly, as the map contains a non-BMP character which can make
    # a JNI modified-UTF-8 conversion lossy on some Android runtimes.
    with MODEL.open("rb") as stream:
        stream.seek(-65536, 2)
        blob = stream.read()
    marker = b"\x0a\x09character\x12"
    offset = blob.rindex(marker) + len(marker)
    size = 0
    for shift in (0, 7, 14):
        byte = blob[offset]
        offset += 1
        size |= (byte & 127) << shift
        if byte < 128:
            break
    if size != len(blob) - offset:
        raise ValueError("文字识别模型缺少完整字典")
    characters = blob[offset:].decode("utf8").splitlines()
    if len(characters) != 6623:
        raise ValueError("文字识别模型的字典与版本不匹配")
    return ["", *characters, " "]


def decode(pairs):
    lookup = alphabet()
    last = 0
    word = []
    total = 0.0
    for code, score in pairs:
        code = int(code)
        if code and code != last:
            word.append(lookup[code])
            total += float(score)
        last = code
    # Desktop readers calibrate their thresholds with one extra blank.
    return "".join(word), total / (len(word) + 1)


class RapidOCR:
    CACHE_BYTES = 256 * 1024
    CACHE_ITEMS = 32

    def __init__(self, *, use_text_det=False, use_angle_cls=False):
        if use_text_det or use_angle_cls:
            raise ValueError("只支持已定位的文字区域")
        self._results = OrderedDict()
        self._bytes = 0

    def _remember(self, key, value):
        # Hold only immutable bytes of small crops, never a view of a frame
        # or tensors. The full padded width affects PP-OCR's output.
        while len(self._results) >= self.CACHE_ITEMS or self._bytes + len(key[-1]) > self.CACHE_BYTES:
            removed, _ = self._results.popitem(last=False)
            self._bytes -= len(removed[-1])
        self._results[key] = value
        self._bytes += len(key[-1])

    def text_recognizer(self, images):
        start = monotonic()
        if isinstance(images, np.ndarray):
            images = [images]
        output = [("", 0.0)] * len(images)
        ratios = [im.shape[1] / im.shape[0] if im.size else 0 for im in images]
        order = [i for i in np.argsort(ratios) if ratios[i] > 0]
        for offset in range(0, len(order), 6):
            ids = order[offset : offset + 6]
            width = int(48 * ratios[ids[-1]])
            if not 1 <= width <= 1024:
                continue
            missing = {}
            for i in ids:
                image = images[i]
                if image.nbytes > min(65536, self.CACHE_BYTES):
                    missing[i] = [i]
                    continue
                key = (width, image.shape, image.dtype.str, np.ascontiguousarray(image).tobytes())
                if key in self._results:
                    output[i] = self._results[key]
                    self._results.move_to_end(key)
                else:
                    missing.setdefault(key, []).append(i)
            if not missing:
                continue
            batch = np.zeros((len(missing), 3, 48, width), dtype=np.float32)
            for j, indices in enumerate(missing.values()):
                i = indices[0]
                w = min(math.ceil(48 * ratios[i]), width)
                resized = cv2.resize(images[i], (w, 48))
                normal = resized.transpose(2, 0, 1).astype(np.float32) / 255
                batch[j, :, :, :w] = (normal - 0.5) / 0.5
            pairs = run(MODEL, batch, text=True).reshape(len(missing), -1, 2)
            for (key, indices), sample in zip(missing.items(), pairs):
                value = decode(sample)
                if isinstance(key, tuple):
                    self._remember(key, value)
                for i in indices:
                    output[i] = value
        return output, monotonic() - start
