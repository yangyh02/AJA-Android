"""Mailbox, friend gifts, card flips and goddess trials. Only confirmed actions change intent."""

from merlin.bounty import green
from merlin.home import WISH, CRAFT, RAW, SHORT, ENOUGH
import cv2
from recognition import FLIP, RACE_EVENT, OTHER_EVENT, RACE_OPTIONS
from merlin.lineup import LineupMatcher
from merlin.roster_data import read_roster
from merlin.tasks.push import Push, FAIL
from merlin.tasks.daily import DONE, DailyTask, run_task
from recognition import (
    DREAM,
    CHASE,
    CHASE_BUY,
    CHASE_FORM,
    CHASE_END,
    DREAM_FORM,
    DREAM_BUY,
    DREAM_FIGHT,
    DREAM_END,
    DISMISS,
    DISCONNECTED,
    BATTLE_SCENES,
    LINEUP,
    EXIT,
    LOADING,
    LOGIN,
    MONTH_REWARD,
    MAIL,
    FRIENDS,
    TRIAL,
    TRIAL_FORM,
    TRIAL_WIN,
    TRIAL_SWEEP,
    STAGE_REWARD, Hit,
    crop,
)

COLLECT = {
    MAIL: ("阅读全部", "已经领取全部"),
    FRIENDS: ("一键赠礼并收取", "赠礼已完成"),
}


class LoginTask(DailyTask):
    """Wait through startup, then hand the first playable scene to the queue."""

    initial_timeout = 150
    portrait_wait = 30

    def __init__(self, log):
        super().__init__("家园", log, task_scenes=(LOGIN, MONTH_REWARD))
        self.guard.loading_left = self.initial_timeout

    def timeout_detail(self):
        return "游戏登录状态，请检查游戏更新、账号登录或验证提示"

    def timeout_after(self, action):
        return self.initial_timeout if action == "开始游戏" else 45

    def decide(self, obs, frame, vision, now):
        if (
            obs.scene
            and obs.scene not in (LOGIN, MONTH_REWARD, LOADING, DISCONNECTED)
            and not obs.dismiss_hint
        ):
            return DONE
        return super().decide(obs, frame, vision, now)


class CollectTask(DailyTask):
    def __init__(self, goal, log):
        super().__init__(goal, log)
        self.attempts = 0
        self.retry_at = 0

    def reward_chain(self, scene):
        return self.attempts > 0

    def decide(self, obs, frame, vision, now):
        # A reward overlay can leave the title and green button visible.
        # Check for its close hint before accepting a partly visible mailbox.
        if (
            self.goal == obs.scene == MAIL
            and not obs.dismiss_hint
            and not obs.context_note
            and not obs.action_hit(EXIT)
            and obs.action_hit(COLLECT[MAIL][0])
        ):
            obs.dismiss_hint = vision.find_dismiss(frame, frame.shape[1::-1])
        return super().decide(obs, frame, vision, now)

    def plan(self, obs, frame, vision, now):
        if obs.scene != self.goal:
            return self.navigate(obs, now)
        action, done = COLLECT[self.goal]
        active = obs.action_hit(action)
        enabled = active and green(crop(frame, active.box))
        if not obs.action_hit(EXIT):
            # The back arrow can lie outside its search strip on tall phones.
            # Require two stable reads of the actual action. Never guess an exit.
            if (
                self.goal != MAIL
                or not enabled
                or not obs.action_hit(MAIL)
                or obs.action_hit(done)
                or obs.context_note
            ):
                self.previous = None
                return None
            if not self.stable((MAIL, action, active.box)):
                return None
        if enabled and now >= self.retry_at and self.attempts < 2:
            return action
        completed = obs.action_hit(done)
        if completed and not enabled and not green(crop(frame, completed.box)):
            if self.stable((self.goal, done)):
                return EXIT
        return None

    def on_action(self, obs, action, frame, now):
        if action == COLLECT[self.goal][0]:
            self.attempts += 1
            self.retry_at = now + 4
            return
        super().on_action(obs, action, frame, now)


class RewardTask(DailyTask):
    def reward_chain(self, scene):
        return True

    def decide(self, obs, frame, vision, now):
        if obs.scene in (self.goal, STAGE_REWARD) and not obs.dismiss_hint:
            obs.dismiss_hint = vision.find_dismiss(frame, frame.shape[1::-1])
        return super().decide(obs, frame, vision, now)

    def target(self, obs, key, box):
        obs.elements.append(Hit(key, 1., .9, box, ("操作按钮",)))
        return key


class DailyRewardsTask(RewardTask):
    def __init__(self, log):
        super().__init__("任务-每日任务", log)
        self.claims=0
        self.last_reward=False
        self.absent=None

    def plan(self, obs, frame, vision, now):
        if obs.scene != self.goal:
            self.absent=None
            return self.navigate(obs,now)
        home=vision.home
        if not obs.action_hit("每日任务") or not obs.action_hit(EXIT):
            return None
        if self.last_reward:
            return EXIT if self.stable(EXIT) else None
        one=home.hit(frame,"一键领取")
        if one and green(crop(frame,one.box)):
            self.absent=None
            if self.claims>=3:
                raise TimeoutError("一键领取后按钮仍未消失")
            if self.stable(("一键领取",one.box)):
                return self.target(obs,"一键领取",one.box)
            return None
        if self.absent is None:
            self.absent=now
        if now-self.absent<.7 or not home.hit(frame,"末档积分",threshold=.79):
            return None
        if home.hit(frame,"阶段已领取",threshold=.92):
            return EXIT if self.stable("已领奖") else None
        # The 100-point label stays fixed even when the reward artwork changes.
        if self.stable("末档"):
            return self.target(obs,"领取大钻石",(563,82,82,100))

    def on_action(self,obs,action,frame,now):
        if action=="一键领取":
            self.claims+=1
        elif action=="领取大钻石":
            self.last_reward=True
        else:
            return super().on_action(obs,action,frame,now)
        self.until=now+1.15


class IdleRewardsTask(RewardTask):
    def __init__(self, log):
        super().__init__("挂机关卡",log,task_scenes=(STAGE_REWARD,))
        self.collected=False
        self.opened=0
        self.submitted_count=0
        self.last_free=None
        self.uncertain=None
        self.before=None

    def plan(self,obs,frame,vision,now):
        if obs.scene==STAGE_REWARD:
            if obs.action_hit("收获奖励") and self.stable("收获奖励"):
                return "收获奖励"
            return None
        if obs.scene!=self.goal:
            return self.navigate(obs,now)
        if not obs.action_hit(EXIT) or not obs.action_hit("排行榜"):
            return None
        home=vision.home
        glass=home.hourglass(frame) if hasattr(home,"hourglass") else home.hit(frame,"沙漏",threshold=.77)
        if not self.collected:
            if self.opened>=2:
                raise TimeoutError("未能打开挂机宝箱")
            if glass and self.stable("宝箱"):
                # Sparkles, the amount of gold and the lid change with idle time.
                return self.target(obs,"打开挂机宝箱",(284,868,139,84))
            return None
        if self.last_free==1 or self.submitted_count>=3:
            return EXIT if self.stable("免费结束") else None
        count=home.free_hourglass(frame) if glass else None
        if count==0 and self.stable("钻石"):
            self.log("沙漏已开始消耗钻石，结束免费领取")
            return EXIT
        if count and (self.last_free is None or count==self.last_free-1):
            self.uncertain=None
            if self.stable(("免费",count)):
                self.before=count
                return self.target(obs,"免费快速挂机",glass.box)
            return None
        if count != 0:
            self.previous=None
        if self.uncertain is None:
            self.uncertain=now
        if now-self.uncertain>=4:
            if not glass:
                reason = "未定位到沙漏"
            elif count is None:
                reason = "未能识别沙漏下方的免费标志和次数"
            else:
                reason = f"沙漏免费次数未按预期递减（上次 ×{self.last_free}，当前 ×{count}）"
            raise TimeoutError(reason + "，停止点击沙漏")

    def on_action(self,obs,action,frame,now):
        if action=="打开挂机宝箱":
            self.opened+=1
        elif action=="收获奖励":
            self.collected=True
        elif action=="免费快速挂机":
            self.last_free=self.before
            self.submitted_count+=1
            self.log(f"沙漏免费次数 ×{self.last_free}，已提交第 {self.submitted_count} 次")
        else:
            return super().on_action(obs,action,frame,now)
        self.uncertain=None
        self.until=now+1.25


class WishTask(DailyTask):
    """Let the wishlist choose the recipe, and make at most one batch per visit."""

    action_limit = 600

    def __init__(self, log):
        super().__init__(WISH, log, task_scenes=(*CRAFT, *RAW, SHORT, ENOUGH))
        self.returning = False
        self.wait_result = 0
        self.last_submit = None
        self.same_count = self.drags = self.trips = 0
        self.swipes = dict(DailyTask.swipes)

    def reward_chain(self, scene):
        return True

    def entered_scene(self, scene):
        self.drags = 0
        if scene in (WISH, "家园", "世界", SHORT):
            self.returning = False

    def plan(self, obs, frame, vision, now):
        scene = obs.scene
        hit = obs.action_hit
        if scene == WISH:
            if hit("愿望完成"):
                return EXIT if hit(EXIT) and self.stable("愿望完成") else None
            for action in ("领取奖励", "交付", "一键选择"):
                h = hit(action)
                if h:
                    if (
                        action == "领取奖励"
                        and self.last_submit == "领取奖励"
                        and now < self.wait_result
                    ):
                        return None
                    return action if self.stable((action, h.box)) else None
            return None
        if scene == SHORT:
            return "前往" if hit("前往") and self.stable("前往") else None
        if scene == ENOUGH:
            return "前往愿望单" if hit("前往愿望单") else None
        if scene in CRAFT or scene in RAW:
            if self.returning:
                if now < self.wait_result:
                    return None
                return EXIT if hit(EXIT) else None
            if scene in CRAFT:
                make = CRAFT[scene]
                if not hit(make):
                    return EXIT if now - self.entered > 2 and hit(EXIT) else None
                if not hit("倍率-10"):
                    for key in ("倍率-1", "倍率-5"):
                        if hit(key):
                            return key if self.stable(key) else None
                    return None
                if hit("自动未开"):
                    return "自动未开" if self.stable("自动未开") else None
                if not hit("自动开启"):
                    return None
                return make if self.stable(make) else None
            thumb = hit("数量滑块")
            if not thumb:
                return None
            x, y, w, h = thumb.box
            center = x + w // 2
            # Usable track is 160..503. Drag the knob, not the +/- controls.
            if not (207 <= center <= 251) or hit("零数量"):
                if self.drags >= 2:
                    raise RuntimeError("材料数量滑块未到约 20%，停止生产")
                self.swipes["调整材料数量"] = tuple(
                    map(str, (center, y + h // 2, 229, y + h // 2, 430))
                )
                return "调整材料数量" if self.stable(("拉动", center)) else None
            if hit(scene) and self.stable((scene, center)):
                return scene
            return None
        if scene == "世界":
            return "家园" if hit("家园") else None
        if scene == "家园":
            return WISH if hit(WISH) else None
        if hit(EXIT) and scene not in (LOGIN, MONTH_REWARD):
            return EXIT
        return self.navigate(obs, now)

    def on_action(self, obs, action, frame, now):
        if obs.scene not in (WISH, SHORT, ENOUGH, *CRAFT, *RAW) and action != WISH:
            return super().on_action(obs, action, frame, now)
        if action == "调整材料数量":
            self.drags += 1
        if action == "交付":
            self.trips = 0
        if action in RAW or action in CRAFT.values():
            self.returning = True
            self.trips += 1
            if self.trips >= 20:
                raise RuntimeError("多次生产仍无法交付，请检查材料与体力")
            self.wait_result = now + (3.5 if action in CRAFT.values() else 1.8)
        if action == "领取奖励":
            self.wait_result = now + 1.5
        self.same_count = self.same_count + 1 if self.last_submit == action else 1
        if self.same_count > (20 if action == "领取奖励" else 6):
            raise RuntimeError(action + "反复未生效，请检查愿望单画面")
        self.last_submit = action
        self.until = now + (0.55 if action.startswith("倍率") else 0.9)


class DreamTask(DailyTask):
    """Count only settlements following our own submitted battle or skip."""

    realm, form, purchase, result = DREAM, DREAM_FORM, DREAM_BUY, DREAM_END
    entry, count_key, default, unit = "挑战", "dream_count", 5, "场"
    offer = "购买1次迷梦之域挑战"
    action_limit = 700

    @property
    def initial_timeout(self):
        return 240 if self.started and not self.closed else 30

    def __init__(self, settings, log):
        super().__init__(
            self.realm,
            log,
            task_scenes=(self.purchase, self.form, DREAM_FIGHT, self.result),
        )
        self.limit = settings.get(self.count_key, self.default)
        if type(self.limit) is not int or not 1 <= self.limit <= 100:
            raise ValueError("迷梦挑战次数应为 1 到 100")
        self.completed = 0
        self.started = self.bought = self.closed = False
        self.request = None
        self.attempts = 0

    def timeout_after(self, action):
        if self.started and not self.closed:
            return 240
        return super().timeout_after(action)

    def on_reconnect(self):
        self.request = None

    def resume(self, now):
        self.request = None
        super().resume(now)

    def waiting_for_result(self, scene):
        return scene not in (self.result, DISCONNECTED, self.goal, LOGIN, MONTH_REWARD)

    def decide(self, obs, frame, vision, now):
        # Ignore unrelated combat controls and generic back arrows until settlement.
        if self.started and not self.closed and self.waiting_for_result(obs.scene):
            if not (
                obs.dismiss_hint
                and obs.dismiss_hint.name == DISMISS
                and now >= self.until
            ):
                self.previous = None
                return None
            if not self.stable(("结算", obs.dismiss_hint.box)):
                return None
            return EXIT
        if (
            obs.scene not in (None, self.goal, self.purchase, LOADING)
            or obs.dismiss_hint
        ):
            self.request = None
        return super().decide(obs, frame, vision, now)

    def plan(self, obs, frame, vision, now):
        if obs.scene == self.goal:
            if self.started:
                if not self.closed:
                    # A manual return or network interruption must not cause an extra paid run.
                    if now - self.entered > 2:
                        self.log("未核对到迷梦结算，停止追加挑战")
                        return EXIT
                    return None
                self.completed += 1
                self.log(
                    f"{self.realm}已完成 {self.completed}/{self.limit} {self.unit}"
                )
                self.started = self.closed = self.bought = False
                self.attempts = 0
                self.request = None
            if self.completed >= self.limit:
                return EXIT
            if self.request is not None and now - self.request < 3:
                return None
            if self.attempts >= 3:
                self.log("迷梦挑战未能进入布阵，结束本次任务")
                return EXIT
            hit = obs.action_hit(self.entry)
            if (
                hit
                and green(crop(frame, hit.box))
                and self.stable((self.entry, hit.box))
            ):
                return self.entry
            return None
        if obs.scene == self.purchase:
            ok = obs.action_hit("确认")
            if (
                self.request is not None
                and now - self.request <= 15
                and not self.bought
                and not self.started
                and self.completed < self.limit
                and ok
                and obs.action_hit("取消")
                and obs.action_hit(self.offer)
                and self.stable(("购买", ok.box))
            ):
                return "确认"
            return None
        if obs.scene == self.form:
            if self.started or self.completed >= self.limit:
                return None
            action = "跳过战斗" if obs.action_hit("跳过战斗") else "战斗"
            hit = obs.action_hit(action)
            if hit and self.stable((action, hit.box)):
                return action
            return None
        if obs.scene == DREAM_FIGHT:
            return None
        if obs.scene == self.result:
            return EXIT if obs.action_hit(EXIT) else None
        return self.navigate(obs, now)

    def submitted(self, obs, action, frame, now):
        super().submitted(obs, action, frame, now)
        if (
            self.started
            and action == EXIT
            and (
                obs.scene == self.result
                or (
                    obs.dismiss_hint
                    and obs.scene != self.form
                    and obs.dismiss_hint.name == DISMISS
                )
            )
        ):
            self.closed = True

    def on_action(self, obs, action, frame, now):
        if obs.scene == self.goal and action == self.entry:
            self.request = now
            self.attempts += 1
        elif obs.scene == self.purchase and action == "确认":
            self.bought = True
            self.request = None
            self.until = now + 1
        elif obs.scene == self.form and action in ("跳过战斗", "战斗"):
            self.started = True
            self.until = now + 1
        elif obs.scene == self.result and action == EXIT:
            self.until = now + 1
        else:
            super().on_action(obs, action, frame, now)


class ChaseTask(DreamTask):
    """Skip while the same formation title persists. Only settlement counts a round."""

    realm, form, purchase, result = CHASE, CHASE_FORM, CHASE_BUY, CHASE_END
    entry, count_key, default, unit = "五连追猎", "chase_count", 1, "轮"
    offer = CHASE
    action_limit = 4200

    def __init__(self, settings, log):
        super().__init__(settings, log)
        self.skip_attempts = 0

    def waiting_for_result(self, scene):
        return scene != self.form and super().waiting_for_result(scene)

    def plan(self, obs, frame, vision, now):
        if obs.scene == self.form:
            if self.closed or self.completed >= self.limit:
                return None
            if not obs.action_hit(self.form) or not obs.action_hit("跳过战斗"):
                return None
            if self.skip_attempts >= 35:
                raise TimeoutError("追猎布阵长时间未结束，请检查跳过战斗按钮")
            return "跳过战斗"
        return super().plan(obs, frame, vision, now)

    def on_action(self, obs, action, frame, now):
        super().on_action(obs, action, frame, now)
        if obs.scene == self.goal and action == self.entry:
            self.skip_attempts = 0
        if obs.scene == self.form and action == "跳过战斗":
            self.skip_attempts += 1
            self.until = now + 0.45


class FlipTask(DailyTask):
    """A flip consumes a key. Never touch the shop or the preview magnifier."""

    swipes = {**DailyTask.swipes, "展开第五项": ("367", "1162", "367", "992", "425")}
    action_limit = 10000
    # The upgrade animation leaves a matchable green button under its veil.
    # Require fresh, settled controls after every tap, never the original cards.
    COOLDOWN = 1.8
    SETTLE = .65

    def __init__(self, settings, control):
        super().__init__(FLIP, control.log, task_scenes=(RACE_EVENT, OTHER_EVENT))
        self.control = control
        self.choice = RACE_OPTIONS[settings.get("flip_race", 4)]
        self.swiped = self.picked = 0
        self.missing = self.balance = None
        self.unchanged = 0
        self.next_flip = 0
        self.settling = None

    def entered_scene(self, scene):
        self.missing = None
        if scene == FLIP:
            self.swiped = self.picked = 0

    def reward_chain(self, scene):
        return True

    def manual(self, reason):
        self.log(reason + "，暂停翻翻乐，请处理后继续")
        self.control.command("pause")

    def decide(self, obs, frame, vision, now):
        if obs.scene != FLIP or obs.dismiss_hint:
            self.missing = self.settling = None
        return super().decide(obs, frame, vision, now)

    def board_ready(self, frame, button, now):
        x, y, w, h = button.box
        if (now < self.next_flip or frame.shape[:2] != (1280, 720)
                or abs(x + w // 2 - 357) > 12 or abs(y + h // 2 - 1061) > 6
                or cv2.mean(frame[1030:1110, 160:560])[1] < 143
                or not green(crop(frame, button.box))):
            self.settling = None
            return False
        # Compare consecutive samples of the progress text and key counter.
        # Ambient effects, the nine changing cards and the Halo icon are outside.
        progress = frame[947:973, 288:456]
        counter = frame[1087:1117, 381:460]
        if (self.settling is None or now - self.settling[1] > 1.25
                or cv2.absdiff(progress, self.settling[2]).mean() > 7
                or cv2.absdiff(counter, self.settling[3]).mean() > 6):
            self.settling = [now, now, progress.copy(), counter.copy(), 1]
            return False
        self.settling[1] = now
        self.settling[4] += 1
        if self.settling[4] < 3 or now - self.settling[0] < self.SETTLE:
            return False
        if self.balance is not None and cv2.absdiff(counter, self.balance).mean() < 2.5:
            # Never turn a delayed response into a rapid series of inputs.
            if now < self.next_flip + 3:
                return False
            if self.unchanged:
                self.manual("翻牌后秘钥没有变化")
                return False
        return True

    def plan(self, obs, frame, vision, now):
        if obs.scene == OTHER_EVENT:
            if now - self.entered > 1.5 and self.stable(OTHER_EVENT):
                self.manual("遇到尚未支持的翻牌事件")
            return None
        if obs.scene == RACE_EVENT:
            hit = obs.action_hit(self.choice)
            if hit and self.stable((self.choice, hit.box)):
                if self.picked >= 2:
                    return self.manual("种族选择未生效")
                return self.choice
            if not hit:
                self.previous = None
                if (
                    self.choice == "放弃事件"
                    and not self.swiped
                    and now - self.entered >= 0.65
                    and obs.action_hit("不要亡灵")
                ):
                    return "展开第五项"
                if now - self.entered > 4:
                    return self.manual("无法核对选项位置")
            return None
        if obs.scene != FLIP:
            return self.navigate(obs, now)
        if not obs.action_hit(EXIT) or not obs.action_hit("翻翻乐"):
            self.missing = self.settling = None
            return None
        button = obs.action_hit("翻牌")
        if button:
            self.missing = None
            if not self.board_ready(frame, button, now):
                return None
            # Inside the lower edge of the actual green control. The old title
            # centre overlapped option 3 on the incoming event. The gap between
            # the initial third and fourth rows spans y=1106..1128 at 720p.
            button.box = (335, 1112, 44, 8)
            return "翻牌"
        self.settling = None
        if obs.action_hit("获取秘钥"):
            return EXIT if self.stable("获取秘钥") else None
        # A transition animation can briefly obscure the button.
        self.previous = None
        if obs.action_hit("日常任务"):
            since, count = self.missing or (now, 0)
            self.missing = (since, count + 1)
            if count >= 3 and now - since >= 2.5:
                return EXIT
        else:
            self.missing = None
        return None

    def resume(self, now):
        super().resume(now)
        self.swiped = self.picked = self.unchanged = 0
        self.balance = self.missing = self.settling = None
        self.next_flip = now + self.COOLDOWN

    def on_action(self, obs, action, frame, now):
        if action == "翻牌":
            counter = frame[1087:1117, 381:460]
            same = (
                self.balance is not None
                and cv2.absdiff(counter, self.balance).mean() < 2.5
            )
            self.unchanged = self.unchanged + 1 if same else 0
            self.balance = counter.copy()
            self.settling = None
            self.next_flip = now + self.COOLDOWN
        elif action == "展开第五项":
            self.swiped += 1
            self.until = now + 0.85
        elif action in RACE_OPTIONS:
            self.picked += 1
            self.until = now + 1.4
        else:
            super().on_action(obs, action, frame, now)


class TrialTask(DailyTask):
    def __init__(self, settings, log):
        super().__init__(
            TRIAL, log, task_scenes=(TRIAL_FORM, TRIAL_SWEEP, TRIAL_WIN, LINEUP)
        )
        self.settings = settings
        self.fight = self.matcher = self.last_note = None
        self.allow_refined = settings.get("trial_refined", False) is True
        self.currency = None
        self.used = set()
        self.opened = self.maxed = self.swept = False
        self.challenge = self.started = self.resolved = self.skip = False
        self.recheck_trial = self.reconnect_after_sweep = False
        self.crush_attempts = 0

    def reward_chain(self, scene):
        return self.swept or self.crush_attempts > 0

    def timeout_after(self, action):
        if self.navigator.trial_active and action not in (
            "自动挑战",
            "确认",
            "开始游戏",
        ):
            return 20
        return super().timeout_after(action)

    def start_fight(self):
        _, levels = read_roster()
        self.fight = Push(
            TRIAL_FORM,
            levels,
            self.settings.get("failures", 2),
            self.settings.get("skip_manual", True),
        )
        self.fight.navigator = self.navigator
        self.navigator.trial_active = True
        self.challenge = self.in_own_battle = True
        self.started = False

    def resume(self, now):
        super().resume(now)
        if self.fight:
            self.fight.interrupt_observation()

    def decide(self, obs, frame, vision, now):
        if self.crush_attempts and obs.scene == TRIAL and not obs.dismiss_hint:
            obs.dismiss_hint = vision.find_dismiss(frame, frame.shape[1::-1])
        if self.fight and (not obs.scene or obs.scene == LOADING or obs.dismiss_hint):
            self.fight.interrupt_observation()
        return super().decide(obs, frame, vision, now)

    def settlement(self, obs, frame, vision, now):
        if (
            self.navigator.trial_active
            and obs.scene == FAIL
            and obs.action_hit("再次挑战")
        ):
            return self.fight.decide(obs, frame, self.matcher, now)
        return super().settlement(obs, frame, vision, now)

    def on_reconnect(self):
        # A shared formation picture is a trial only after we requested one.
        self.navigator.resume_trial_form = self.challenge and not self.started
        if self.fight:
            self.fight.pending = self.fight.before_next = self.fight.filter_clicked = (
                None
            )
            self.fight.interrupt_observation()
        self.opened = self.maxed = False
        self.recheck_trial = True
        self.reconnect_after_sweep = self.swept

    def entered_scene(self, scene):
        if self.fight and scene in BATTLE_SCENES:
            self.fight.pending = None
            self.fight.failure_seen = False
        if scene == TRIAL and self.fight and self.fight.exiting:
            self.resolved = self.skip = True
            self.in_own_battle = self.navigator.trial_active = False
        if scene == LOGIN or (scene == TRIAL and self.recheck_trial):
            self.challenge = self.started = self.in_own_battle = False
            self.navigator.trial_active = False
            self.fight = None
        self.recheck_trial = False
        # Leaving the dialog invalidates its earlier balance check. An unknown
        # animation frame does not count as leaving the dialog.
        if scene != TRIAL_SWEEP and not (
            scene == TRIAL and self.pending == (TRIAL, "扫荡")
        ):
            self.opened = self.maxed = False

    def plan(self, obs, frame, vision, now):
        scene = obs.scene
        if scene == TRIAL_WIN:
            return EXIT if obs.action_hit(EXIT) else None
        if self.navigator.trial_active and scene in (TRIAL_FORM, LINEUP):
            if scene == LINEUP and self.matcher is None:
                self.matcher = LineupMatcher(vision.hero_matcher, self.log).load()
            action = self.fight.decide(obs, frame, self.matcher, now)
            if action == "自动挑战" and self.fight.adopted is not None:
                # Each later adoption requires traversing earlier pages again.
                # Repeated taps or retries of the same team grant no extra budget.
                index = self.fight.adopted
                self.action_limit = max(
                    self.action_limit,
                    DailyTask.action_limit + index * (index + 1) // 2 + 10 * index,
                )
            if (
                scene == LINEUP
                and self.fight.note
                and self.last_note != self.fight.note
            ):
                self.last_note = self.fight.note
                self.log(f"试炼阵容 {self.fight.index + 1} · {self.last_note}")
            return action
        if scene == TRIAL_SWEEP:
            if self.swept:
                return EXIT if self.reconnect_after_sweep else None
            if not self.opened:
                return EXIT
            if not self.maxed:
                return "最大" if obs.action_hit("最大") else None
            # The game fixes the currency when the panel opens. Max cannot
            # cross into premium badges. Only the sweep button is needed now.
            return "扫荡" if obs.action_hit("扫荡") else None
        if scene != TRIAL:
            return self.navigate(obs, now)
        if self.skip or (
            self.swept and (not self.allow_refined or "精致徽记" in self.used)
        ):
            return EXIT
        if self.challenge and not self.resolved:
            return None
        crush = obs.action_hit("一键碾压")
        if crush and not (self.resolved or self.swept):
            if self.crush_attempts >= 3:
                return None
            return "一键碾压" if self.stable(("碾压", crush.box)) else None
        challenge, sweep = obs.action_hit("挑战"), obs.action_hit("扫荡")
        if challenge and not sweep:
            if self.resolved:
                return EXIT if now - self.entered >= 1 else None
            if green(crop(frame, challenge.box)):
                return "挑战"
        if not sweep or challenge:
            return None
        counts = vision.read_trial(frame)
        # A failed read of the premium counter must not veto an ordinary sweep.
        normal = counts.normal
        refined = counts.refined if self.allow_refined and normal == 0 else None
        if not self.stable((scene, normal, refined)):
            return None
        self.log(counts.label)
        if normal is None or (not normal and self.allow_refined and refined is None):
            self.log("未确认可用徽记，跳过扫荡")
            return EXIT
        if normal > 0 and "普通徽记" not in self.used:
            self.currency = "普通徽记"
        elif (
            normal == 0
            and refined is not None
            and refined > 0
            and "精致徽记" not in self.used
        ):
            self.currency = "精致徽记"
        else:
            return EXIT
        self.log(f"使用{self.currency}扫荡")
        return "扫荡"

    def on_action(self, obs, action, frame, now):
        if obs.scene == TRIAL and action == "一键碾压":
            self.crush_attempts += 1
            self.until = now + 1.2
        elif obs.scene == TRIAL and action == "挑战":
            self.start_fight()
            self.pending = obs.scene, action
        elif self.navigator.trial_active and (
            obs.scene in (TRIAL_FORM, LINEUP)
            or (obs.scene == FAIL and action == "再次挑战")
        ):
            self.fight.record_submission(obs, action, now)
            self.started = action == "自动挑战"
            if obs.scene == FAIL:
                self.log(f"女神试炼 · 连续失败 {self.fight.failures} 次")
        elif (
            obs.scene in (TRIAL_WIN, "战斗结束-胜利", "战斗结束-失败")
            and action == EXIT
        ):
            self.resolved = True
            self.navigator.trial_active = False
            self.in_own_battle = False
            self.skip = obs.scene == "战斗结束-失败"
            self.pending = (obs.scene, action)
        elif obs.scene == TRIAL and action == "扫荡":
            self.opened = True
            self.reconnect_after_sweep = False
            self.swept = self.maxed = False
            self.pending = obs.scene, action
        elif obs.scene == TRIAL_SWEEP and action == "最大":
            self.maxed = True
            self.until = now + 0.55
        elif obs.scene == TRIAL_SWEEP and action == "扫荡":
            self.used.add(self.currency)
            self.opened = False
            self.swept = True
        else:
            super().on_action(obs, action, frame, now)


def run(goal, settings, serial, control):
    if goal == "挂机奖励":
        return run_task(IdleRewardsTask(control.log), settings, serial, control)
    if goal == "每日任务":
        return run_task(DailyRewardsTask(control.log), settings, serial, control)
    if goal == WISH:
        return run_task(WishTask(control.log), settings, serial, control)
    if goal == CHASE:
        return run_task(ChaseTask(settings, control.log), settings, serial, control)
    if goal == DREAM:
        return run_task(DreamTask(settings, control.log), settings, serial, control)
    if goal == FLIP:
        return run_task(FlipTask(settings, control), settings, serial, control)
    task = (
        TrialTask(settings, control.log)
        if goal == TRIAL
        else CollectTask(goal, control.log)
    )
    return run_task(task, settings, serial, control)
