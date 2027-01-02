"""Shared frame loop, navigation and submission guards for daily tasks."""

import time


from merlin.device import ROOT, LandscapeError, for_task
from navigation import Navigator, TransitionGuard, battle_action
from recognition import (
    AUTO_BATTLE,
    AUTO_LABEL,
    BATTLE_SCENES,
    DISCONNECTED,
    EXIT,
    LOGIN,
    MONTH_REWARD,
    LOADING,
    PAUSE_MENU,
    Recognizer,
)

DONE = "完成"
TOP = "滚回顶部"


def recover_exit(control):
    """One bounded recovery between queue entries. No confirmations or blind back keys."""
    from recognition import NO_GENERIC_EXIT, BACK_HINT, DISMISS
    from navigation import same_box
    if not getattr(control, "device", None):
        return
    device = control.device
    reset = getattr(device,"reset_rejections",None)
    if reset:
        reset()
    try:
        vision = getattr(type(device), "recognizer", Recognizer)(ROOT, ROOT.parent / "templates")
        previous = None
        epoch = control.epoch
        end=time.monotonic()+10
        taps=0
        for _ in range(9):
            if taps>=3 or time.monotonic()>end or not control.submit(epoch):
                break
            frame=device.read(vision)
            if frame is None or not control.submit(epoch):
                return
            obs=vision.observe(frame,detect_heroes=False)
            scene=obs.scene
            if scene == LOADING:
                previous = None
                control.stopped.wait(.3)
                continue
            if scene in NO_GENERIC_EXIT or scene in (DISCONNECTED, LOGIN, MONTH_REWARD):
                return
            hit=obs.dismiss_hint
            if not hit:
                if scene in ("家园","世界","目录","玩法目录","玩法目录-常规玩法","玩法目录-公会玩法"):
                    return
                hit=obs.action_hit(EXIT)
                if not hit and not obs.context_note:
                    hit=vision.find_back(frame,frame.shape[1::-1])
            if not hit or hit.name not in (BACK_HINT,DISMISS,EXIT,"返回","点击空白处关闭","点击屏幕退出"):
                return
            key=(scene,hit.name)
            if previous and previous[0]==key and same_box(previous[1],hit.box):
                if not control.submit(epoch) or time.monotonic()>end:
                    return
                label = f"{scene or '未知页面'} · {hit.name} · 异常恢复"
                control.log(label)
                kwargs={"label":label} if hasattr(device,"bridge") else {}
                sent=device.tap(hit.box,**kwargs)
                if sent is False:
                    return
                previous=None
                taps+=1
                control.stopped.wait(.75)
            else:
                previous=(key,hit.box)
                control.stopped.wait(.2)
    finally:
        if reset:
            reset()


class DailyTask:
    initial_timeout = 20
    action_limit = 90
    portrait_wait = 0
    swipes = {"下翻玩法": ("360", "995", "360", "340", "380"), TOP: ("360", "340", "360", "995", "380")}

    def __init__(self, goal, log, *, task_scenes=()):
        self.goal = goal
        self.log = log
        self.navigator = Navigator(goal, task_scenes=task_scenes)
        self.guard = TransitionGuard()
        self.last_scene = None
        self.entered = self.until = 0
        self.pending = None
        self.exiting = False
        self.defer = ""
        self.previous = None
        self.top_attempts = 0
        self.in_own_battle = False

    def timeout_detail(self):
        if self.pending:
            source, action = self.pending
            return f"在{source}点击{action}后的页面变化"
        return "页面或按钮状态"

    def timeout_after(self, action):
        if action == "确认" and self.guard.dismissed:
            return 60
        if self.in_own_battle and action != "挑战":
            return 300
        return 60 if action == "开始游戏" else 20

    def entered_scene(self, scene):
        pass

    def ready_to_submit(self, obs, action):
        return True

    def stable(self, key):
        old, self.previous = self.previous, key
        return old == key

    def resume(self, now):
        self.previous = self.last_scene = self.guard.last_box = None
        self.navigator.retry_box = self.navigator.unexpected = None
        self.guard.loading_since = None
        self.guard.recovering = False
        self.until = now + 0.4

    def decide(self, obs, frame, vision, now):
        scene = obs.scene
        if scene == DISCONNECTED:
            self.previous = None
            return self.guard.reconnect_action(obs, now)
        if not scene or scene != self.last_scene or obs.dismiss_hint:
            self.navigator.retry_box = None
        if now < self.until:
            return None
        if scene == LOADING:
            self.previous = self.guard.last_box = None
            return None
        if obs.dismiss_hint:
            self.previous = None
            return self.guard.overlay_action(
                obs, now, reward_chain=self.reward_chain(scene)
            )
        if not scene:
            self.previous = self.guard.last_box = None
            return None
        if not self.guard.ready():
            return None
        if scene != self.last_scene:
            self.entered = now
            self.last_scene = scene
            self.previous = None
            self.entered_scene(scene)
        if scene in (LOGIN, MONTH_REWARD):
            if self.pending and self.pending[0] == scene:
                return self.navigator.recover(obs, self.pending[1], now, leaving=True)
            self.pending = None
            return self.navigate(obs, now)
        if self.exiting:
            if scene != self.goal:
                return DONE
            if self.navigator.retry_key != (scene, EXIT):
                return EXIT if obs.action_hit(EXIT) else None
            return self.navigator.recover(obs, EXIT, now, leaving=True)
        requested = self.pending == (AUTO_BATTLE, AUTO_LABEL)
        if self.pending:
            source, pending_action = self.pending
            if scene == source:
                return self.navigator.recover(obs, pending_action, now, leaving=True)
            if (
                self.pending == (PAUSE_MENU, EXIT)
                and scene in BATTLE_SCENES
                and now - self.entered < 1.5
            ):
                return None  # A fading pause menu may expose the battlefield again.
        if scene in BATTLE_SCENES:
            action = battle_action(
                obs, leaving=not self.in_own_battle, requested=requested
            )
            # A single missed monthly control or a fading status strip should
            # not trigger the alternate path. Keep intent until submission.
            if not action or not self.stable((scene, action)):
                return None
            return action
        self.pending = None
        if scene in ("战斗结束-胜利", "战斗结束-失败"):
            return self.settlement(obs, frame, vision, now)
        return self.plan(obs, frame, vision, now)

    def settlement(self, obs, frame, vision, now):
        return EXIT if obs.action_hit(EXIT) else None

    def navigate(self, obs, now):
        action = self.navigator.next_action(obs, self.goal)
        if action in (TOP,"下翻玩法"):
            if self.top_attempts >= 3 or (
                obs.scroll_section != ("上段" if action=="下翻玩法" else "下段") and now - self.entered < 0.8
            ):
                return None
        return action

    def plan(self, obs, frame, vision, now):
        return self.navigate(obs, now)

    def reward_chain(self, scene):
        return False

    def overlay_sent(self):
        pass

    def on_reconnect(self):
        """Subclasses retain submitted transactions but discard stale observations."""

    def submitted(self, obs, action, frame, now):
        self.navigator.submitted(obs, action, now)
        self.previous = None
        self.until = now + 0.35
        if obs.scene == DISCONNECTED:
            self.guard.reconnected(now)
            self.pending = self.last_scene = None
            self.top_attempts = 0
            self.on_reconnect()
            return
        if obs.dismiss_hint:
            self.guard.sent(now)
            self.until = now + 1.1
            self.overlay_sent()
            return
        self.guard.reset()
        if action == EXIT and obs.scene == self.goal:
            self.exiting = True
        elif action in (TOP,"下翻玩法"):
            self.top_attempts += 1
            self.until = now + 0.85
        else:
            self.on_action(obs, action, frame, now)

    def on_action(self, obs, action, frame, now):
        self.pending = obs.scene, action


def run_task(task, settings, serial, control):
    log = control.log
    device = for_task(control, settings["adb"], serial)
    task.navigator.edges = getattr(device, "edge_recovery", task.navigator.edges)
    vision = getattr(type(device), "recognizer", Recognizer)(ROOT, ROOT.parent / "templates")
    halo = getattr(control, "halo_setup", None)
    deadline = time.monotonic() + task.initial_timeout
    portrait_deadline = time.monotonic() + task.portrait_wait
    last = None
    actions = 0
    while not control.stopped.is_set():
        if control.paused.is_set():
            control.acknowledge_pause()
            while control.paused.is_set():
                if control.stopped.wait(0.1):
                    return ""
            task.resume(time.monotonic())
            deadline = time.monotonic() + task.initial_timeout
            portrait_deadline = time.monotonic() + task.portrait_wait
        epoch = control.epoch
        try:
            frame = device.read(vision)
            if frame is None:
                continue
        except LandscapeError:
            if time.monotonic() >= portrait_deadline:
                raise
            control.update_scene("等待游戏切换竖屏")
            control.stopped.wait(0.3)
            continue
        if halo is not None and not halo.done and hasattr(vision,"home") and control.submit(epoch):
            op = halo.step(vision.home, frame, time.monotonic())
            if op is not None:
                if time.monotonic() > deadline:
                    raise TimeoutError("未能确认光环助手的倍速或开关")
                if op and control.submit(epoch):
                    label = "光环助手 · " + op.name
                    log(label)
                    sent = (device.tap(op.box,label=label) if hasattr(device,"bridge")
                            else device.tap(op.box))
                    if sent is not False:
                        halo.sent(op,time.monotonic())
                        deadline = time.monotonic() + task.initial_timeout
                control.stopped.wait(.12)
                continue
        obs = task.navigator.observe(vision, frame)
        device.diagnose(obs, frame)
        if not control.submit(epoch):
            continue
        now = time.monotonic()
        if now >= deadline or task.guard.recovering:
            obs = task.navigator.stalled_page(obs, vision, frame)
        deadline = task.guard.check_deadline(
            obs, now, deadline, log, f"{task.goal}未能确认{task.timeout_detail()}"
        )
        scene = obs.display_scene
        if scene != last:
            last = scene
            control.update_scene(scene)
            log(scene or "识别中")
        if task.navigator.route_note:
            log(task.navigator.route_note)
        action = task.decide(obs, frame, vision, now)
        if action == DONE:
            return task.defer
        if not task.ready_to_submit(obs, action):
            control.stopped.wait(0.08)
            continue
        swipe = task.swipes.get(action)
        hit = obs.action_hit(action)
        if not swipe and not hit:
            control.stopped.wait(0.08)
            continue
        if actions >= task.action_limit:
            raise RuntimeError(f"{task.goal}操作次数异常，已停止")
        if not control.submit(epoch):
            continue
        label = "请求关闭自动挑战" if action == AUTO_LABEL else action
        if obs.dismiss_hint:
            label = obs.dismiss_hint.name
        gesture_label = (f"{scene} · {label}" + task.navigator.retry_note(obs, action))
        if swipe:
            if not device.swipe(*swipe, label=gesture_label):
                continue
        else:
            if not device.tap(hit.box, label=gesture_label):
                continue
        if not hasattr(device, "bridge"):
            log(gesture_label)
        actions += 1
        task.submitted(obs, action, frame, time.monotonic())
        deadline = time.monotonic() + task.timeout_after(action)
    return ""
