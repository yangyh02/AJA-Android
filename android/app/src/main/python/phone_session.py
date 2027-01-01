"""Use AJA's normal task scheduler and recognition, with a session-bound device."""
import gc
import json
import time
from pathlib import Path

import numpy as np
import cv2
cv2.setNumThreads(2)

from merlin import scheduler
from merlin.device import AdbDevice, ROOT
from merlin.tasks import routine
from recognition import Recognizer
from phone_progress import QueueProgress

# These two entries ship with the Android catalogue.
scheduler.TASKS.update(idle_rewards="挂机奖励", daily_rewards="每日任务")
scheduler.TITLES.update(scheduler.TASKS, arena="普通竞技场", flip="翻翻乐")

scheduler.CONFIG = ROOT.parents[1] / "config/scheduler.json"


class Flag:
    def __init__(self, probe):
        self.is_set = probe

    def wait(self, seconds):
        until = time.monotonic() + seconds
        while not self.is_set():
            left = until - time.monotonic()
            if left <= 0:
                return False
            time.sleep(min(0.08, left))
        return True


class MobileScheduler(scheduler.Scheduler):
    def __init__(self, bridge, options):
        self.bridge = bridge
        super().__init__()
        self.device = AdbDevice(bridge)
        self.paused = Flag(bridge.suspended)
        self.stopped = Flag(bridge.ended)
        self.status = "运行中"
        config = json.loads(str(options))
        chosen = {k: config[k] for k in ("failures", "skip_manual", "arena_opponent",
                  "hunt_level", "hunt_keep", "trial_refined", "flip_race", "dream_count", "chase_count", "halo_speed") if k in config}
        data = scheduler.with_queue(dict(self.settings, **chosen), config["queue"])
        if not data["queue"]:
            raise ValueError("任务清单为空")
        data.update(serial="android", adb="android", auto_launch=False)
        self.save(data)
        from merlin.home import HaloSetup
        self.halo_setup = HaloSetup(data["halo_speed"])
        if self.device.virtual:
            self.device.progress = QueueProgress(bridge, data["queue"], scheduler.TITLES)

    def command(self, action, data=None):
        if action == "pause":
            self.bridge.pauseForEvent()
            return
        return super().command(action, data)

    def queue_event(self, event, index, mode):
        if self.device.progress:
            self.device.progress.event(event, index, mode)

    def update_scene(self, scene):
        super().update_scene(scene)
        if self.device.progress:
            self.device.progress.scene(self.scene)

    def log(self, message, kind="任务"):
        self.bridge.report(str(message))

    def submit(self, epoch):
        return not self.stopped.is_set() and not self.paused.is_set() and epoch == self.epoch

    def execute(self):
        self.log("正在连接虚拟屏画面" if self.device.virtual else "等待游戏进入前台")
        while self.paused.is_set():
            if self.stopped.wait(.1):
                return
        routine.run_task(routine.LoginTask(self.log), self.settings, "android", self)
        if not self.stopped.is_set():
            self.log("开始执行清单")
            self.run_queue("android")


def run(bridge, options):
    try:
        controller=MobileScheduler(bridge, options)
        controller.execute()
        return controller.failure_summary() or "清单已完成"
    finally:
        gc.collect()


def selftest():
    """No capture, authorization, configuration changes or device inputs."""
    from merlin.metric import MetricClassifier
    from merlin.shape import ShapeClassifier, active_bank
    from merlin.warehouse_rim import RimClassifier
    from merlin.arena_price import TicketReader
    from rapidocr_onnxruntime import RapidOCR
    from navigation import Navigator
    from merlin.roster_data import read_roster
    assert set(scheduler.TASKS) == {"hunt", "front", "cycle", "arena", "scan", "mail", "friends", "trial", "flip", "dream", "wish", "chase", "idle_rewards", "daily_rewards"}
    vision = Recognizer(ROOT, ROOT.parent / "templates")
    if vision.warnings or not vision.examples:
        raise ValueError(str(vision.warnings) or "缺少场景模板")
    assert Navigator("迷梦追猎").path("家园","迷梦追猎")
    assert {"迷梦追猎","五连追猎","迷梦追猎布阵","一键碾压","沙漏","免费标志","一键领取"} <= vision.home.data.keys()
    assert Navigator("迷梦之域").path("家园", "迷梦之域")
    assert Navigator("邮件").path("家园", "邮件")
    image = np.full((154, 110, 3), 140, np.uint8)
    model = ShapeClassifier(active_bank())
    assert model.rank(image)
    net = MetricClassifier(gallery=active_bank())
    assert net.rank_batch([image, image])
    assert np.isfinite(RimClassifier().score(image))
    ticket = TicketReader()
    zero = ticket.zero
    if zero.ndim == 2:
        zero = cv2.cvtColor(zero, cv2.COLOR_GRAY2BGR)
    word = RapidOCR().text_recognizer([zero])[0][0][0]
    if word.strip() != "0":
        raise ValueError("OCR 校验失败 " + repr(word))
    count = len(read_roster()[1])
    result = (f"已载入 {len(scheduler.TASKS)} 项任务 · {count} 位角色\n"
              "场景、导航、角色识别和文字识别正常。")
    return result
