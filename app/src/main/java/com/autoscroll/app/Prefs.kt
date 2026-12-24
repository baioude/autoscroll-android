package com.autoscroll.app

import android.content.Context
import android.content.SharedPreferences

/**
 * 使用 SharedPreferences 集中保存全部本地配置。
 * 所有读写都通过属性完成，避免键值字符串散落在各个界面中。
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 当前保存的历史离线授权码，仅用于兼容旧数据展示，不再作为授权依据。 */
    var licenseCode: String
        get() = sp.getString(KEY_LICENSE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LICENSE, value).apply()

    /** 历史离线授权到期时间（毫秒时间戳），保留字段避免破坏旧数据。 */
    var licenseExpireMillis: Long
        get() = sp.getLong(KEY_LICENSE_EXPIRE, 0L)
        set(value) = sp.edit().putLong(KEY_LICENSE_EXPIRE, value).apply()

    /**
     * 服务端接口根地址，编译时内置于 ServerConfig.API_BASE_URL。
     * 常量为空表示授权服务暂不可用；界面不提供输入入口，也不回退旧版本保存在本机
     * 的地址，确保升级用户不会被误判为「服务已开通」。
     */
    val apiBaseUrl: String
        get() = ServerConfig.API_BASE_URL

    /** 服务端签发的 Bearer token，不打印到日志。 */
    var deviceToken: String
        get() = sp.getString(KEY_DEVICE_TOKEN, "") ?: ""
        set(value) = sp.edit().putString(KEY_DEVICE_TOKEN, value).apply()

    /** 绑定授权用的稳定设备 ID。 */
    var deviceId: String
        get() = sp.getString(KEY_DEVICE_ID, "") ?: ""
        set(value) = sp.edit().putString(KEY_DEVICE_ID, value).apply()

    /** 设备 ID 不可用时使用的应用内持久化随机 UUID。 */
    var installationId: String
        get() = sp.getString(KEY_INSTALLATION_ID, "") ?: ""
        set(value) = sp.edit().putString(KEY_INSTALLATION_ID, value).apply()

    /** 最近一次服务端返回的 server_time（秒）。 */
    var lastServerTime: Long
        get() = sp.getLong(KEY_LAST_SERVER_TIME, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_SERVER_TIME, value).apply()

    /** 最近一次成功同步的本机毫秒时间戳，用于估算离线期间的服务端时间。 */
    var lastSyncWallTime: Long
        get() = sp.getLong(KEY_LAST_SYNC_WALL, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_SYNC_WALL, value).apply()

    /** 缓存的服务端 license 对象 JSON 原文。 */
    var cachedLicenseJson: String
        get() = sp.getString(KEY_CACHED_LICENSE, "") ?: ""
        set(value) = sp.edit().putString(KEY_CACHED_LICENSE, value).apply()

    /** 授权来源：activate 表示激活码，pay 表示在线支付。 */
    var licenseSource: String
        get() = sp.getString(KEY_LICENSE_SOURCE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LICENSE_SOURCE, value).apply()

    /**
     * 授权被服务端撤销（换码后 expire_at 置为 now-1）的专用提示标记，默认 false。
     * 只在「此前缓存过有效授权 + 本次 verify 返回 valid=false + 来源为激活码」时置位，
     * 由 LicenseManager.applyServerLicense 写入；兑换新码成功或拿到有效授权时清除。
     * 与离线宽限 / isLocallyAllowed 无关，仅用于界面专用文案，不做秒级失效。
     */
    var licenseRevoked: Boolean
        get() = sp.getBoolean(KEY_LICENSE_REVOKED, false)
        set(value) = sp.edit().putBoolean(KEY_LICENSE_REVOKED, value).apply()

    /** 离线宽限期截止时间（毫秒），到期后必须联网重新验证。 */
    var offlineGraceUntil: Long
        get() = sp.getLong(KEY_OFFLINE_GRACE_UNTIL, 0L)
        set(value) = sp.edit().putLong(KEY_OFFLINE_GRACE_UNTIL, value).apply()

    /** 离线宽限小时数，默认 24，界面可配置。 */
    var offlineGraceHours: Int
        get() = sp.getInt(KEY_OFFLINE_GRACE_HOURS, 24)
        set(value) = sp.edit().putInt(KEY_OFFLINE_GRACE_HOURS, value).apply()

    /** 正在轮询的订单号，空字符串表示没有待支付订单。 */
    var pendingOrderNo: String
        get() = sp.getString(KEY_PENDING_ORDER, "") ?: ""
        set(value) = sp.edit().putString(KEY_PENDING_ORDER, value).apply()

    /** 待支付订单的过期时间（服务端秒级时间戳）。 */
    var pendingOrderExpireAt: Long
        get() = sp.getLong(KEY_PENDING_ORDER_EXPIRE, 0L)
        set(value) = sp.edit().putLong(KEY_PENDING_ORDER_EXPIRE, value).apply()

    /** 总开关。免费功能测试版默认开启，装上即可用，无需手动勾选。 */
    var masterEnabled: Boolean
        get() = sp.getBoolean(KEY_MASTER, ServerConfig.FREE_TEST_BUILD)
        set(value) = sp.edit().putBoolean(KEY_MASTER, value).apply()

    /**
     * 全局默认模式。默认使用短剧广告模式，对应「看完广告自动翻下一集」这一核心场景。
     * 取值为 MODE_TIMED / MODE_SMART / MODE_DRAMA。
     */
    var currentMode: String
        get() = sp.getString(KEY_MODE, AppTargets.MODE_DRAMA) ?: AppTargets.MODE_DRAMA
        set(value) = sp.edit().putString(KEY_MODE, value).apply()

    /** 用户可编辑的广告关键词，逗号分隔。 */
    var adKeywords: String
        get() = sp.getString(KEY_AD_KEYWORDS, AppTargets.DEFAULT_AD_KEYWORDS) ?: AppTargets.DEFAULT_AD_KEYWORDS
        set(value) = sp.edit().putString(KEY_AD_KEYWORDS, value).apply()

    /** 用户可编辑的播放结束关键词，逗号分隔。 */
    var endKeywords: String
        get() = sp.getString(KEY_END_KEYWORDS, AppTargets.DEFAULT_END_KEYWORDS) ?: AppTargets.DEFAULT_END_KEYWORDS
        set(value) = sp.edit().putString(KEY_END_KEYWORDS, value).apply()

    /** 智能模式兜底超时秒数，超时后按定时方式滑动一次。 */
    var smartMaxWaitSeconds: Int
        get() = sp.getInt(KEY_SMART_MAX_WAIT, 90)
        set(value) = sp.edit().putInt(KEY_SMART_MAX_WAIT, value).apply()

    /** 短剧广告模式：可上滑关键词，命中时表示广告已播完，可以上滑看下一集。 */
    var readyKeywords: String
        get() = sp.getString(KEY_READY_KEYWORDS, AppTargets.DEFAULT_READY_KEYWORDS)
            ?: AppTargets.DEFAULT_READY_KEYWORDS
        set(value) = sp.edit().putString(KEY_READY_KEYWORDS, value).apply()

    /** 短剧广告模式：倒计时 / 广告中关键词，命中时绝不滑动。 */
    var adWaitKeywords: String
        get() = sp.getString(KEY_AD_WAIT_KEYWORDS, AppTargets.DEFAULT_AD_WAIT_KEYWORDS)
            ?: AppTargets.DEFAULT_AD_WAIT_KEYWORDS
        set(value) = sp.edit().putString(KEY_AD_WAIT_KEYWORDS, value).apply()

    /** 从窗口文本中剔除的常驻干扰词，例如「免广告」按钮。 */
    var excludeKeywords: String
        get() = sp.getString(KEY_EXCLUDE_KEYWORDS, AppTargets.DEFAULT_EXCLUDE_KEYWORDS)
            ?: AppTargets.DEFAULT_EXCLUDE_KEYWORDS
        set(value) = sp.edit().putString(KEY_EXCLUDE_KEYWORDS, value).apply()

    /** 广告等待态超时兜底秒数；超时仍未出现可上滑提示时补滑一次，防止卡死。 */
    var adWaitTimeoutSeconds: Int
        get() = sp.getInt(KEY_AD_WAIT_TIMEOUT, AppTargets.DEFAULT_AD_WAIT_TIMEOUT_SECONDS)
        set(value) = sp.edit().putInt(KEY_AD_WAIT_TIMEOUT, value).apply()

    /** 是否检测播放进度条走到末尾，作为「正片播完、即将进入广告」的辅助信号。 */
    var progressDetectEnabled: Boolean
        get() = sp.getBoolean(KEY_PROGRESS_DETECT, true)
        set(value) = sp.edit().putBoolean(KEY_PROGRESS_DETECT, value).apply()

    /** 最近一次识别到的短剧状态标签，供主界面实时显示，方便排查。 */
    var dramaPhaseLabel: String
        get() = sp.getString(KEY_DRAMA_PHASE_LABEL, "等待识别") ?: "等待识别"
        set(value) = sp.edit().putString(KEY_DRAMA_PHASE_LABEL, value).apply()

    /** 最近一次自动滑动的原因，供主界面排查。 */
    var lastScrollReason: String
        get() = sp.getString(KEY_LAST_SCROLL_REASON, "无") ?: "无"
        set(value) = sp.edit().putString(KEY_LAST_SCROLL_REASON, value).apply()

    /** 暂停状态，可由通知栏或悬浮按钮切换。 */
    var paused: Boolean
        get() = sp.getBoolean(KEY_PAUSED, false)
        set(value) = sp.edit().putBoolean(KEY_PAUSED, value).apply()

    /** 最近一次观测到的前台包名，供界面调试显示。 */
    var foregroundPackage: String
        get() = sp.getString(KEY_FOREGROUND_PACKAGE, "") ?: ""
        set(value) = sp.edit().putString(KEY_FOREGROUND_PACKAGE, value).apply()

    /** 免费测试版诊断：最近一次收到无障碍事件的时间（毫秒）。 */
    var lastEventAtMillis: Long
        get() = sp.getLong(KEY_LAST_EVENT_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_EVENT_AT, value).apply()

    /** 免费测试版诊断：最近一次无障碍事件所属包名。 */
    var lastEventPackage: String
        get() = sp.getString(KEY_LAST_EVENT_PACKAGE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_EVENT_PACKAGE, value).apply()

    /** 免费测试版诊断：最近一次从窗口树抓到的文本条数。 */
    var lastEventTextCount: Int
        get() = sp.getInt(KEY_LAST_EVENT_TEXT_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_LAST_EVENT_TEXT_COUNT, value).apply()

    /** 免费测试版诊断：最近一次抓到的文本样本（截断前 80 字）。 */
    var lastEventSample: String
        get() = sp.getString(KEY_LAST_EVENT_SAMPLE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_EVENT_SAMPLE, value).apply()

    /** 免费测试版诊断：最近一次采集到的有效应用窗口数（已排除本 App 自身窗口）。 */
    var lastEventWindowCount: Int
        get() = sp.getInt(KEY_LAST_EVENT_WINDOW_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_LAST_EVENT_WINDOW_COUNT, value).apply()

    /** 免费测试版诊断：最近一次「视频下方区域」抓到的文本条数。 */
    var lastLowerTextCount: Int
        get() = sp.getInt(KEY_LAST_LOWER_TEXT_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_LAST_LOWER_TEXT_COUNT, value).apply()

    /** 免费测试版诊断：最近一次下半区文本样本（截断前 120 字）。 */
    var lastLowerSample: String
        get() = sp.getString(KEY_LAST_LOWER_SAMPLE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_LOWER_SAMPLE, value).apply()

    /** 免费测试版诊断：最近一次判定说明（读到什么 / 命中什么）。 */
    var lastJudgeText: String
        get() = sp.getString(KEY_LAST_JUDGE_TEXT, "尚未判定") ?: "尚未判定"
        set(value) = sp.edit().putString(KEY_LAST_JUDGE_TEXT, value).apply()

    /** 免费测试版诊断：最近一次手势派发是否成功。仅代表系统接受并排队，不代表手势完成。 */
    var lastGestureOk: Boolean
        get() = sp.getBoolean(KEY_LAST_GESTURE_OK, false)
        set(value) = sp.edit().putBoolean(KEY_LAST_GESTURE_OK, value).apply()

    /** 手势执行层诊断：最近一次手势的真实状态（尚未派发/已派发/已完成/被取消/派发被拒）。 */
    var lastGestureState: String
        get() = sp.getString(KEY_LAST_GESTURE_STATE, "尚未派发") ?: "尚未派发"
        set(value) = sp.edit().putString(KEY_LAST_GESTURE_STATE, value).apply()

    /** 手势执行层诊断：最近一次状态落盘时间（墙钟），供界面显示「N 秒前」。 */
    var lastGestureAtMillis: Long
        get() = sp.getLong(KEY_LAST_GESTURE_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_GESTURE_AT, value).apply()

    /** 手势执行层诊断：GestureResultCallback.onCompleted 累计次数。 */
    var gestureCompletedCount: Int
        get() = sp.getInt(KEY_GESTURE_COMPLETED_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_GESTURE_COMPLETED_COUNT, value).apply()

    /** 手势执行层诊断：GestureResultCallback.onCancelled 累计次数。 */
    var gestureCancelledCount: Int
        get() = sp.getInt(KEY_GESTURE_CANCELLED_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_GESTURE_CANCELLED_COUNT, value).apply()

    /** 手势执行层诊断：最近一次手势的屏幕起止坐标，供核对轨迹是否被本 App 悬浮窗覆盖。 */
    var lastGesturePath: String
        get() = sp.getString(KEY_LAST_GESTURE_PATH, "-") ?: "-"
        set(value) = sp.edit().putString(KEY_LAST_GESTURE_PATH, value).apply()

    /* ---------- 后台保活 / 自启动（1.8.1-code） ---------- */

    /**
     * 用户显式开启的 App 内「开机后恢复后台保活」开关，默认关闭。
     * false 时 BootReceiver 不启动任何组件，绝不擅自开机自启动。
     */
    var keepAliveArmed: Boolean
        get() = sp.getBoolean(KEY_KEEP_ALIVE_ARMED, false)
        set(value) = sp.edit().putBoolean(KEY_KEEP_ALIVE_ARMED, value).apply()

    /** 最近一次只读检查：本 App 无障碍服务是否仍在系统启用列表里。 */
    var lastAccessibilityListed: Boolean
        get() = sp.getBoolean(KEY_LAST_ACCESSIBILITY_LISTED, false)
        set(value) = sp.edit().putBoolean(KEY_LAST_ACCESSIBILITY_LISTED, value).apply()

    /** 最近一次检测到无障碍服务被系统移除的时间，供界面诊断展示。 */
    var lastAccessibilityLostAtMillis: Long
        get() = sp.getLong(KEY_LAST_ACCESSIBILITY_LOST_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_ACCESSIBILITY_LOST_AT, value).apply()

    /** 最近一次开机 / 升级轻量登记时间，供界面确认广播是否真的到达。 */
    var lastBootRecoveryAtMillis: Long
        get() = sp.getLong(KEY_LAST_BOOT_RECOVERY_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_BOOT_RECOVERY_AT, value).apply()

    /** 最近一次只读检查时间，用于区分「监听还活着」与「进程/前台服务已被杀」。 */
    var lastAccessibilityCheckAtMillis: Long
        get() = sp.getLong(KEY_LAST_ACCESSIBILITY_CHECK_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_ACCESSIBILITY_CHECK_AT, value).apply()

    /** 最近一次收到开机/升级广播但因 keepAliveArmed=false 未动作的时间；门禁语义不变。 */
    var lastBootSkippedAtMillis: Long
        get() = sp.getLong(KEY_LAST_BOOT_SKIPPED_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_BOOT_SKIPPED_AT, value).apply()

    /* ---------- 可选无障碍自动守护（1.9.4-code） ---------- */

    /** 用户显式开启的 App 内「无障碍自动守护」开关，默认 false；未授权时行为与旧版一致。 */
    var keepAliveAutoGuard: Boolean
        get() = sp.getBoolean(KEY_KEEP_ALIVE_AUTO_GUARD, false)
        set(value) = sp.edit().putBoolean(KEY_KEEP_ALIVE_AUTO_GUARD, value).apply()

    /** 最近一次自动写回尝试时间，同时作为 3 秒限流与通知宽限期的基准。 */
    var lastAutoRestoreAtMillis: Long
        get() = sp.getLong(KEY_LAST_AUTO_RESTORE_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_AUTO_RESTORE_AT, value).apply()

    /** 成功写回次数累计，供界面确认自动守护是否真的动作过。 */
    var autoRestoreCount: Int
        get() = sp.getInt(KEY_AUTO_RESTORE_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_AUTO_RESTORE_COUNT, value).apply()

    /** 最近一次自动守护结果：未开启（默认）/ 未开启开关 / 未授权 / 成功 / 写回失败 / 限流跳过。 */
    var lastAutoRestoreResult: String
        get() = sp.getString(KEY_LAST_AUTO_RESTORE_RESULT, "未开启") ?: "未开启"
        set(value) = sp.edit().putString(KEY_LAST_AUTO_RESTORE_RESULT, value).apply()

    /** 定时兜底：默认关闭。短剧常用自绘文字导致无障碍读不到时，用户可手动开启作为保底路径。 */
    var timedFallbackEnabled: Boolean
        get() = sp.getBoolean(KEY_TIMED_FALLBACK_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_TIMED_FALLBACK_ENABLED, value).apply()

    /** 定时兜底间隔秒数，默认 30 秒（足够长，尽量不打断正片）。 */
    var timedFallbackSeconds: Int
        get() = sp.getInt(KEY_TIMED_FALLBACK_SECONDS, 30)
        set(value) = sp.edit().putInt(KEY_TIMED_FALLBACK_SECONDS, value).apply()

    /* ---------- 图像识别（免费功能测试版 · 1.7.0-test） ---------- */

    /** 图像识别主开关：默认开启。命中「上滑继续观看短剧」提示条图像时自动上滑。 */
    var visualDetectEnabled: Boolean
        get() = sp.getBoolean(KEY_VISUAL_DETECT_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_VISUAL_DETECT_ENABLED, value).apply()

    /**
     * 兼容模式：同时保留旧的「下半区文字」判定。默认关闭。
     * 用户明确要求改用图片检测，故文字判定不再是主路径；仅在截屏不可用时可手动开启。
     */
    var visualTextFallbackEnabled: Boolean
        get() = sp.getBoolean(KEY_VISUAL_TEXT_FALLBACK, false)
        set(value) = sp.edit().putBoolean(KEY_VISUAL_TEXT_FALLBACK, value).apply()

    /** 最近一次图像匹配得分（千分制，0~1000），便于界面显示与阈值排查。 */
    var lastVisualScorePermille: Int
        get() = sp.getInt(KEY_LAST_VISUAL_SCORE, 0)
        set(value) = sp.edit().putInt(KEY_LAST_VISUAL_SCORE, value).apply()

    /** 最近一次图像识别是否命中提示条。 */
    var lastVisualHit: Boolean
        get() = sp.getBoolean(KEY_LAST_VISUAL_HIT, false)
        set(value) = sp.edit().putBoolean(KEY_LAST_VISUAL_HIT, value).apply()

    /** 最近一次完成图像识别的时间（毫秒）。 */
    var lastVisualAtMillis: Long
        get() = sp.getLong(KEY_LAST_VISUAL_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_VISUAL_AT, value).apply()

    /** 最近一次图像识别的状态说明（成功 / 失败原因 / 系统不支持等），供首屏诊断显示。 */
    var lastVisualStatus: String
        get() = sp.getString(KEY_LAST_VISUAL_STATUS, "尚未检测") ?: "尚未检测"
        set(value) = sp.edit().putString(KEY_LAST_VISUAL_STATUS, value).apply()

    /** 累计完成图像识别次数，用于确认截屏循环确实在跑。 */
    var visualScanCount: Int
        get() = sp.getInt(KEY_VISUAL_SCAN_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_VISUAL_SCAN_COUNT, value).apply()

    /**
     * 图像识别命中阈值（千分制，400~950），默认 720 即 0.72。
     * 真机标定时用户可直接在界面调整，无需重新发版。
     */
    var visualThresholdPermille: Int
        get() = sp.getInt(KEY_VISUAL_THRESHOLD, 720).coerceIn(400, 950)
        set(value) = sp.edit().putInt(KEY_VISUAL_THRESHOLD, value.coerceIn(400, 950)).apply()

    /** 最近一次真实命中窗口的模板尺度；-1 表示无有效窗口。 */
    var lastVisualScale: Float
        get() = sp.getFloat(KEY_LAST_VISUAL_SCALE, -1f)
        set(value) = sp.edit().putFloat(KEY_LAST_VISUAL_SCALE, value).apply()

    /** 最近一帧的方向（竖屏 / 横屏）。 */
    var lastVisualOrientation: String
        get() = sp.getString(KEY_LAST_VISUAL_ORIENTATION, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_VISUAL_ORIENTATION, value).apply()

    /** 最近一帧生效的 ROI 归一化区间描述。 */
    var lastVisualRoi: String
        get() = sp.getString(KEY_LAST_VISUAL_ROI, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_VISUAL_ROI, value).apply()

    /** 最近一帧生效的模板集（A/短剧 或 B/剧集）。 */
    var lastVisualTemplateSet: String
        get() = sp.getString(KEY_LAST_VISUAL_TEMPLATE_SET, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_VISUAL_TEMPLATE_SET, value).apply()

    /** 最近一帧门控通过的候选窗口数。 */
    var lastVisualGatePassed: Int
        get() = sp.getInt(KEY_LAST_VISUAL_GATE_PASSED, 0)
        set(value) = sp.edit().putInt(KEY_LAST_VISUAL_GATE_PASSED, value).apply()

    /** 最近一帧 ROI 内枚举的候选窗口总数（0 表示 ROI 内无候选窗口）。 */
    var lastVisualGateTotal: Int
        get() = sp.getInt(KEY_LAST_VISUAL_GATE_TOTAL, 0)
        set(value) = sp.edit().putInt(KEY_LAST_VISUAL_GATE_TOTAL, value).apply()

    /* ---------- 四个固定 App 的专属配置（免费功能测试版） ---------- */

    /** 某个固定 App 的包名；默认用查证过的官方包名，高级设置里可覆盖。 */
    fun getProfilePackage(key: String): String =
        sp.getString("${KEY_PROFILE_PACKAGE}_$key", AppProfiles.defaultPackage(key))
            ?: AppProfiles.defaultPackage(key)

    fun setProfilePackage(key: String, value: String) {
        sp.edit().putString("${KEY_PROFILE_PACKAGE}_$key", value.trim()).apply()
    }

    /** 四个固定 App 默认全部启用，用户不用逐个「启用 → 保存」。 */
    fun isProfileEnabled(key: String): Boolean =
        sp.getBoolean("${KEY_PROFILE_ENABLED}_$key", true)

    fun setProfileEnabled(key: String, value: Boolean) {
        sp.edit().putBoolean("${KEY_PROFILE_ENABLED}_$key", value).apply()
    }

    /* ---------- 模式互斥（汽水音乐 ↔ 短剧/漫剧） ---------- */

    /**
     * 模式互斥一次性收敛标记：默认 false。
     * 老版本四个固定 App 默认全开，两套链路会同时跑；升级后首次启动由 MainActivity
     * 收敛为「只开短剧组」，并置为 true，之后完全尊重用户的显式选择。
     */
    var exclusiveModeInitialized: Boolean
        get() = sp.getBoolean(KEY_EXCLUSIVE_MODE_INITIALIZED, false)
        set(value) = sp.edit().putBoolean(KEY_EXCLUSIVE_MODE_INITIALIZED, value).apply()

    /** 返回 key 所属互斥组标识；抖音（待开发）不参与互斥，返回空串。 */
    fun exclusiveGroupOf(key: String): String = when (key) {
        in QISHUI_GROUP -> EXCLUSIVE_GROUP_QISHUI
        in DRAMA_GROUP -> EXCLUSIVE_GROUP_DRAMA
        else -> ""
    }

    /**
     * 集中式互斥入口：把 key 所在组的全部开关一次性写入同一个事务。
     *
     * 规则：
     * - 组内一起开一起关（短剧 + 漫剧算一组）；
     * - 开启本组时同一事务把另一组全部置 false；
     * - 关闭本组时不自动开启另一组，允许两组都关；
     * - 不参与互斥的 key（抖音）退化为普通单键写入。
     *
     * @return 本次「确实」被自动关闭的互斥组标识，无自动关闭时返回空串，供界面提示。
     */
    fun setProfileEnabledExclusive(key: String, value: Boolean): String {
        val group = exclusiveGroupOf(key)
        if (group.isEmpty()) {
            setProfileEnabled(key, value)
            return ""
        }
        val ownGroup = if (group == EXCLUSIVE_GROUP_QISHUI) QISHUI_GROUP else DRAMA_GROUP
        val otherGroup = if (group == EXCLUSIVE_GROUP_QISHUI) DRAMA_GROUP else QISHUI_GROUP
        val otherGroupId = if (group == EXCLUSIVE_GROUP_QISHUI) {
            EXCLUSIVE_GROUP_DRAMA
        } else {
            EXCLUSIVE_GROUP_QISHUI
        }
        val hadOtherOn = value && otherGroup.any { isProfileEnabled(it) }
        val edit = sp.edit()
        ownGroup.forEach { edit.putBoolean("${KEY_PROFILE_ENABLED}_$it", value) }
        if (value) otherGroup.forEach { edit.putBoolean("${KEY_PROFILE_ENABLED}_$it", false) }
        edit.apply()
        return if (hadOtherOn) otherGroupId else ""
    }

    /**
     * 升级后一次性收敛：短剧组全开、汽水组全关、标记已初始化，一次事务完成。
     * 抖音保持原值不变（comingSoon=true，不生效、不参与互斥）。
     */
    fun initializeExclusiveMode() {
        sp.edit()
            .putBoolean("${KEY_PROFILE_ENABLED}_${AppProfiles.KEY_HONGGUO_DRAMA}", true)
            .putBoolean("${KEY_PROFILE_ENABLED}_${AppProfiles.KEY_HONGGUO_COMIC}", true)
            .putBoolean("${KEY_PROFILE_ENABLED}_${AppProfiles.KEY_QISHUI}", false)
            .putBoolean(KEY_EXCLUSIVE_MODE_INITIALIZED, true)
            .apply()
    }

    /**
     * 读取某个固定 App 在某个方向上的图像识别命中阈值（千分制，400~950）。
     *
     * 键沿用 getProfilePackage / isProfileEnabled 的后缀风格，形如
     * `profile_threshold_hongguo_drama_portrait`，与全局 [visualThresholdPermille]
     * 相互独立；默认 720 即 0.72，与 [ZnccTemplateDetector.DEFAULT_THRESHOLD] 对齐。
     *
     * @param key AppProfiles 的 profile.key
     * @param orientation [ORIENTATION_PORTRAIT] 或 [ORIENTATION_LANDSCAPE]
     */
    fun getProfileThreshold(key: String, orientation: String): Int =
        sp.getInt("${KEY_PROFILE_THRESHOLD}_${key}_${orientation}", 720).coerceIn(400, 950)

    /** 保存某个固定 App 在某个方向上的图像识别命中阈值。 */
    fun setProfileThreshold(key: String, orientation: String, permille: Int) {
        sp.edit()
            .putInt("${KEY_PROFILE_THRESHOLD}_${key}_${orientation}", permille.coerceIn(400, 950))
            .apply()
    }

    /**
     * 当前生效的短剧 / 漫剧 App 的 profile.key。
     * lastActiveProfile 保存的是 AppProfiles.match 写入的中文名称；包名未匹配 / 命中抖音或
     * 汽水音乐时回退到 [AppProfiles.KEY_HONGGUO_DRAMA]，保证阈值链路始终有确定取值。
     */
    fun activeDramaThresholdKey(): String {
        val active = lastActiveProfile
        val profile = AppProfiles.ALL.firstOrNull {
            it.name == active && it.mode == AppProfiles.MODE_DRAMA_READY
        }
        return profile?.key ?: AppProfiles.KEY_HONGGUO_DRAMA
    }

    /** 汽水音乐：用户用「屏幕取点」保存的标记点 JSON。 */
    var markersJson: String
        get() = sp.getString(KEY_MARKERS_JSON, "") ?: ""
        set(value) = sp.edit().putString(KEY_MARKERS_JSON, value).apply()

    /** 汽水音乐：循环动作序列 JSON。 */
    var timedActionsJson: String
        get() = sp.getString(KEY_TIMED_ACTIONS_JSON, "") ?: ""
        set(value) = sp.edit().putString(KEY_TIMED_ACTIONS_JSON, value).apply()

    /**
     * 全局悬浮「屏幕取点网格」是否正在显示。悬浮窗与 Activity / 无障碍服务共用
     * applicationContext 的同一份 SharedPreferences，因此图像识别链路可直接读到该门禁：
     * 设点模式下不截屏，避免全屏网格被合成进识别帧污染 ZNCC / 暗背景门控。
     */
    var pickModeActive: Boolean
        get() = sp.getBoolean(KEY_PICK_MODE_ACTIVE, false)
        set(value) = sp.edit().putBoolean(KEY_PICK_MODE_ACTIVE, value).apply()

    /** 取点网格内蓝色命名面板的横向拖动偏移（像素），默认 0；换方向时清零。 */
    var gridPanelOffsetX: Int
        get() = sp.getInt(KEY_GRID_PANEL_OFFSET_X, 0)
        set(value) = sp.edit().putInt(KEY_GRID_PANEL_OFFSET_X, value).apply()

    /** 取点网格内蓝色命名面板的纵向拖动偏移（像素），默认 0；换方向时清零。 */
    var gridPanelOffsetY: Int
        get() = sp.getInt(KEY_GRID_PANEL_OFFSET_Y, 0)
        set(value) = sp.edit().putInt(KEY_GRID_PANEL_OFFSET_Y, value).apply()

    /** 最近一次命中的固定 App 名称，供首屏显示当前生效项。 */
    var lastActiveProfile: String
        get() = sp.getString(KEY_LAST_ACTIVE_PROFILE, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_ACTIVE_PROFILE, value).apply()

    /**
     * 一次性保存服务端授权快照，避免多次 apply 造成状态不一致。
     *
     * @param licenseJson 服务端 license 对象的 JSON 原文
     * @param serverTime 同一响应中的 server_time（秒）
     * @param source 授权来源，取 activate 或 pay
     * @param graceUntil 离线宽限期截止时间（毫秒）
     * @param expireMillis 授权到期时间（毫秒），仅用于兼容旧字段展示
     */
    fun saveLicenseSnapshot(
        licenseJson: String,
        serverTime: Long,
        source: String,
        graceUntil: Long,
        expireMillis: Long
    ) {
        sp.edit()
            .putString(KEY_CACHED_LICENSE, licenseJson)
            .putLong(KEY_LAST_SERVER_TIME, serverTime)
            .putLong(KEY_LAST_SYNC_WALL, System.currentTimeMillis())
            .putString(KEY_LICENSE_SOURCE, source)
            .putLong(KEY_OFFLINE_GRACE_UNTIL, graceUntil)
            .putLong(KEY_LICENSE_EXPIRE, expireMillis)
            .putString(KEY_LICENSE, "")
            .apply()
    }

    /** 清除授权缓存与登录令牌，回到未激活状态；设备 ID 与内置服务地址不受影响。 */
    fun clearLicenseState() {
        sp.edit()
            .remove(KEY_CACHED_LICENSE)
            .remove(KEY_LAST_SERVER_TIME)
            .remove(KEY_LAST_SYNC_WALL)
            .remove(KEY_LICENSE_SOURCE)
            .remove(KEY_LICENSE_REVOKED)
            .remove(KEY_OFFLINE_GRACE_UNTIL)
            .remove(KEY_LICENSE_EXPIRE)
            .remove(KEY_LICENSE)
            .remove(KEY_DEVICE_TOKEN)
            .apply()
    }

    /**
     * 读取某个目标应用的配置。
     * 未配置过的目标默认关闭，间隔 15 秒，模式跟随全局。
     */
    fun getTargetConfig(packageName: String): TargetConfig {
        return TargetConfig(
            packageName = packageName,
            enabled = sp.getBoolean("${KEY_TARGET_ENABLED}_$packageName", false),
            intervalSeconds = sp.getInt("${KEY_TARGET_INTERVAL}_$packageName", 15),
            mode = sp.getString("${KEY_TARGET_MODE}_$packageName", AppTargets.MODE_FOLLOW)
                ?: AppTargets.MODE_FOLLOW
        )
    }

    /** 保存某个目标应用的配置。 */
    fun setTargetConfig(config: TargetConfig) {
        sp.edit()
            .putBoolean("${KEY_TARGET_ENABLED}_${config.packageName}", config.enabled)
            .putInt("${KEY_TARGET_INTERVAL}_${config.packageName}", config.intervalSeconds)
            .putString("${KEY_TARGET_MODE}_${config.packageName}", config.mode)
            .apply()
    }

    /** 获取用户自定义的全部包名。 */
    fun getCustomPackages(): Set<String> {
        return sp.getStringSet(KEY_CUSTOM_PACKAGES, emptySet()) ?: emptySet()
    }

    /** 添加一个自定义包名；已存在时不重复添加。 */
    fun addCustomPackage(packageName: String) {
        val current = getCustomPackages().toMutableSet()
        current.add(packageName)
        sp.edit().putStringSet(KEY_CUSTOM_PACKAGES, current).apply()
    }

    /** 删除一个自定义包名及其对应配置。 */
    fun removeCustomPackage(packageName: String) {
        val current = getCustomPackages().toMutableSet()
        current.remove(packageName)
        sp.edit()
            .putStringSet(KEY_CUSTOM_PACKAGES, current)
            .remove("${KEY_TARGET_ENABLED}_$packageName")
            .remove("${KEY_TARGET_INTERVAL}_$packageName")
            .remove("${KEY_TARGET_MODE}_$packageName")
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "autoscroll_prefs"
        private const val KEY_LICENSE = "license_code"
        private const val KEY_LICENSE_EXPIRE = "license_expire_millis"
        private const val KEY_DEVICE_TOKEN = "device_token"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_INSTALLATION_ID = "installation_id"
        private const val KEY_LAST_SERVER_TIME = "last_server_time"
        private const val KEY_LAST_SYNC_WALL = "last_sync_wall_time"
        private const val KEY_CACHED_LICENSE = "cached_license_json"
        private const val KEY_LICENSE_SOURCE = "license_source"
        private const val KEY_LICENSE_REVOKED = "license_revoked"
        private const val KEY_OFFLINE_GRACE_UNTIL = "offline_grace_until"
        private const val KEY_OFFLINE_GRACE_HOURS = "offline_grace_hours"
        private const val KEY_PENDING_ORDER = "pending_order_no"
        private const val KEY_PENDING_ORDER_EXPIRE = "pending_order_expire_at"
        private const val KEY_MASTER = "master_enabled"
        private const val KEY_MODE = "current_mode"
        private const val KEY_AD_KEYWORDS = "ad_keywords"
        private const val KEY_END_KEYWORDS = "end_keywords"
        private const val KEY_SMART_MAX_WAIT = "smart_max_wait_seconds"
        private const val KEY_READY_KEYWORDS = "ready_keywords"
        private const val KEY_AD_WAIT_KEYWORDS = "ad_wait_keywords"
        private const val KEY_EXCLUDE_KEYWORDS = "exclude_keywords"
        private const val KEY_AD_WAIT_TIMEOUT = "ad_wait_timeout_seconds"
        private const val KEY_PROGRESS_DETECT = "progress_detect_enabled"
        private const val KEY_DRAMA_PHASE_LABEL = "drama_phase_label"
        private const val KEY_LAST_SCROLL_REASON = "last_scroll_reason"
        private const val KEY_PAUSED = "paused"
        private const val KEY_FOREGROUND_PACKAGE = "foreground_package"
        private const val KEY_LAST_EVENT_AT = "last_event_at"
        private const val KEY_LAST_EVENT_PACKAGE = "last_event_package"
        private const val KEY_LAST_EVENT_TEXT_COUNT = "last_event_text_count"
        private const val KEY_LAST_EVENT_SAMPLE = "last_event_sample"
        private const val KEY_LAST_EVENT_WINDOW_COUNT = "last_event_window_count"
        private const val KEY_LAST_LOWER_TEXT_COUNT = "last_lower_text_count"
        private const val KEY_LAST_LOWER_SAMPLE = "last_lower_sample"
        private const val KEY_LAST_JUDGE_TEXT = "last_judge_text"
        private const val KEY_LAST_GESTURE_OK = "last_gesture_ok"
        private const val KEY_LAST_GESTURE_STATE = "last_gesture_state"
        private const val KEY_LAST_GESTURE_AT = "last_gesture_at"
        private const val KEY_GESTURE_COMPLETED_COUNT = "gesture_completed_count"
        private const val KEY_GESTURE_CANCELLED_COUNT = "gesture_cancelled_count"
        private const val KEY_LAST_GESTURE_PATH = "last_gesture_path"
        private const val KEY_KEEP_ALIVE_ARMED = "keep_alive_armed"
        private const val KEY_LAST_ACCESSIBILITY_LISTED = "last_accessibility_listed"
        private const val KEY_LAST_ACCESSIBILITY_LOST_AT = "last_accessibility_lost_at"
        private const val KEY_LAST_BOOT_RECOVERY_AT = "last_boot_recovery_at"
        private const val KEY_LAST_ACCESSIBILITY_CHECK_AT = "last_accessibility_check_at"
        private const val KEY_LAST_BOOT_SKIPPED_AT = "last_boot_skipped_at"
        private const val KEY_KEEP_ALIVE_AUTO_GUARD = "keep_alive_auto_guard"
        private const val KEY_LAST_AUTO_RESTORE_AT = "last_auto_restore_at"
        private const val KEY_AUTO_RESTORE_COUNT = "auto_restore_count"
        private const val KEY_LAST_AUTO_RESTORE_RESULT = "last_auto_restore_result"
        private const val KEY_TIMED_FALLBACK_ENABLED = "timed_fallback_enabled"
        private const val KEY_TIMED_FALLBACK_SECONDS = "timed_fallback_seconds"
        private const val KEY_VISUAL_DETECT_ENABLED = "visual_detect_enabled"
        private const val KEY_VISUAL_TEXT_FALLBACK = "visual_text_fallback"
        private const val KEY_LAST_VISUAL_SCORE = "last_visual_score"
        private const val KEY_LAST_VISUAL_HIT = "last_visual_hit"
        private const val KEY_LAST_VISUAL_AT = "last_visual_at"
        private const val KEY_LAST_VISUAL_STATUS = "last_visual_status"
        private const val KEY_VISUAL_SCAN_COUNT = "visual_scan_count"
        private const val KEY_VISUAL_THRESHOLD = "visual_threshold"
        private const val KEY_LAST_VISUAL_SCALE = "last_visual_scale"
        private const val KEY_LAST_VISUAL_ORIENTATION = "last_visual_orientation"
        private const val KEY_LAST_VISUAL_ROI = "last_visual_roi"
        private const val KEY_LAST_VISUAL_TEMPLATE_SET = "last_visual_template_set"
        private const val KEY_LAST_VISUAL_GATE_PASSED = "last_visual_gate_passed"
        private const val KEY_LAST_VISUAL_GATE_TOTAL = "last_visual_gate_total"
        private const val KEY_PROFILE_PACKAGE = "profile_package"
        private const val KEY_PROFILE_ENABLED = "profile_enabled"
        private const val KEY_PROFILE_THRESHOLD = "profile_threshold"
        private const val KEY_EXCLUSIVE_MODE_INITIALIZED = "exclusive_mode_initialized"
        private const val KEY_MARKERS_JSON = "markers_json"
        private const val KEY_TIMED_ACTIONS_JSON = "timed_actions_json"
        private const val KEY_PICK_MODE_ACTIVE = "pick_mode_active"
        private const val KEY_GRID_PANEL_OFFSET_X = "grid_panel_offset_x"
        private const val KEY_GRID_PANEL_OFFSET_Y = "grid_panel_offset_y"
        private const val KEY_LAST_ACTIVE_PROFILE = "last_active_profile"
        private const val KEY_CUSTOM_PACKAGES = "custom_packages"
        private const val KEY_TARGET_ENABLED = "target_enabled"
        private const val KEY_TARGET_INTERVAL = "target_interval"
        private const val KEY_TARGET_MODE = "target_mode"

        /** 按 (App, 方向) 取阈值时使用的方向标识，也是 SharedPreferences 键后缀。 */
        const val ORIENTATION_PORTRAIT = "portrait"
        const val ORIENTATION_LANDSCAPE = "landscape"

        /** 互斥组标识，供 setProfileEnabledExclusive 的返回值与界面 toast 使用。 */
        const val EXCLUSIVE_GROUP_QISHUI = "qishui"
        const val EXCLUSIVE_GROUP_DRAMA = "drama"

        /** 汽水音乐组：只有汽水音乐一个 key。 */
        val QISHUI_GROUP: List<String> = listOf(AppProfiles.KEY_QISHUI)

        /** 短剧组：红果免费短剧 + 红果免费漫剧，一起开一起关。 */
        val DRAMA_GROUP: List<String> = listOf(
            AppProfiles.KEY_HONGGUO_DRAMA,
            AppProfiles.KEY_HONGGUO_COMIC
        )

        /** 方向判定的唯一口径：与 ZnccTemplateDetector.specFor 的「宽 > 高」完全一致。 */
        fun orientationOfScreen(width: Int, height: Int): String =
            if (width > height) ORIENTATION_LANDSCAPE else ORIENTATION_PORTRAIT

        /** 方向标识的中文显示名，供界面与诊断行使用。 */
        fun orientationLabel(orientation: String): String =
            if (orientation == ORIENTATION_LANDSCAPE) "横屏" else "竖屏"
    }
}
