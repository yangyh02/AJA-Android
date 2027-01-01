"""Phone-only adapter for the three models used by AJA."""

from pathlib import Path

import numpy as np


def native():
    from java import jclass

    return jclass("io.github.yangyh02.aja.NativeOrt")


def run(path, batch, *, text=False):
    data = np.ascontiguousarray(batch, dtype="<f4")
    if data.ndim != 4 or not data.size:
        raise ValueError("无效的图像批次")
    try:
        result = native().run(str(path), data.tobytes(), *data.shape, text)
    except Exception as exc:
        raise ValueError("模型推理失败 · " + Path(path).name) from exc
    values = np.frombuffer(bytes(result), dtype="<f4")
    if not np.isfinite(values).all():
        raise ValueError("模型返回了无效数值")
    return values


class Net:
    """Only the setInput and forward calls used by the two desktop classifiers."""

    def __init__(self, path):
        self.path = Path(path)
        self.batch = None
        if not self.path.is_file():
            raise FileNotFoundError(path)

    def setInput(self, batch):
        self.batch = batch

    def forward(self):
        batch, self.batch = self.batch, None
        if batch is None:
            raise ValueError("请先设置模型输入")
        if self.path.name == "warehouse_rim.onnx":
            return run(self.path, batch).reshape(1, 1)
        side = batch.shape[-1] // 16
        return run(self.path, batch).reshape(len(batch), 48, side, side)
