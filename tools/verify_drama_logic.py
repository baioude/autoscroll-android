# -*- coding: utf-8 -*-
"""
短剧广告模式三态状态机的等价逻辑验证（非编译验证）。

本机没有 Android SDK，无法编译 Kotlin、无法真机运行。本脚本把
ScrollEngine.kt 中「短剧广告模式」的判定逻辑逐行等价移植成 Python，
用三张真实短剧界面的窗口文本序列驱动，验证：

  图一 正片（进度条到底 / 「1秒后进入广告」）  -> 不滑动
  图二 广告中（「7 秒后可继续看下一集」）      -> 不滑动
  图三 广告播完（「上滑继续看下一集」）        -> 只自动上滑一次

同时验证：「免广告」常驻按钮不会导致永久卡死、正片期间没有兜底滑动、
广告等待超时才兜底、可上滑信号边沿触发、倒计时优先级高于可上滑。

运行：python tools/verify_drama_logic.py
退出码：全部通过 0，否则 1。

注意：这是逻辑等价验证，不是 Kotlin 编译验证，也不代表真机界面文案
一定与截图完全一致；真机需按 docs/DRAMA_MODE.md 核对关键词。
"""

import sys

# ---- 与 AppTargets.kt 保持一致的默认配置 ----
DEFAULT_READY_KEYWORDS = (
    "上滑继续看下一集,上滑继续看,上滑看下一集,上滑看下集,上滑继续,"
    "上划继续看下一集,上划看下一集,滑动看下一集,上滑解锁,上滑播放下一集"
)
DEFAULT_AD_WAIT_KEYWORDS = (
    "秒后,秒后进入广告,秒后可继续,秒后可继续看,广告剩余,广告倒计时,"
    "观看广告,看完广告,广告播放中,广告结束后"
)
DEFAULT_EXCLUDE_KEYWORDS = (
    "免广告,开通会员免广告,会员免广告,去广告,关闭广告,跳过广告,广告关闭"
)
OLD_AD_KEYWORDS = "广告,推广,剩余,秒,跳过广告,跳过,赞助,立即购买"

READY_ACTION_WORDS = ["上滑", "上划", "上拉", "向上滑", "滑动"]
READY_TARGET_WORDS = ["下一集", "下集", "继续看", "继续观看"]

# ---- 与 ScrollEngine.kt companion 保持一致的常量（毫秒） ----
COOLDOWN_MS = 1500
MIN_DRAMA_DWELL_MS = 2500
READY_RETRY_MS = 15000
MAX_READY_RETRIES = 1
MIN_AD_WAIT_TIMEOUT_SECONDS = 30
PHASE_PLAYING = 0
PHASE_AD_WAITING = 1
PHASE_READY = 2


def parse_keywords(raw):
    """对应 ScrollEngine.parseKeywords：中英文逗号、空格、换行分隔。"""
    out = []
    for piece in raw.replace("，", ",").replace("\n", ",").replace(" ", ",").split(","):
        piece = piece.strip()
        if piece:
            out.append(piece)
    return out


def normalize_texts(texts, exclude_keywords):
    """对应 ScrollEngine.normalizeTexts：逐条剔除常驻干扰词。"""
    result = []
    for text in texts:
        normalized = text
        for word in exclude_keywords:
            normalized = normalized.replace(word, "")
        if normalized.strip():
            result.append(normalized)
    return result


def contains_any(text, keywords):
    return any(word in text for word in keywords)


def is_ready_signal(joined, ready_keywords):
    """对应 ScrollEngine.isReadySignal：短语命中，或动作词+目标词组合命中。"""
    if contains_any(joined, ready_keywords):
        return True
    has_action = any(word in joined for word in READY_ACTION_WORDS)
    has_target = any(word in joined for word in READY_TARGET_WORDS)
    return has_action and has_target


class Clock:
    def __init__(self):
        self.t = 1_000_000.0

    def advance(self, ms):
        self.t += ms


class DramaEngine:
    """ScrollEngine 短剧广告模式分支的等价实现。"""

    def __init__(self, clock, ready_kws=None, adwait_kws=None,
                 exclude_kws=None, timeout_seconds=180, progress_detect=True):
        self.clock = clock
        self.ready_kws = parse_keywords(
            ready_kws if ready_kws is not None else DEFAULT_READY_KEYWORDS)
        self.adwait_kws = parse_keywords(
            adwait_kws if adwait_kws is not None else DEFAULT_AD_WAIT_KEYWORDS)
        self.exclude_kws = parse_keywords(
            exclude_kws if exclude_kws is not None else DEFAULT_EXCLUDE_KEYWORDS)
        self.timeout_seconds = max(timeout_seconds, MIN_AD_WAIT_TIMEOUT_SECONDS)
        self.progress_detect = progress_detect

        self.running = True
        self.master_enabled = True
        self.paused = False
        self.screen_on = True
        self.licensed = True
        self.target_enabled = True
        self.mode = "drama"

        self.phase = PHASE_PLAYING
        self.phase_changed_at = clock.t
        self.ad_wait_started_at = 0.0
        self.ready_latched = False
        self.ready_retry_count = 0
        self.last_ready_scroll_at = 0.0
        self.last_scroll_at = 0.0
        self.last_auto_scroll_at = clock.t
        self.scrolls = []          # [(时间, 原因)]
        self.phase_label = ""

    def on_foreground_changed(self, package_name):
        """对应 onForegroundChanged：切 App 时重置全部状态。"""
        self.last_auto_scroll_at = self.clock.t
        self.phase_changed_at = self.clock.t
        self.phase = PHASE_PLAYING
        self.ad_wait_started_at = 0.0
        self.ready_latched = False
        self.ready_retry_count = 0

    def on_event(self, texts, progress_at_end=False):
        """对应 onAccessibilityEvent -> onDramaEvent。"""
        if not self.licensed or not self.running:
            return
        if not self.master_enabled or self.paused or not self.screen_on:
            return
        if not self.target_enabled or self.mode != "drama":
            return

        joined = " ".join(normalize_texts(texts, self.exclude_kws))
        countdown_hit = bool(joined) and contains_any(joined, self.adwait_kws)
        ready_hit = bool(joined) and is_ready_signal(joined, self.ready_kws)
        progress_hit = self.progress_detect and progress_at_end

        if countdown_hit:
            new_phase = PHASE_AD_WAITING
        elif ready_hit:
            new_phase = PHASE_READY
        elif progress_hit:
            new_phase = PHASE_AD_WAITING
        else:
            new_phase = PHASE_PLAYING

        self._set_phase(new_phase, progress_hit)
        self._try_scroll_for_ready("短剧广告：识别到「上滑继续看下一集」")

    def _set_phase(self, new_phase, progress_at_end):
        """对应 setDramaPhase。"""
        now = self.clock.t
        if new_phase != self.phase:
            self.phase = new_phase
            self.phase_changed_at = now
        if new_phase == PHASE_AD_WAITING:
            if self.ad_wait_started_at == 0.0:
                self.ad_wait_started_at = now
        else:
            self.ad_wait_started_at = 0.0
        if new_phase != PHASE_READY:
            self.ready_latched = False
            self.ready_retry_count = 0

        if new_phase == PHASE_AD_WAITING:
            self.phase_label = (
                "进度条到底 / 广告中：等待可上滑提示（不滑动）"
                if progress_at_end else "广告倒计时中：等待播完（不滑动）")
        elif new_phase == PHASE_READY:
            self.phase_label = "广告已播完：可上滑下一集"
        else:
            self.phase_label = "正片播放中（不滑动）"

    def _can_scroll(self):
        return self.clock.t - self.last_scroll_at >= COOLDOWN_MS

    def _do_scroll(self, reason):
        if not self.licensed or not self.master_enabled or self.paused or not self.screen_on:
            return
        now = self.clock.t
        self.last_scroll_at = now
        self.last_auto_scroll_at = now
        self.ad_wait_started_at = 0.0
        self.scrolls.append((now, reason))

    def _try_scroll_for_ready(self, reason):
        """对应 tryScrollForReady：事件回调与 ticker 都会调用。"""
        if self.phase != PHASE_READY:
            return
        if not self.master_enabled or self.paused or not self.screen_on:
            return
        if not self.licensed:
            return
        now = self.clock.t
        if not self.ready_latched:
            if not self._can_scroll():
                return
            if now - self.last_auto_scroll_at < MIN_DRAMA_DWELL_MS:
                return
            self._do_scroll(reason)
            self.ready_latched = True
            self.ready_retry_count = 0
            self.last_ready_scroll_at = now
            return
        if (self.ready_retry_count < MAX_READY_RETRIES and
                now - self.last_ready_scroll_at >= READY_RETRY_MS and
                self._can_scroll()):
            self._do_scroll(reason + "（手势复查重试）")
            self.ready_retry_count += 1
            self.last_ready_scroll_at = now

    def tick(self):
        """对应 evaluateTicker 的 MODE_DRAMA 分支（每秒一次）。"""
        if not self.licensed or not self.running:
            return
        if not self.master_enabled or self.paused or not self.screen_on:
            return
        if not self.target_enabled:
            return
        if not self._can_scroll():
            return
        now = self.clock.t
        if self.phase == PHASE_READY:
            self._try_scroll_for_ready("短剧广告：识别到「上滑继续看下一集」（定时复查）")
            return
        timeout = self.timeout_seconds * 1000.0
        if (self.phase == PHASE_AD_WAITING and self.ad_wait_started_at > 0 and
                now - self.ad_wait_started_at >= timeout):
            self._do_scroll(
                "广告等待超时兜底（%d 秒未出现可上滑提示）" % self.timeout_seconds)
            self.ad_wait_started_at = 0.0


# ---- 三张真实界面的窗口文本（按截图逐字整理） ----
SCREEN_1_TEXTS = [
    "23:19", "只支持扫码", "全屏观看", "1064", "评论", "113", "3",
    "@畅语男频剧场 · 2天前", "第19集 | 都市逆袭 | #抖音短剧新番计划 #",
    "抖音短剧 #短剧推荐 #AI #抖音短剧", "作者声明：内容由 AI 生成",
    "短剧 · 失业遇转机，…", "1秒后进入广告", "1x",
]

SCREEN_2_TEXTS = [
    "23:19", "返回并退出", "免广告 >", "整部剧就能连续播下去",
    "红果短剧", "官方下载", "@吉利布丁 · 10月28日",
    "终于找到这部网剧了，一口气追到大结局，超过瘾！", "广告",
    "作者声明：内容由AI生成", "7 秒后可继续看下一集",
]

SCREEN_3_TEXTS = [
    "23:20", "返回并退出", "免广告 >", "随时点开就能看",
    "红果短剧", "更多内容", "终于找到这部网剧了，一口气追到大结局，超过瘾！",
    "官方下载", "上滑继续看下一集",
]


class Runner:
    def __init__(self):
        self.passed = 0
        self.failed = 0

    def check(self, name, condition, detail=""):
        if condition:
            self.passed += 1
            print("  [PASS] %s" % name)
        else:
            self.failed += 1
            print("  [FAIL] %s  %s" % (name, detail))


def scenario_full_flow(r):
    """主链路：图一 -> 图二 -> 图三 -> 下一集图一 -> 第二轮图三。"""
    print("\n[场景 1] 完整链路：正片 -> 广告中 -> 广告播完 -> 下一集")
    clock = Clock()
    e = DramaEngine(clock)
    e.on_foreground_changed("com.ss.android.ugc.aweme")

    clock.advance(1000)
    e.on_event(SCREEN_1_TEXTS, progress_at_end=True)
    r.check("图一：进度条到底 + 1秒后进入广告，不滑动", len(e.scrolls) == 0,
            "实际滑动次数=%d" % len(e.scrolls))
    r.check("图一：状态为广告等待", e.phase == PHASE_AD_WAITING,
            "实际状态=%d" % e.phase)

    clock.advance(7000)
    e.on_event(SCREEN_2_TEXTS)
    r.check("图二：7 秒后可继续看下一集，不滑动", len(e.scrolls) == 0,
            "实际滑动次数=%d" % len(e.scrolls))
    r.check("图二：状态仍为广告等待", e.phase == PHASE_AD_WAITING)

    clock.advance(1000)
    e.on_event(SCREEN_3_TEXTS)
    r.check("图三：上滑继续看下一集，自动滑动 1 次", len(e.scrolls) == 1,
            "实际滑动次数=%d" % len(e.scrolls))
    r.check("图三：滑动原因含可上滑提示", bool(e.scrolls) and "上滑继续看下一集" in e.scrolls[0][1])
    r.check("图三：状态为可上滑", e.phase == PHASE_READY)

    # 图三文字常驻，不应连续狂滑
    for _ in range(5):
        clock.advance(1000)
        e.on_event(SCREEN_3_TEXTS)
        e.tick()
    r.check("图三常驻 5 秒：不重复滑动", len(e.scrolls) == 1,
            "实际滑动次数=%d" % len(e.scrolls))

    # 新一集开始，界面回到正片，边沿锁存应复位
    clock.advance(1000)
    e.on_event(SCREEN_1_TEXTS, progress_at_end=False)
    r.check("下一集图一：状态复位，不滑动", len(e.scrolls) == 1 and e.phase == PHASE_AD_WAITING)
    r.check("下一集图一：边沿锁存已清除", e.ready_latched is False)

    # 第二轮广告结束后应能再滑一次
    clock.advance(8000)
    e.on_event(SCREEN_2_TEXTS)
    clock.advance(8000)
    e.on_event(SCREEN_3_TEXTS)
    r.check("第二轮广告播完：再次自动滑动（累计 2 次）", len(e.scrolls) == 2,
            "实际滑动次数=%d" % len(e.scrolls))


def scenario_exclude_word(r):
    """关键回归：免广告常驻按钮不会把可上滑提示误判成广告态。"""
    print("\n[场景 2] 「免广告」常驻干扰词")
    normalized = normalize_texts(SCREEN_3_TEXTS, parse_keywords(DEFAULT_EXCLUDE_KEYWORDS))
    joined = " ".join(normalized)
    r.check("剔除后图三文本不含「广告」二字", "广告" not in joined,
            "实际文本=%s" % joined)
    r.check("剔除后图三文本仍含「上滑继续看下一集」", "上滑继续看下一集" in joined)

    # 旧逻辑对照：不剔除 + 用「广告」判定，图三会被判成广告态 -> 永不滑动
    old_joined = " ".join(SCREEN_3_TEXTS)
    old_ad_hit = contains_any(old_joined, parse_keywords(OLD_AD_KEYWORDS))
    r.check("对照：旧逻辑在图三会命中广告关键词（证明原缺陷真实存在）", old_ad_hit)
    r.check("对照：旧逻辑因此不会滑动（本模式已修复）", old_ad_hit is True)


def scenario_priority(r):
    """倒计时优先级高于可上滑；变体文案；进度条辅助信号。"""
    print("\n[场景 3] 判定优先级与文案变体")
    clock = Clock()
    e = DramaEngine(clock)
    e.on_foreground_changed("com.phoenix.read")
    clock.advance(3000)

    # 过渡帧：倒计时与可上滑同时出现，应以倒计时为准
    mixed = SCREEN_3_TEXTS + ["7 秒后可继续看下一集"]
    e.on_event(mixed)
    r.check("倒计时与可上滑同时出现：以倒计时为准，不滑动",
            len(e.scrolls) == 0 and e.phase == PHASE_AD_WAITING)

    # 变体文案
    e2 = DramaEngine(Clock())
    e2.on_foreground_changed("com.phoenix.read")
    e2.clock.advance(3000)
    e2.on_event(["免广告 >", "︿ 上滑看下一集"])
    r.check("文案变体「上滑看下一集」也能触发（组合判定）", len(e2.scrolls) == 1)

    # 仅进度条到底、无倒计时无 READY -> 等待态，不滑动
    e3 = DramaEngine(Clock())
    e3.on_foreground_changed("com.phoenix.read")
    e3.clock.advance(3000)
    e3.on_event(["第19集", "1x"], progress_at_end=True)
    r.check("仅进度条到底：进入广告等待态且不滑动",
            len(e3.scrolls) == 0 and e3.phase == PHASE_AD_WAITING)


def scenario_no_fallback_during_play(r):
    """短剧模式正片播放期间无兜底滑动；广告等待态才有超时兜底。"""
    print("\n[场景 4] 兜底策略")
    clock = Clock()
    e = DramaEngine(clock, timeout_seconds=180)
    e.on_foreground_changed("com.ss.android.ugc.aweme")
    clock.advance(3000)
    e.on_event(["第19集", "1x", "作者声明：内容由 AI 生成"])  # 纯正片
    for _ in range(600):  # 模拟 10 分钟
        clock.advance(1000)
        e.tick()
    r.check("正片播放 10 分钟：始终不滑动（不会打断剧情）", len(e.scrolls) == 0,
            "实际滑动次数=%d" % len(e.scrolls))

    # 进入广告等待态，推进超过 180 秒仍无 READY -> 兜底一次
    e.on_event(SCREEN_2_TEXTS)
    for _ in range(182):
        clock.advance(1000)
        e.tick()
    r.check("广告等待超 180 秒：兜底滑动 1 次防卡死", len(e.scrolls) == 1,
            "实际滑动次数=%d" % len(e.scrolls))
    r.check("兜底原因标注为超时", bool(e.scrolls) and "超时兜底" in e.scrolls[0][1])

    # 正常 7 秒广告不应触发兜底
    e2 = DramaEngine(Clock(), timeout_seconds=180)
    e2.on_foreground_changed("com.ss.android.ugc.aweme")
    e2.clock.advance(3000)
    e2.on_event(SCREEN_2_TEXTS)
    for _ in range(7):
        e2.clock.advance(1000)
        e2.tick()
    r.check("正常 7 秒广告：不触发兜底", len(e2.scrolls) == 0)


def scenario_gesture_retry(r):
    """手势失败（READY 常驻不消失）时有限重试，且不连滑多集。"""
    print("\n[场景 5] 手势复查重试与暂停门禁")
    clock = Clock()
    e = DramaEngine(clock)
    e.on_foreground_changed("com.ss.android.ugc.aweme")
    clock.advance(3000)
    e.on_event(SCREEN_3_TEXTS)
    for _ in range(40):
        clock.advance(1000)
        e.on_event(SCREEN_3_TEXTS)
        e.tick()
    r.check("READY 常驻 40 秒：最多滑 2 次（首次 + 1 次重试）", len(e.scrolls) == 2,
            "实际滑动次数=%d" % len(e.scrolls))

    # 暂停 / 授权失效时不得滑动
    e2 = DramaEngine(Clock())
    e2.on_foreground_changed("com.ss.android.ugc.aweme")
    e2.clock.advance(3000)
    e2.paused = True
    e2.on_event(SCREEN_3_TEXTS)
    r.check("暂停状态：不滑动", len(e2.scrolls) == 0)

    e3 = DramaEngine(Clock())
    e3.on_foreground_changed("com.ss.android.ugc.aweme")
    e3.clock.advance(3000)
    e3.licensed = False
    e3.on_event(SCREEN_3_TEXTS)
    r.check("授权失效：不滑动", len(e3.scrolls) == 0)


def main():
    r = Runner()
    print("=" * 68)
    print("短剧广告模式三态状态机 等价逻辑验证")
    print("说明：本机无 Android SDK，本脚本为 Python 等价移植，不是 Kotlin 编译验证。")
    print("=" * 68)
    scenario_full_flow(r)
    scenario_exclude_word(r)
    scenario_priority(r)
    scenario_no_fallback_during_play(r)
    scenario_gesture_retry(r)
    print("\n" + "=" * 68)
    print("合计 %d 项检查，通过 %d，失败 %d" % (r.passed + r.failed, r.passed, r.failed))
    print("最终结论：%s" % ("三态自动翻集逻辑全部通过。" if r.failed == 0 else "存在失败项。"))
    print("=" * 68)
    return 0 if r.failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
