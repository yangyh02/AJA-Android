"""Single-mode MuMu push runner. Start with --run to submit taps."""

import argparse
import json
import time
from pathlib import Path

import cv2

from merlin.device import ADB, ROOT, for_task
from recognition import (
    AUTO_BATTLE,
    HOSTED,
    HOST_DIALOG,
    BATTLE_SCENES,
    MANUAL_BATTLE,
    DIRECTORY,
    DISCONNECTED,
    LOGIN,
    MONTH_REWARD,
    EXIT,
    LOADING,
    LINEUP,
    LINEUP_MODES,
    REGULAR_MENU,
    Recognizer,
    crop,
)
from merlin.roster_data import read_roster
from merlin.lineup import LineupMatcher
from navigation import Navigator, TransitionGuard, battle_action

BASE = Path(__file__).resolve().parents[2]
ON = "只显示已拥有阵容已开启"
OFF = "只显示已拥有阵容未开启"
PREP = "幻灵挑战"
ENTRIES = {PREP: PREP, "普通挑战": "挑战"}
FAIL = "战斗结束-失败"
WIN = "战斗结束-胜利"


def lineup_page(frame):
    """Small, independent samples of the player carousel, power and formation."""
    h, w = frame.shape[:2]
    return tuple(
        cv2.resize(frame[y*h//1280:b*h//1280, x*w//720:r*w//720],
                   size, interpolation=cv2.INTER_AREA)
        for (x, y, r, b), size in (
            ((48, 191, 665, 273), (124, 16)),
            ((105, 335, 265, 379), (40, 11)),
            ((108, 397, 602, 791), (99, 79)),
        )
    )


def page_motion(before, after):
    """1 = significant transition, 0 = stable, -1 = still settling."""
    if before is None:
        return -1
    moving = False
    for a, b, threshold in zip(before, after, (.065, .08, .022)):
        delta = cv2.absdiff(a, b)
        fraction = (delta.max(axis=2) > 28).mean()
        if fraction >= threshold:
            return 1
        moving |= fraction > threshold * .45
    return -1 if moving else 0


def face_visibility(strip):
    # A face turning into a flat placeholder is a loading signal. Pixel changes
    # from glowing frames never serve as proof that a page turned.
    return tuple(strip[8:14, x-4:x+4].std(axis=(0, 1)).max() > 1
                 for x in (12, 31, 50, 69, 88))


def acceptable(cards, levels, frame=None):
    if len(cards) != 5:
        raise ValueError("阵容必须包含五个角色位")
    for card in cards:
        if not card.accepted:
            continue  # Unknown portraits are presumed owned after filtering.
        level = levels.get(card.hero_id, "未拥有")
        if level not in ("高", "低"):
            return False
        if level == "低" and card.hero_id not in {"meimo", "kululu", "shizi"}:
            if card.required_level != "低":
                return False
    return True


class Push:
    def __init__(self, mode, levels, retry_count=2, skip_manual=True):
        if retry_count not in (1, 2, 3):
            raise ValueError("换阵次数应为 1 到 3")
        self.mode = mode
        self.navigator = Navigator(mode, task_scenes=(PREP, LINEUP, WIN, FAIL))
        self.transition = TransitionGuard()
        self.levels = levels
        self.limit = retry_count
        self.skip_manual = skip_manual
        self.adopted = None
        self.failures = 0
        self.seek = None
        self.exiting = False
        self.pending = None
        self.scroll_attempts = 0
        self.last_scroll = None
        self.missing_stage_since = None
        self.failure_seen = False
        self.rechecked = False
        self.exit_reason = ""
        self.reset_list()

    def reset_list(self):
        self.index = 0
        self.before_next = None
        self.turn_seen = False
        self.turn_time = self.turn_retries = 0
        self.had_next = False
        self.had_content = False
        self.filter_clicked = None
        self.interrupt_observation()

    def interrupt_observation(self):
        """Keep battle progress, discard visual evidence across gaps or pauses."""
        self.stage_reads = None
        self.cleared_modes = frozenset()
        self.previous = self.evaluated = self.usable = None
        self.last_visibility = None
        self.evidence = None
        self.note = ""
        self.lineup_since = None
        self.lineup_reads = self.close_reads = 0
        self.lineup_reason = ""

    def confirmed(self, kind, now, strip=None, seconds=2.5):
        # A slow screenshot or inference call must never count as multiple reads.
        if self.evidence is not None:
            prior, start, last, count, reference = self.evidence
            if (kind == prior and 0 < now - last <= 2.5
                    and (strip is None or reference is not None and (
                        page_motion(reference, strip) == 0 if isinstance(strip, tuple)
                        else cv2.absdiff(reference, strip).mean() <= 3))):
                self.evidence = (kind, start, now, count + 1, reference)
                return count + 1 >= 4 and now - start >= seconds
        self.evidence = (kind, now, now, 1, strip)
        return False

    def uncertain(self, visible, now, reason):
        self.note = reason + "，正在复核"
        if EXIT not in visible:
            self.evidence = None
            return None
        if not self.confirmed("不确定", now, seconds=3):
            return None
        return self.reopen(reason)

    def reopen(self, reason):
        if self.rechecked:
            raise TimeoutError("重新进入后仍无法核对通关阵容 · " + reason + "，未判定用尽")
        # A new read from PREP is a recovery, never an exhausted task.
        self.rechecked = True
        if self.seek is None:
            self.seek = 0
        self.note = reason + "，退出后重新进入一次"
        return EXIT

    def missing_entry(self, obs, now):
        """Confirm a missing route only on a settled stage page, never on an overlay."""
        visible = frozenset(mode for mode, name in ENTRIES.items() if obs.action_hit(name))
        if self.mode in visible:
            self.stage_reads = None
            return False
        if not all(obs.action_hit(name) for name in ("排行榜", "英雄厅堂", EXIT)):
            self.stage_reads = None
            return True
        if self.stage_reads:
            before, start, last, count = self.stage_reads
            if before == visible and 0 < now - last <= 2.5:
                self.stage_reads = (visible, start, now, count + 1)
                if count + 1 >= 3 and now - start >= (0.6 if visible else 1.5):
                    self.cleared_modes = frozenset(ENTRIES) - visible
                return True
        self.stage_reads = (visible, now, now, 1)
        return True

    def decide(self, obs, frame, matcher, now):
        scene = obs.scene
        if scene != "挂机关卡":
            self.stage_reads = None
        if scene == DISCONNECTED:
            self.interrupt_observation()
            return self.transition.reconnect_action(obs, now)
        # Both modes currently share the same formation screen template.
        preparing = scene in (PREP, self.mode)
        if not self.pending or self.pending[0] != scene or obs.dismiss_hint:
            self.navigator.retry_box = None
        if scene == LOADING or obs.dismiss_hint or not scene:
            self.interrupt_observation()
        if scene == LOADING or obs.dismiss_hint:
            if scene == LOADING:
                self.transition.last_box = None
                return None
            return self.transition.overlay_action(obs, now)
        if not scene:
            self.transition.last_box = None
            return None
        dismissed = self.transition.dismissed
        if not self.transition.ready():
            return None
        if scene == "挂机关卡" and not self.exiting and self.missing_entry(obs, now):
            return "完成" if self.cleared_modes else None
        if scene in (LOGIN, MONTH_REWARD) and not (self.pending and self.pending[0] == scene):
            self.pending = self.adopted = None
            self.reset_list()
            return self.navigator.next_action(obs, self.mode)
        if (
            dismissed
            and self.pending
            and (
                self.pending[0] == scene
                or (not preparing and self.navigator.path(scene, self.mode) is not None)
            )
        ):
            # A popup may have eaten the tap or returned us to another menu.
            # Only PREP can confirm an adoption; never assume it from a detour.
            self.pending = None
        visible = {hit.name for hit in obs.elements if hit.accepted}
        if obs.action_hit(EXIT):
            visible.add(EXIT)
        requested_host_exit = self.pending == (HOSTED, HOSTED)
        if scene == HOST_DIALOG and (
            not obs.action_hit(HOST_DIALOG) or not {"确认", "取消"} <= visible
        ):
            return None
        if self.pending:
            source, action = self.pending
            if action == "常规玩法" and scene == DIRECTORY:
                # During a tab animation the shared title may appear first.
                return None
            if source == scene:
                target = LINEUP if action == LINEUP else self.mode
                return self.navigator.recover(obs, action, now, target=target)
            if action == "一键采用":
                if not preparing:
                    return None
                if not self.exiting:
                    self.adopted = self.index
                    self.failures = 0
                    self.seek = None
                    self.rechecked = False
            self.pending = None
        if scene != LINEUP:
            self.reset_list()
        if preparing or scene == AUTO_BATTLE:
            self.failure_seen = False
        if scene in BATTLE_SCENES:
            return battle_action(obs, leaving=False)
        if scene == HOST_DIALOG:
            return "确认" if requested_host_exit and not self.exiting else "取消"
        if scene == HOSTED:
            if self.exiting:
                return "完成"
            return HOSTED if obs.action_hit(HOSTED) else None
        if self.exiting:
            if scene in ("挂机关卡", "玩法目录-常规玩法", "家园") or (
                dismissed
                and scene not in (*LINEUP_MODES, LINEUP)
                and self.navigator.path(scene, self.mode) is not None
            ):
                return "完成"
            return "退出" if preparing else None
        if scene == WIN:
            self.adopted = self.seek = None
            self.failures = 0
            self.rechecked = False
            self.failure_seen = False
            return EXIT
        if scene == FAIL:
            if not self.failure_seen:
                self.failure_seen = True
                if self.adopted is None:
                    self.seek = 0
                else:
                    self.failures += 1
                    if self.failures >= self.limit:
                        self.seek = self.adopted + 1
            return "再次挑战"
        if preparing:
            # Until an adoption returns us here, use the same list as a swap.
            # A partially drawn button must not send us back through the map.
            if self.adopted is None or self.seek is not None:
                return LINEUP if obs.action_hit(LINEUP) else None
            return "自动挑战"
        if scene == LINEUP:
            if self.lineup_since is None:
                self.lineup_since = now
            self.lineup_reads += 1
            if {"阵容筛选标题", EXIT} <= visible:
                self.close_reads += 1
            else:
                self.close_reads = 0
            self.lineup_reason = ""
            action = self.choose(visible, obs.lineup_box, frame, matcher, now)
            # Slow reads or a continuously animated strip can prevent each
            # individual evidence streak from completing. Never infer "empty".
            waiting = 0 if self.lineup_since is None else now - self.lineup_since
            if action is None and waiting >= 4:
                reason = self.lineup_reason or self.note or "等待页面稳定"
                self.note = reason + ("，未核对到关闭入口" if self.close_reads < 2 else "")
                if waiting >= 8 and self.lineup_reads >= 4 and self.close_reads >= 2:
                    return self.reopen(reason)
            return action
        action = self.navigator.next_action(obs, self.mode)
        if (
            scene == REGULAR_MENU
            and self.last_scroll is not None
            and now - self.last_scroll < 0.6
        ):
            return None
        if action == "滚回顶部":
            if self.missing_stage_since is None:
                self.missing_stage_since = now
            if obs.scroll_section != "下段" and now - self.missing_stage_since < 0.8:
                return None
            if self.last_scroll is not None and now - self.last_scroll < 1.4:
                return None
            if self.scroll_attempts >= 2:
                raise TimeoutError("常规玩法已回顶两次，仍未识别到挂机关卡")
        elif scene != DIRECTORY:
            self.missing_stage_since = self.last_scroll = None
            self.scroll_attempts = 0
        return action

    def choose(self, visible, box, frame, matcher, now):
        self.note = ""
        page = lineup_page(frame) if frame is not None else None
        if self.before_next is not None and page is not None:
            if page_motion(self.before_next, page) == 1:
                self.turn_seen = True
        if OFF in visible and ON not in visible:
            if self.filter_clicked is None:
                self.reset_list()
                self.filter_clicked = now
                return OFF
            return self.uncertain(visible, now, "等待已拥有筛选生效")
        if ON not in visible or OFF in visible or not box or frame is None:
            self.previous = self.evaluated = None
            return self.uncertain(visible, now, "未确认已拥有筛选或阵容位置")
        if self.filter_clicked is not None and now - self.filter_clicked < 0.6:
            self.interrupt_observation()
            return None
        self.filter_clicked = None
        portraits = crop(frame, box)
        if not portraits.size:
            return self.uncertain(visible, now, "阵容位置无效")
        strip = cv2.resize(portraits, (100, 24), interpolation=cv2.INTER_AREA)
        has_next = "下一阵容" in visible
        if has_next:
            self.had_next = True
        if visible & {"一键采用", "下一阵容", "手动战斗", "录像"}:
            self.had_content = True
        if "一键采用" not in visible:
            self.previous = self.evaluated = None
            # The box is a layout hint even on an empty page. Detailed portrait
            # textures veto an empty result without requiring a known hero.
            gray = cv2.cvtColor(portraits, cv2.COLOR_BGR2GRAY)
            if gray.std() >= 40 or cv2.countNonZero(cv2.Canny(gray, 50, 120)) > gray.size * .09:
                self.had_content = True
            if self.had_content or self.before_next is not None:
                return self.uncertain(visible, now, "检测到阵容内容，未确认一键采用")
            if not {"阵容筛选标题", EXIT} <= visible:
                return self.uncertain(visible, now, "阵容页尚未显示完整")
            self.note = "正在核对空列表"
            if self.confirmed("空列表", now, strip):
                self.exit_reason = self.note = "已确认筛选后列表为空"
                self.exiting = True
                return EXIT
            return None
        # A submission is not confirmation. A transition may already be over
        # on the first fresh frame, or only be visible during the slide.
        previous, self.previous = self.previous, page
        visibility, self.last_visibility = self.last_visibility, face_visibility(strip)
        if page_motion(previous, page) != 0 or visibility != self.last_visibility:
            self.evidence = self.evaluated = None
            self.lineup_reason = ("头像加载状态持续变化" if visibility is not None and
                                  visibility != self.last_visibility else "等待作业页面稳定")
            return None
        if self.before_next is not None:
            if not self.turn_seen:
                self.lineup_reason = "尚未看到作业页面切换"
                if now - self.turn_time >= 2.5 and has_next and self.turn_retries < 1:
                    return "下一阵容"
                return None
            if now - self.turn_time < .4:
                return None
            self.before_next = None
            self.turn_retries = 0
            self.index += 1
            self.had_next = has_next
            self.evidence = None
            self.evaluated = None
        skip = self.index < (self.seek or 0) or (
            self.skip_manual and "手动战斗" in visible
        )
        if not skip:
            if page_motion(self.evaluated, page) != 0:
                self.evidence = None
                self.lineup_reason = "正在确认作业页面未切换"
                cards = matcher.recognize(frame, box)
                self.usable = acceptable(cards, self.levels)
                self.evaluated = page
                return None  # Verify on a fresh frame after expensive recognition.
            if self.usable:
                self.evidence = None
                return "一键采用"
        reason = ("本轮已尝试" if self.index < (self.seek or 0)
                  else "跳过手动阵容" if skip else "角色拥有情况或练度不符合")
        self.note = reason
        if has_next and self.index < 29:
            self.evidence = None
            return "下一阵容"
        if self.index < 29 and self.had_next:
            return self.uncertain(visible, now, "翻页按钮消失，无法确认末页")
        if self.index == 0 and not self.rechecked:
            return self.uncertain(visible, now, reason + "，首组未见翻页按钮")
        if EXIT not in visible:
            self.evidence = None
            return None
        self.note = reason + "，正在核对末页"
        if self.confirmed((self.index, reason), now, page, seconds=2):
            self.exiting = True
            end = "已达到 30 组检查上限" if self.index >= 29 else "连续未见下一阵容"
            self.exit_reason = self.note = f"第 {self.index+1} 组 · {reason} · {end}"
            return EXIT
        return None

    def submitted(self, obs, action, now=None):
        now = time.monotonic() if now is None else now
        self.navigator.submitted(obs, action, now)
        self.record_submission(obs, action, now)

    def record_submission(self, obs, action, now):
        """Update battle state after the owning task has notified navigation."""
        if obs.scene == DISCONNECTED:
            self.transition.reconnected(now)
            self.interrupt_observation()
            self.pending = None
            self.before_next = self.filter_clicked = None
            self.scroll_attempts = 0
            return
        if obs.dismiss_hint:
            self.transition.sent(now)
            return
        self.transition.reset()
        if obs.scene == LINEUP:
            if action == "下一阵容":
                self.turn_retries += int(self.before_next is not None)
                self.before_next, self.previous = self.previous, None
                self.evaluated = None
                self.turn_time = now
                self.turn_seen = False
            self.lineup_since = None
            self.lineup_reads = self.close_reads = 0
        if action == "滚回顶部":
            self.scroll_attempts += 1
            self.last_scroll = now
        if action not in (OFF, "下一阵容", "滚回顶部"):
            self.pending = (obs.scene, action)


def run(args, settings, log=print, control=None):
    adb = getattr(args, "adb", None) or (str(ADB) if ADB.exists() else "adb")
    device = for_task(control, adb, args.serial)
    _, levels = read_roster()
    task = getattr(args, "resume_task", None) or Push(
        args.mode, levels, args.failures, settings.get("skip_manual", True)
    )
    yield_at = getattr(args, "yield_at", None)
    task.navigator.edges = getattr(device, "edge_recovery", task.navigator.edges)
    vision = getattr(type(device), "recognizer", Recognizer)(ROOT, BASE / "templates")
    if not vision.examples:
        raise ValueError("缺少场景识别资源，请将 AJA 完整包重新解压到新文件夹")
    matcher = LineupMatcher(vision.hero_matcher, log).load()
    deadline = time.monotonic() + 20
    last_scene = None
    last_note = None
    last_generation = None
    actions = 0
    while True:
        if control and control.stopped.is_set():
            return
        if control and control.paused.is_set():
            paused_at = time.monotonic()
            if hasattr(control, "acknowledge_pause"):
                control.acknowledge_pause()
            while control.paused.is_set():
                if control.stopped.wait(0.1):
                    return
            deadline = time.monotonic() + 20
            if task.filter_clicked is not None:
                task.filter_clicked += time.monotonic() - paused_at
            task.interrupt_observation()
            task.transition.last_box = task.transition.loading_since = None
            task.navigator.retry_box = task.navigator.unexpected = None
            last_scene = None
        epoch = control.epoch if control else 0
        frame = device.read(vision)
        generation = getattr(device, "generation", None)
        if frame is None or generation != last_generation:
            task.interrupt_observation()
            last_generation = generation
        if frame is None:
            continue
        obs = task.navigator.observe(vision, frame, args.mode)
        device.diagnose(obs, frame)
        if control and (
            epoch != control.epoch
            or control.paused.is_set()
            or control.stopped.is_set()
        ):
            continue
        now = time.monotonic()
        detail = f"点击{task.pending[1]}后" if task.pending else ""
        if obs.scene == LINEUP and task.lineup_since is not None and now >= deadline:
            detail += f"通关阵容已核对 {task.lineup_reads} 帧 · {task.note or task.lineup_reason or '条件不足'} · "
        if now >= deadline or task.transition.recovering:
            obs = task.navigator.stalled_page(obs, vision, frame)
        deadline = task.transition.check_deadline(
            obs, now, deadline, log, detail + "未确认页面变化"
        )
        display_scene = obs.display_scene
        if display_scene != last_scene:
            last_scene = display_scene
            if hasattr(control, "update_scene"):
                control.update_scene(display_scene)
            route = (
                task.navigator.path(display_scene, args.mode)
                if display_scene not in {HOSTED, HOST_DIALOG}
                else None
            )
            log(
                task.navigator.route_note
                or " → ".join(
                    [display_scene or "识别中"] + [dest for _, dest in route or []]
                )
            )
        if (
            yield_at is not None
            and now >= yield_at
            and not obs.dismiss_hint
            and obs.scene == AUTO_BATTLE
            and not task.exiting
            and args.run
        ):
            # Leave the screen to the next task. Only logical push progress
            # survives the handoff; coordinates and in-flight actions expire.
            task.pending = None
            task.transition.reset()
            task.reset_list()
            task.failure_seen = False
            log("悬赏复查到期，暂存当前推图进度")
            return task
        if obs.scene in {AUTO_BATTLE, MANUAL_BATTLE} and not obs.dismiss_hint:
            deadline = now + 20
            task.pending = None
            task.failure_seen = False
            task.transition.reset()
            if control and control.demo and obs.scene == AUTO_BATTLE:
                log("已确认自动战斗中，演示结束，游戏继续自动战斗。")
                return
            if control:
                control.stopped.wait(0.4)
            continue
        if control and control.demo and obs.scene in (FAIL, WIN):
            log("已到战斗结算，演示结束。")
            return
        previous_state = vars(task).copy()
        action = task.decide(obs, frame, matcher, now)
        note = (task.index, task.note) if obs.scene == LINEUP and task.note else None
        if note and note != last_note:
            scores = " · ".join(
                f"{h.name} {h.score:.0%}" for h in obs.elements
                if h.name in ("一键采用", "下一阵容", "手动战斗", ON, OFF, "关闭阵容")
            )
            elapsed = now - task.lineup_since if task.lineup_since is not None else 0
            timing = f" · {elapsed:.1f} 秒核对 {task.lineup_reads} 帧" if elapsed >= 3 else ""
            log(f"阵容 {task.index+1} · {task.note}" + timing + (" · " + scores if scores else ""))
        last_note = note
        if action == "完成":
            if task.cleared_modes:
                log("两个挑战入口均已消失，推图全部完成" if len(task.cleared_modes) == 2
                    else args.mode + "入口已消失，本轮跳过")
                return task.cleared_modes
            log((task.exit_reason or "本模式结束") + "，已退出")
            return
        hit = obs.action_hit(action)
        swipe = (360, 340, 360, 995, 380) if action == "滚回顶部" else None
        if not swipe and not hit:
            continue
        if control and (
            epoch != control.epoch
            or control.paused.is_set()
            or control.stopped.is_set()
        ):
            vars(task).update(previous_state)
            continue
        if actions >= 12 and control and control.demo:
            raise RuntimeError("演示达到 12 步上限")
        control_name = f"（{hit.name}）" if hit and hit.name != action else ""
        retry = task.navigator.retry_note(obs, action)
        gesture_label = (
            f"{display_scene} · {action}{control_name}{retry}  连续失败 {task.failures}"
        )
        if not args.run:
            log(gesture_label)
            return
        if hasattr(control, "submit") and not control.submit(epoch):
            vars(task).update(previous_state)
            continue
        if swipe:
            if not device.swipe(*swipe, label=gesture_label):
                vars(task).update(previous_state)
                continue
        else:
            if not device.tap(hit.box, label=gesture_label):
                vars(task).update(previous_state)
                continue
        actions += 1
        task.submitted(obs, action)
        deadline = time.monotonic() + (60 if action == "开始游戏" or obs.scene == DISCONNECTED else 20)


def main():
    config = BASE / "game_bot_config.json"
    settings = (
        json.loads(config.read_text(encoding="utf8")).get("push_settings", {})
        if config.exists()
        else {}
    )
    parser = argparse.ArgumentParser(description="MuMu 单模式推图，默认仅预览下一步")
    parser.add_argument("mode", choices=LINEUP_MODES)
    parser.add_argument(
        "--failures",
        type=int,
        choices=(1, 2, 3),
        default=settings.get("retry_count", 2),
    )
    parser.add_argument("--serial")
    parser.add_argument("--run", action="store_true")
    args = parser.parse_args()
    run(args, settings)


if __name__ == "__main__":
    main()
