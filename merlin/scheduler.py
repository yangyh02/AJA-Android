import json
import threading
import time
from collections import deque
from types import SimpleNamespace

from merlin.device import ADB, AdbDevice
from merlin.mumu import Bootstrap, Cancelled, running_serial
from merlin.hunt_quota import HuntQuota, REVIEW_MINUTES, seconds_to_reset
from merlin.tasks import arena, guild, push, roster_scan, routine
from recognition import ARENA, FRONT, HUNT, TRIAL, MAIL, FRIENDS, FLIP, DREAM, CHASE

CONFIG = push.BASE / "config" / "scheduler.json"
MODES = ("幻灵挑战", "普通挑战", "循环推图")
ACTIVE = {"运行中", "暂停中", "已暂停", "停止中"}
PUSH_KEYS = ("cycle",)
TASKS = {
    "hunt": HUNT,
    "front": FRONT,
    "cycle": "推图",
    "arena": ARENA,
    "scan": "角色识别",
    "mail": MAIL,
    "friends": FRIENDS,
    "trial": TRIAL,
    "flip": FLIP,
    "dream": DREAM,
    "chase": CHASE,
    "wish": "愿望单",
    "idle_rewards": "挂机奖励",
    "daily_rewards": "每日任务",
}
GROUPS = {
    "日常": (
        "friends", "mail", "dream", "arena", "trial", "front", "hunt",
        "wish", "idle_rewards", "daily_rewards",
    ),
    "周常": ("flip", "chase"),
    "推图": PUSH_KEYS,
    "角色识别": ("scan",),
}
DEFAULT_QUEUE = GROUPS["日常"] + GROUPS["推图"]
TITLES = dict(TASKS, arena="普通竞技场", flip="翻翻乐")
LEGACY = ("hunt", "front", "arena", "push")
DEFAULT_TASKS = dict(
    auto_launch=True,
    mumu_index="",
    roster_tip_seen=False,
    task_order=list(LEGACY),
    push_enabled=True,
    front_enabled=False,
    hunt_enabled=False,
    arena_enabled=False,
    force_sweep=True,
    arena_opponent=1,
    trial_refined=False,
    flip_race=4,
    dream_count=5,
    chase_count=1,
    halo_speed=15,
    hunt_level=0,
    hunt_keep=0,
)


def migrate_queue(keys):
    """Collapse a legacy run of push variants without disturbing unrelated jobs."""
    result = []
    legacy = False
    for key in keys:
        old = key in ("phantom", "normal")
        if old or key == "cycle":
            if not (result and result[-1] == "cycle" and (old or legacy)):
                result.append("cycle")
            legacy = legacy or old
        else:
            result.append(key)
            legacy = False
    return result


def queue_keys(settings):
    if "queue" in settings:
        return migrate_queue(settings["queue"])
    order = settings.get("task_order", LEGACY)
    if (
        not isinstance(order, (tuple, list))
        or len(order) != len(LEGACY)
        or not all(k in order for k in LEGACY)
    ):
        order = LEGACY
    return [
        "cycle" if k == "push" else k
        for k in order
        if settings[f"{k}_enabled"]
    ]


def with_queue(settings, keys):
    keys = migrate_queue(keys)
    if any(not isinstance(key, str) or key not in TASKS for key in keys):
        raise ValueError("清单里有无法识别的任务")
    return dict(settings, queue=list(keys))


def task_names(settings):
    return [TASKS[key] for key in queue_keys(settings)]


def game_day(timestamp=None):
    """UTC midnight, matching the game and the Android queue editor."""
    return int((time.time() if timestamp is None else timestamp) // 86400)


def load_settings():
    legacy = push.BASE / "game_bot_config.json"
    if CONFIG.exists():
        saved = json.loads(CONFIG.read_text(encoding="utf8"))
        # Migrate old profiles using their last edit time. Only a fresh launch
        # resets the queue. Paused or running jobs can cross the day boundary.
        saved_day = saved.pop("queue_utc_day", None)
        if saved_day is None:
            saved_day = game_day(CONFIG.stat().st_mtime)
        if saved_day != game_day():
            saved["queue"] = list(DEFAULT_QUEUE)
        return {**DEFAULT_TASKS, **saved}
    old = (
        json.loads(legacy.read_text(encoding="utf8")).get("push_settings", {})
        if legacy.exists()
        else {}
    )
    return dict(
        **DEFAULT_TASKS,
        queue=list(DEFAULT_QUEUE),
        mode=MODES[2],
        failures=old.get("retry_count", 2),
        skip_manual=old.get("skip_manual", True),
        serial="",
        adb=str(ADB) if ADB.exists() else "adb",
    )


class Scheduler:
    demo = False

    def __init__(self):
        self.lock = threading.RLock()
        self.settings = load_settings()
        # Old profiles kept the phantom values in the unprefixed fields.
        self.settings["mode"] = MODES[2]
        if "queue" in self.settings:
            self.settings["queue"] = migrate_queue(self.settings["queue"])
        for key in ("normal", "cycle"):
            for field in ("skip_manual", "failures"):
                self.settings.pop(f"{key}_{field}", None)
        self.settings.pop("hunt_interval", None)
        self.settings["force_sweep"] = True
        self.failures_by_index = {}
        self.hunt_quota = None
        self.device = None
        self.current_index = None
        self.only_index = None
        self.progress_summary = ""
        self.paused = threading.Event()
        self.stopped = threading.Event()
        self.epoch = 0
        self.status = "待机"
        self.scene = self.mode = self.serial = ""
        self.started = self.elapsed = 0
        self.logs = deque(maxlen=300)
        self.deferred = ""
        self.log("调度器已就绪")

    def log(self, message, kind="任务"):
        with self.lock:
            self.logs.append((time.strftime("%H:%M:%S"), kind, message))

    def run_keys(self):
        """Keys in the current run; the editor still holds the full saved order."""
        keys = queue_keys(self.settings)
        return keys if self.only_index is None else [keys[self.only_index]]

    def snapshot(self):
        with self.lock:
            elapsed = time.monotonic() - self.started if self.started else self.elapsed
            return dict(
                status=self.status,
                current_index=self.current_index,
                scene=self.scene,
                mode=self.mode,
                serial=self.serial,
                seconds=int(elapsed),
                logs=list(self.logs),
                settings=self.settings,
                deferred=self.deferred,
                progress_summary=self.progress_summary,
            )

    def save(self, data):
        if (
            set(data) - {"queue"} != set(self.settings) - {"queue"}
            or data["mode"] not in MODES
            or (
                "queue" in data
                and (
                    not isinstance(data["queue"], list)
                    or any(
                        not isinstance(k, str) or k not in TASKS for k in data["queue"]
                    )
                )
            )
        ):
            raise ValueError("请检查任务配置")
        if type(data["failures"]) is not int or data["failures"] not in (1, 2, 3):
            raise ValueError("换阵次数应为 1 到 3")
        if type(data["halo_speed"]) is not int or not 1 <= data["halo_speed"] <= 15:
            raise ValueError("光环倍速应为 1 到 15")
        if type(data["chase_count"]) is not int or not 1 <= data["chase_count"] <= 100:
            raise ValueError("五连追猎轮数应为 1 到 100")
        if type(data["dream_count"]) is not int or not 1 <= data["dream_count"] <= 100:
            raise ValueError("迷梦挑战次数应为 1 到 100")
        if type(data["flip_race"]) is not int or data["flip_race"] not in range(5):
            raise ValueError("请选择翻翻乐种族选项")
        if data["arena_opponent"] not in arena.OPPONENTS:
            raise ValueError("请选择有效的竞技场对手")
        data["force_sweep"] = True
        if not isinstance(data["skip_manual"], bool) or not isinstance(
            data["serial"], str
        ):
            raise ValueError("配置格式有误")
        if not isinstance(data["adb"], str) or not data["adb"].strip():
            raise ValueError("请填写 ADB 路径")
        if data.get("mumu_index") and not str(data["mumu_index"]).isdecimal():
            raise ValueError("请重新选择 MuMu 实例")
        for key, default in DEFAULT_TASKS.items():
            if type(data[key]) is not type(default):
                raise ValueError("任务设置格式有误")
        if not (0 <= data["hunt_level"] <= 999 and 0 <= data["hunt_keep"] <= 24):
            raise ValueError("请检查悬赏等级和保留次数")
        CONFIG.parent.mkdir(exist_ok=True)
        temp = CONFIG.with_suffix(".tmp")
        saved = dict(data, queue_utc_day=game_day())
        temp.write_text(json.dumps(saved, ensure_ascii=False, indent=2), encoding="utf8")
        temp.replace(CONFIG)
        self.settings = data
        self.serial = ""

    def command(self, action, data=None, *, only_index=None):
        with self.lock:
            if only_index is not None and (
                action != "start" or type(only_index) is not int
                or not 0 <= only_index < len(queue_keys(data))
            ):
                raise ValueError("请重新选择要运行的任务")
            if action == "clear":
                self.logs.clear()
                return
            if action in ("save", "start") and self.status not in ACTIVE:
                previous_queue = queue_keys(self.settings)
                self.save(data)
                if action == "save":
                    if previous_queue != queue_keys(data):
                        names = " → ".join(TITLES[k] for k in queue_keys(data))
                        self.log(
                            "任务清单 · " + names if names else "已清空任务清单", "设置"
                        )
                    else:
                        self.log("设置已保存", "设置")
                    return
                if not task_names(data):
                    raise ValueError("请至少选择一项任务")
                self.deferred = ""
                self.progress_summary = ""
                self.paused.clear()
                self.stopped.clear()
                self.status = "运行中"
                self.scene = self.mode = ""
                self.current_index = None
                # Single-task runs keep the original index for highlighting.
                # The temporary selection never replaces the saved queue.
                self.only_index = only_index
                self.started = time.monotonic()
                label = "启动队列" if only_index is None else "单独运行"
                self.log(label + " · " + " → ".join(TITLES[key] for key in self.run_keys()))
                threading.Thread(target=self.worker, daemon=True).start()
            elif action == "pause" and self.status == "运行中":
                self.status = "暂停中"
                self.epoch += 1
                self.paused.set()
                self.log("正在等待当前操作结束")
            elif action == "resume" and self.status == "已暂停":
                self.status = "运行中"
                self.paused.clear()
                self.log("恢复任务，重新识别场景")
            elif action == "stop" and self.status in ACTIVE:
                self.status = "停止中"
                self.stopped.set()
            else:
                raise ValueError("任务状态已变化，请刷新后再试")

    def acknowledge_pause(self):
        with self.lock:
            if self.status == "暂停中":
                self.status = "已暂停"
                self.log("任务已暂停")

    def submit(self, epoch):
        with self.lock:
            return self.status == "运行中" and self.epoch == epoch

    def update_scene(self, scene):
        with self.lock:
            self.scene = scene or "识别中"
        progress = getattr(self.device, "progress", None)
        if progress is not None:
            progress.scene(self.scene)

    def queue_event(self, event, index, mode):
        """Keep queue positions distinct, even when the same task appears twice."""
        progress = getattr(self.device, "progress", None)
        if progress is not None:
            progress.event(event, 0 if self.only_index is not None else index, mode)

    @staticmethod
    def recoverable(exc):
        if isinstance(exc, (Cancelled, MemoryError, PermissionError, ConnectionError)):
            return False
        # A gesture which never went through is local to this job. Other
        # Android bridge errors (e.g. loss of the virtual display) end the run.
        if "次未提交，画面过期" in str(exc):
            return True
        if type(exc).__module__.startswith(("java.", "android.", "com.", "chaquopy.")):
            return False
        if isinstance(exc, (OSError, ImportError, SystemError)) and not isinstance(exc, TimeoutError):
            return False
        return isinstance(exc, Exception)

    def failure_summary(self):
        if not self.failures_by_index:
            return ""
        names = "、".join(name for name,_ in self.failures_by_index.values())
        return f"清单结束 · {len(self.failures_by_index)} 项异常 · {names}"

    def run_queue(self, serial):
        self.failures_by_index.clear()
        settings = self.settings
        # Expand the first pair in place. Only pushing repeats after the first pass.
        order = queue_keys(settings)
        indices = range(len(order)) if self.only_index is None else (self.only_index,)
        jobs = deque()
        cycles = []
        for index in indices:
            key = order[index]
            if key == "cycle":
                pair = [(index, mode) for mode in MODES[:2]]
                cycles.extend(pair)
                jobs.extend(pair)
            else:
                jobs.append((index, TASKS[key]))
        review_index = None
        retry_at = None
        self.hunt_quota = (
            HuntQuota(CONFIG.with_name("hunt_daily.json"), serial)
            if any(order[i] == "hunt" for i in indices)
            else None
        )
        reset_at = None
        suspended = None
        while not self.stopped.is_set():
            if self.paused.is_set():
                self.acknowledge_pause()
                self.stopped.wait(0.1)
                continue
            # Short jobs finish as a unit. A push can yield during automatic battle only.
            review = False
            if reset_at is not None and time.monotonic() >= reset_at:
                retry_at = reset_at
                reset_at = None
            if retry_at is not None and time.monotonic() >= retry_at:
                retry_at = None
                if self.hunt_quota.remaining != 0:
                    jobs.appendleft((review_index, HUNT))
                    review = True
                else:
                    self.deferred = ""
                    self.queue_event("done", review_index, HUNT)
                    reset_at = time.monotonic() + seconds_to_reset()
            if not jobs and cycles:
                jobs.extend(cycles)
            if not jobs:
                if retry_at is None:
                    return
                if self.mode != "等待悬赏复查":
                    self.queue_event("waiting", review_index, "等待悬赏复查")
                with self.lock:
                    self.mode = "等待悬赏复查"
                self.stopped.wait(0.2)
                continue
            index, mode = jobs.popleft()
            key = order[index]
            with self.lock:
                self.current_index = index
                self.mode = "悬赏复查" if review else (mode if key == "cycle" else TITLES[key])
                self.scene = ""
            self.queue_event("start", index, self.mode)
            self.log("进入" + self.mode)
            try:
                if key == "scan":
                    roster_scan.run(settings, serial, self)
                elif mode in (MAIL, FRIENDS, TRIAL, FLIP, DREAM, CHASE, "愿望单", "挂机奖励", "每日任务"):
                    routine.run(mode, settings, serial, self)
                elif mode == ARENA:
                    arena.run(settings, serial, self)
                elif mode in (HUNT, FRONT):
                    if (
                        mode == HUNT
                        and self.hunt_quota.remaining == 0
                        and settings["hunt_keep"] == 24
                    ):
                        self.log("今日加入奖励已用完，已设置不搜寻，跳过悬赏")
                        reason = ""
                    else:
                        reason = guild.run(mode, settings, serial, self, review=review)
                    if mode == HUNT:
                        review_index = index
                        retry_at = reset_at = None
                        self.deferred = ""
                        if self.hunt_quota.remaining == 0:
                            self.log("今日加入奖励已用完，UTC 00:00 刷新")
                            reset_at = time.monotonic() + seconds_to_reset()
                        elif reason:
                            retry_at = time.monotonic() + REVIEW_MINUTES * 60
                            self.deferred = f"{reason}，{REVIEW_MINUTES} 分钟后复查"
                            self.log(self.deferred)
                else:
                    push_settings = dict(settings, mode=mode)
                    args = SimpleNamespace(
                        mode=mode,
                        failures=push_settings["failures"],
                        serial=serial,
                        adb=settings["adb"],
                        run=True,
                        yield_at=retry_at if retry_at is not None else reset_at,
                        resume_task=suspended,
                    )
                    if suspended is not None:
                        self.log("悬赏复查结束，恢复" + mode)
                    outcome = push.run(args, push_settings, self.log, self)
                    if isinstance(outcome, frozenset):
                        # Missing entrances end a route for this run only. An
                        # exhausted lineup still returns None and can be retried.
                        suspended = None
                        jobs = deque(job for job in jobs if job[1] not in outcome)
                        cycles = [job for job in cycles if job[1] not in outcome]
                        if not cycles:
                            for position in indices:
                                if order[position] == "cycle" and position not in self.failures_by_index:
                                    self.queue_event("done", position, "推图")
                        continue
                    suspended = outcome
                    if suspended is not None:
                        # The due review is inserted ahead of this same mode at
                        # the top of the loop, including during cyclic pushing.
                        jobs.appendleft((index, mode))
            except (Cancelled, MemoryError, PermissionError, ConnectionError):
                raise
            except Exception as exc:
                if self.stopped.is_set():
                    return
                # Chaquopy raises Java exceptions for session failures. The
                # explicit gesture-rejection limit is local to one task.
                if not self.recoverable(exc):
                    raise
                name = TITLES[key]
                reason = str(exc).strip() or type(exc).__name__
                self.failures_by_index[index] = (name, reason)
                self.log(f"已跳过 · {name} · {self.scene or '场景未确认'} · {reason}", "错误")
                self.queue_event("failed", index, name)
                if key == "cycle":
                    suspended = None
                    cycles = [pair for pair in cycles if pair[0] != index]
                    jobs = deque(pair for pair in jobs if pair[0] != index)
                if mode == HUNT:
                    review_index = retry_at = reset_at = None
                    self.deferred = ""
                try:
                    from merlin.tasks.daily import recover_exit
                    recover_exit(self)
                except Exception as recovery:
                    if not self.recoverable(recovery):
                        raise
                    self.log(f"退出未确认 · {recovery}，下一项重新定位","错误")
                continue
            if self.stopped.is_set():
                return
            if mode == HUNT and retry_at is not None:
                self.queue_event("deferred", index, self.mode)
            elif key != "cycle" and not (key in PUSH_KEYS and suspended is not None):
                self.queue_event("done", index, self.mode)

    def worker(self):
        settings = self.settings
        result = "已完成"
        try:
            if settings["auto_launch"]:
                with self.lock:
                    self.mode = "启动准备"
                serial = Bootstrap(settings, self).open()
            else:
                serial = running_serial(
                    settings["adb"], settings["serial"], settings["mumu_index"]
                )
            from merlin.emulator import session_device

            with self.lock:
                self.serial = serial
                self.device = session_device(self, serial, AdbDevice)
            from merlin.home import HaloSetup
            self.halo_setup = HaloSetup(settings["halo_speed"])
            self.log("已选择 " + serial, "设备")
            if settings["auto_launch"]:
                self.update_scene("等待游戏就绪")
                routine.run_task(routine.LoginTask(self.log), settings, serial, self)
                if self.stopped.is_set():
                    return
                self.log("游戏已就绪，开始执行清单")
            self.run_queue(serial)
            if self.failures_by_index:
                result="部分异常"
                self.log(self.failure_summary(),"错误")
        except Cancelled:
            result = "已停止"
        except Exception as exc:
            self.log(str(exc), "错误")
            result = "异常"
        finally:
            with self.lock:
                self.elapsed = time.monotonic() - self.started
                self.started = 0
                self.device = None
                self.only_index = None
                self.status = "已停止" if self.stopped.is_set() else result
                self.log("任务" + self.status)
