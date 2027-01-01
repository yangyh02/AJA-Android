"""Read-only progress of a single phone queue. No second capture loop or input."""
import time
import weakref

PUSH = {"幻灵挑战": "幻灵", "普通挑战": "普通"}
FIGHT = {"战斗中", "战斗中（无自动）"}
TITLES = FIGHT | {"幻灵挑战", "普通挑战", "通关阵容", "通关阵容（普通挑战）"}
WIN = "战斗结束-胜利"
FAIL = "战斗结束-失败"


class Track:
    """One queue entry and one mode. A result describes the whole auto battle."""
    def __init__(self):
        self.current = self.first = None
        self.cleared = self.before_round = 0
        self.in_battle = False
        self.foreign = False
        self.candidate = None
        self.confirmed_at = 0.
        self.settled = False

    def title(self, number, generation, now):
        if self.current == number:
            self.candidate = None
            self.confirmed_at = now
            return
        # Do not let one clipped title become the baseline or inflate the run.
        if self.current is not None:
            delta = number - self.current
            if delta < 0 or delta > max(2, int(now - self.confirmed_at) + 1):
                self.candidate = None
                return
        if self.candidate != (generation, number):
            self.candidate = (generation, number)
            return
        self.candidate = None
        if self.first is None:
            self.first = number
        self.current = number
        self.confirmed_at = now
        self.settled = False
        self.cleared = max(self.cleared, number - self.first)

    def battle(self):
        if not self.in_battle:
            self.before_round = self.cleared
            self.in_battle = True

    def result(self, count):
        if not self.in_battle or self.foreign or not count:
            return
        # If the titles already advanced 4 times and the summary says 5, count 5.
        self.cleared = max(self.cleared, self.before_round + count)
        self.in_battle = False
        self.settled = True
        self.candidate = None


class QueueProgress:
    def __init__(self, bridge, queue, labels):
        self.bridge = bridge
        self.names = [labels[key] for key in queue]
        self.done = {}
        self.tracks = {}
        self.failed = {}
        self.waiting = set()
        self.index = self.track = self.pending = self.sent = None
        self.title = "正在准备游戏"
        self.mode = self.page = self.previous = ""
        self.next_read = 0.
        self.warned = False
        self.publish()

    def event(self, event, index, mode):
        self.pending = None
        if event == "start":
            self.index, self.title = index, self.names[index]
            self.mode = PUSH.get(mode, "")
            if self.mode:
                self.track = self.tracks.setdefault((index, self.mode), Track())
                self.track.candidate = None
                self.track.foreign = False
            else:
                self.track = None
                self.title = mode
            self.next_read = 0.
            self.page = self.previous = ""
        elif event == "waiting":
            self.title, self.page = mode, "达到复查时间后自动继续"
            self.track = None
        elif event == "deferred":
            self.waiting.add(index)
        elif event == "failed":
            self.waiting.discard(index)
            self.done.pop(index, None)
            self.failed[index] = self.names[index]
            self.track = None
            self.page="异常，已跳过"
        elif event == "done":
            self.waiting.discard(index)
            text = self.names[index]
            tracks = [t for (i, _), t in self.tracks.items() if i == index]
            if tracks:
                total = sum(t.cleared for t in tracks)
                text += f" · 推进 {total} 关" if total or any(t.first for t in tracks) else " · 关数未确认"
                self.track = None
            self.done[index] = text
        self.publish()

    def scene(self, page):
        self.page = page
        self.publish()

    def sample(self, scene, frame, generation):
        if self.track is None:
            return
        if scene in FIGHT:
            self.track.battle()
        elif scene == FAIL:
            self.track.in_battle = False
        if scene not in TITLES and not (scene == WIN and self.track.in_battle):
            return
        now = time.monotonic()
        if scene == self.previous and now < self.next_read:
            return
        self.previous = scene
        self.next_read = now + (1.6 if scene in FIGHT else 2.0 if scene != WIN else .6)
        # push.run still owns frame until its next read. Don't pin any image.
        self.pending = scene, weakref.ref(frame), generation, now

    def flush(self):
        if self.pending is None:
            return
        (scene, ref, generation, now), self.pending = self.pending, None
        frame = ref()
        if frame is None or self.track is None:
            return
        try:
            if __package__:
                from .stage_reader import read_stage_title, read_cleared
            else:
                from stage_reader import read_stage_title, read_cleared
            if scene == WIN:
                self.track.result(read_cleared(frame, scene))
            else:
                answer = read_stage_title(frame, scene)
                if answer:
                    self.track.foreign = answer[0] != self.mode
                if answer and not self.track.foreign:
                    self.track.title(answer[1], generation, now)
                else:
                    self.track.candidate = None
            self.publish()
        except Exception as error:
            # An optional readout must never cancel a task or submit input.
            if not self.warned:
                self.warned = True
                self.bridge.report("关卡统计暂不可用 · " + type(error).__name__)

    def publish(self):
        stage = ""
        detail = self.page or "正在识别"
        if self.track:
            t = self.track
            level = "等待识别"
            if t.foreign:
                level = "正在核对模式"
            elif t.settled:
                level = "已结算"
            elif t.candidate and t.current is None:
                level = f"第 {t.candidate[1]} 关 · 核对中"
            elif t.current is not None:
                level = f"第 {t.current} 关"
                if time.monotonic() - t.confirmed_at > 10:
                    level = "上次确认 " + level
            stage = f"{self.mode} · {level}"
            total = sum(s.cleared for s in self.tracks.values())
            detail = f"本次已推 {total} 关" if total or t.first else "正在核对关卡"
            if len(self.tracks) > 1:
                detail += f" · 当前任务{self.mode} {t.cleared} 关"
            if self.page:
                detail += "\n" + self.page
        if self.waiting and self.title not in ("悬赏复查", "等待悬赏复查"):
            detail += "\n狩猎悬赏待复查"
        if self.failed:
            detail += "\n已跳过 · " + "、".join(self.failed.values())
        data = (self.title, stage, detail, "\n".join(self.done.values()), len(self.done), len(self.names))
        if self.sent != data:
            self.bridge.progress(*data)
            self.sent = data
