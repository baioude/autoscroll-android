package com.autoscroll.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentValues
import android.graphics.Bitmap
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.alipay.sdk.app.PayTask
import java.io.File
import java.util.Locale

/**
 * 主界面。
 * 使用传统 View 在代码中构建，不依赖布局 XML，也不依赖 AndroidX。
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var licenseManager: LicenseManager
    private lateinit var container: LinearLayout
    /** 卡片方法的实际挂载目标；展开高级设置时临时指向子容器。 */
    private lateinit var renderTarget: LinearLayout
    private val handler = Handler(Looper.getMainLooper())

    private var foregroundText: TextView? = null
    private var accessibilityText: TextView? = null
    private var phaseText: TextView? = null
    private var scrollReasonText: TextView? = null
    private var diagModeText: TextView? = null
    private var diagEventText: TextView? = null
    private var diagSampleText: TextView? = null
    private var livePackageText: TextView? = null
    private var liveLowerText: TextView? = null
    private var liveJudgeText: TextView? = null
    private var liveGestureText: TextView? = null
    private var liveSwitchText: TextView? = null
    private var liveVisualText: TextView? = null
    private var serverStatusText: TextView? = null
    private var licenseStatusText: TextView? = null
    private var paymentStatusText: TextView? = null
    private var refreshRunnable: Runnable? = null
    private var verifyRunnable: Runnable? = null
    private var orderPollRunnable: Runnable? = null
    private var qrDialog: Dialog? = null
    /** API<=28 申请存储权限期间暂存的待保存二维码。 */
    private var pendingSaveBitmap: Bitmap? = null
    private var pendingSaveOrderNo: String = ""

    private var deviceId: String = ""
    private var lastConnection: String = "未连接"
    private var lastDetail: String = ""
    private var lastKnownLicensed: Boolean = false
    /** 上次 render() 时的已退款失效标记，供异步 verify 回调判断是否必须重建界面。 */
    private var lastKnownRevoked: Boolean = false
    private var lastSyncAttemptAt: Long = 0L
    private var pollStartedAt: Long = 0L
    private var lastOrderError: String = ""
    private var paymentStatusValue: String = ""
    /**
     * 兑换激活码输入框的当前文本。render() 会 removeAllViews() 全量重建卡片，
     * 而 EditText 无 id / 无状态保存；缓存一份文本，避免异步 verify / 兑换成功回调
     * 触发的 render() 清空「正在输入的下一个码」。仅兑换成功时清空。
     */
    private var pendingActivationInput: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ApiClient.init(this)
        prefs = Prefs(this)
        // 进程重启后不会残留悬浮网格；仅在网格确实未显示时清掉可能残留的设点门禁。
        if (!GridOverlayController.isShowing()) prefs.pickModeActive = false
        // 悬浮网格保存点位后立刻重建卡片，返回界面时还有 onResume 的 render() 兜底。
        GridOverlayController.onMarkersChanged = { render() }
        licenseManager = LicenseManager(prefs)
        val device = DeviceId.resolve(this, prefs)
        deviceId = device.id

        val scrollView = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        scrollView.addView(container)
        setContentView(scrollView)

        requestNotificationPermissionIfNeeded()
        lastKnownLicensed = licenseManager.isLicensed
        AutoScrollAccessibilityService.onLicenseChanged(lastKnownLicensed)
        ensureExclusiveModeInitialized()
        render()
        // MainActivity 实例 / 进程被回收时，支付确认页的 relay Intent 会新建实例走
        // onCreate 而不是 onNewIntent；这里补上兜底消费，避免「确认支付」被静默丢弃。
        // deviceId、prefs、handler 均已在 render() 之前初始化。
        handlePaymentRelay(intent)
        startRefresh()
        if (!ServerConfig.FREE_TEST_BUILD) {
            syncLicense()
            startPeriodicVerify()
            if (prefs.pendingOrderNo.isNotEmpty()) startOrderPolling(false)
            if (device.changed) {
                Toast.makeText(this, "设备标识已变化，请重新激活授权", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Activity 仍在栈中时，支付确认页的 relay Intent 由 CLEAR_TOP + SINGLE_TOP 送到这里。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePaymentRelay(intent)
    }

    /**
     * 统一消费支付确认页回传的档位码。
     *
     * onCreate（实例 / 进程被回收后新建）与 onNewIntent（原实例被带回）都必须调用，
     * 否则点了「确认支付」只会看到首页、支付静默不触发。消费后 removeExtra +
     * setIntent，避免旋转或再次进入时重复下单。只把档位码交给既有 startPayment()，
     * 下单与唤起链路仍唯一；relay Button 只作「下单中禁用 / 回调恢复」标记，不挂载界面。
     */
    private fun handlePaymentRelay(intent: Intent) {
        val plan = intent.getStringExtra(EXTRA_PAYMENT_PLAN).orEmpty()
        if (plan.isEmpty()) return
        intent.removeExtra(EXTRA_PAYMENT_PLAN)
        setIntent(intent)
        if (MemberPlans.byCode(plan) == null) {
            Toast.makeText(this, "套餐信息无效，请重新选择", Toast.LENGTH_SHORT).show()
            return
        }
        startPayment(plan, Button(this))
    }

    override fun onResume() {
        super.onResume()
        // 授权状态或无障碍开关可能在外部被修改，返回界面时重新渲染。
        render()
        // 「回 App 又正常几分钟」的兜底：不依赖 60s 同步节流，也不等网络授权回调，
        // 直接让服务侧按授权 / 息屏门禁重启识别循环；服务未启动时静默忽略。
        AutoScrollAccessibilityService.ensureScanRunning()
        // 悬浮窗授权页返回后自动补一次显示，避免用户再点一次「显示悬浮按钮」。
        if (Settings.canDrawOverlays(this) && OverlayController.consumePermissionRequest()) {
            OverlayController.showIfPermitted(this)
        }
        if (!ServerConfig.FREE_TEST_BUILD) {
            if (System.currentTimeMillis() - lastSyncAttemptAt > RESUME_SYNC_INTERVAL_MS) syncLicense()
            if (prefs.pendingOrderNo.isNotEmpty() && orderPollRunnable == null) startOrderPolling(false)
        }
    }

    override fun onDestroy() {
        refreshRunnable?.let { handler.removeCallbacks(it) }
        verifyRunnable?.let { handler.removeCallbacks(it) }
        orderPollRunnable?.let { handler.removeCallbacks(it) }
        dismissQrDialog()
        GridOverlayController.onMarkersChanged = null
        pendingSaveBitmap = null
        pendingSaveOrderNo = ""
        super.onDestroy()
    }

    /** 根据授权状态重建界面。 */
    private fun render() {
        lastKnownRevoked = prefs.licenseRevoked
        renderTarget = container
        container.removeAllViews()
        foregroundText = null
        accessibilityText = null
        phaseText = null
        scrollReasonText = null
        diagModeText = null
        diagEventText = null
        diagSampleText = null
        livePackageText = null
        liveLowerText = null
        liveJudgeText = null
        liveGestureText = null
        liveSwitchText = null
        liveVisualText = null
        serverStatusText = null
        licenseStatusText = null
        paymentStatusText = null
        addTitle()
        // 两个分支共用的首屏会员服务入口：明确经营内容，供首页审核截图直接截到。
        addMemberServiceEntry()
        if (ServerConfig.FREE_TEST_BUILD) {
            // 免费测试版首屏只保留四个固定 App 的对应功能，不再让用户配置关键词 / 模式 / 目标启用。
            addFreeTestCard()
            addProfileCards()
            addVisualDetectCard()
            addLiveDiagnosticCard()
            addPermissionCard()
            addBackgroundKeepAliveCard()
            addQishuiCard()
            addSimpleGlobalCard()
            addTimedFallbackCard()
            addAdvancedSettingsCard()
        } else {
            // 激活码授权版：兑换激活码与应用内「购买会员」两种获得授权的方式并存。
            // 购买会员固定走支付宝 APP 支付（服务端 alipay.trade.app.pay 下单 + SDK 唤起），
            // 微信二维码链路代码完整保留但不在本版界面提供入口。
            // 兑换卡常驻：已授权后也要能继续兑换新码叠加授权时长（服务端按 device_id
            // 以 max(当前时间, 已有最新 expire_at) 为基准叠加）；状态卡置于兑换卡上方。
            if (licenseManager.isLicensed) addLicenseStatusCard()
            // 已退款失效专用提示挂在 isLicensed 门禁之外，未授权时也一定看得到。
            addRevokedNotice()
            addActivationCard()
            addPurchaseCard()
            // 总开关带授权门禁，替代免费测试版的 addSimpleGlobalCard()，不绕过授权。
            addGlobalCard()
            // 以下功能卡与授权方式无关，与免费测试版首屏保持一致，切版不丢功能：
            // 四个固定 App、汽水音乐动作序列、定时兜底、高级设置、权限与常驻控制。
            addProfileCards()
            addQishuiCard()
            addTimedFallbackCard()
            addAdvancedSettingsCard()
            addPermissionCard()
            addBackgroundKeepAliveCard()
            // 实时诊断卡常驻（含第 ⑥ 行）；图像识别卡只在已授权时展示，
            // 避免卡片文案「命中就自动向上滑动」与未授权不滑的门禁矛盾。
            addLiveDiagnosticCard()
            if (licenseManager.isLicensed) {
                addKeywordCard()
                addTargetsCard()
                addCustomPackageCard()
                addVisualDetectCard()
            }
        }
        addFooterCard()
    }

    /** 标题区域。 */
    private fun addTitle() {
        val title = TextView(this).apply {
            text = "自动滑动助手"
            textSize = 22f
            setTextColor(resources.getColor(R.color.text_primary, theme))
            gravity = Gravity.CENTER
        }
        renderTarget.addView(title, matchWrap())

        val subtitle = TextView(this).apply {
            text = if (ServerConfig.FREE_TEST_BUILD) {
                "短视频 / 短剧 播完自动切换 · 免费测试版"
            } else {
                "短视频 / 短剧 播完自动切换 · 激活码兑换 / 支付宝购买会员"
            }
            textSize = 12f
            gravity = Gravity.CENTER
        }
        renderTarget.addView(subtitle, matchWrap())
    }

    /**
     * 首屏「会员服务」入口区（支付宝开放平台审核截图第 1 张：首页截图）。
     *
     * 紧随 addTitle() 挂载，仅正式版（激活码授权版）首屏可见，单独打开 App
     * 首屏即可截到完整经营内容：服务名称、服务内容、会员权益、套餐价格、
     * 支付方式与进入商品 / 服务页的醒目按钮。本卡只做展示与跳转，
     * 不改授权门禁、不创建订单、不判定支付结果。
     * 免费功能测试版不出现付费入口，与「无需付费、无需联网」口径一致，也避免
     * 测试版沿商品页 / 支付页路径发出网络请求或创建订单。
     */
    private fun addMemberServiceEntry() {
        if (ServerConfig.FREE_TEST_BUILD) return
        val card = card()
        card.addView(sectionLabel("会员服务 · ${MemberPlans.SERVICE_NAME}"), matchWrap())

        card.addView(TextView(this).apply {
            text = "经营内容：${MemberPlans.SERVICE_DESC}"
            textSize = 13f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "会员权益：${MemberPlans.COMMON_BENEFITS}"
            textSize = 12f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "${MemberPlans.priceSummary()}\n支付方式：${MemberPlans.PAYMENT_METHOD}"
            textSize = 13f
            setTextColor(resources.getColor(R.color.text_primary, theme))
        }, matchWrap())

        val entryButton = Button(this).apply {
            text = "查看会员套餐与价格（商品 / 服务页）"
            textSize = 16f
            setBackgroundColor(resources.getColor(R.color.primary, theme))
            setTextColor(0xFFFFFFFF.toInt())
        }
        entryButton.setOnClickListener {
            startActivity(Intent(this@MainActivity, MemberStoreActivity::class.java))
        }
        card.addView(entryButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 免费功能测试版说明卡：明确无付费、无授权、无联网，并给出测试步骤。 */
    private fun addFreeTestCard() {
        val card = card()
        card.addView(sectionLabel("免费功能测试版"))

        card.addView(TextView(this).apply {
            text = "本版本为功能测试版：无需付费、无需激活码、无需联网、无需服务器；全部功能已解锁，仅供本人真机验证。"
            textSize = 14f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "本版只做三件事，不需要配置关键词、模式或目标 App：红果免费短剧 / 红果免费漫剧出现「上滑继续观看短剧」提示条时（本版改为看图片、不再读文字）自动上滑；汽水音乐按你标记的点和动作序列循环执行；抖音功能待开发，敬请期待。"
            textSize = 13f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "已开放的功能下方各有「开启」大按钮，默认已开启（抖音为「待开发，敬请期待」，没有开关）；权限按钮就在首屏。第一次使用先点「打开无障碍设置」。本版已不再用包名做拦截，也不再靠读文字判定短剧提示：系统周期性截屏，与你提供的提示条做图像特征匹配，命中就滑。若没生效，看「实时识别」卡第 ⑥ 行的相似度；必要时开启「兼容模式」或「定时兜底」。"
            textSize = 12f
        }, matchWrap())

        val testButton = Button(this).apply { text = "立即滑动一次（自检手势）" }
        testButton.setOnClickListener {
            val ok = AutoScrollAccessibilityService.requestTestSwipe()
            Toast.makeText(
                this,
                if (ok) "已派发上滑手势：屏幕应向上翻动" else "无障碍服务未连接，请重新开关无障碍并重启本 App 后再试",
                Toast.LENGTH_LONG
            ).show()
        }
        card.addView(testButton, matchWrap())

        card.addView(TextView(this).apply {
            text = "自检用法：先点上方按钮，若屏幕动了说明手势能力正常；若没动，说明无障碍服务没真正连上，不是功能逻辑问题。"
            textSize = 12f
        }, matchWrap())

        renderTarget.addView(card, matchWrap())
    }

    /**
     * 老用户升级一次性收敛：装上新版后默认只开短剧组（红果免费短剧 + 红果免费漫剧）。
     * 若检测到用户已显式切到汽水（汽水开、短剧组全关），视为已初始化，不改动任何开关。
     * 抖音保持原值不变，comingSoon=true 使其不生效，也不参与互斥。
     */
    private fun ensureExclusiveModeInitialized() {
        if (prefs.exclusiveModeInitialized) return
        val qishuiOn = prefs.isProfileEnabled(AppProfiles.KEY_QISHUI)
        val dramaOn = Prefs.DRAMA_GROUP.any { prefs.isProfileEnabled(it) }
        if (qishuiOn && !dramaOn) {
            prefs.exclusiveModeInitialized = true
            return
        }
        prefs.initializeExclusiveMode()
        // 收敛后汽水组已关闭：显式停循环、隐藏面板；重复调用安全。
        AutoScrollAccessibilityService.stopActionLoop()
        OverlayController.hide(applicationContext)
    }

    /**
     * 互斥切换后收敛运行时链路：汽水组关则停动作循环并隐藏悬浮面板；
     * 短剧组全关则停定时兜底。识别链路靠既有 shouldScan() / dramaEnabled 门禁自然停，
     * 不新增重复门禁。所有调用均为幂等空安全调用。
     */
    private fun applyExclusiveRuntimeState() {
        if (!prefs.isProfileEnabled(AppProfiles.KEY_QISHUI)) {
            AutoScrollAccessibilityService.stopActionLoop()
            OverlayController.hide(applicationContext)
        }
        if (Prefs.DRAMA_GROUP.all { !prefs.isProfileEnabled(it) }) {
            AutoScrollAccessibilityService.stopTimedFallback()
        }
    }

    /** 互斥切换不静默；无障碍服务未连接时沿用原有的设置页引导。 */
    private fun showExclusiveToast(message: String) {
        val connected = AutoScrollAccessibilityService.isServiceConnected()
        val text = if (connected) message else "$message；请先开启「自动滑动助手」的无障碍服务"
        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
        if (!connected) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /* ---------------- 四个固定 App 的对应功能 ---------------- */

    /** 四张固定 App 卡片：只暴露「启用 / 停用」与行为说明，其余一概不出现。 */
    private fun addProfileCards() {
        // 互斥会改到别的卡片的开关，收集所有重绘闭包，点击后统一重绘，
        // 否则会出现「按钮显示已开启、其实已被互斥关掉」。
        val paintClosures = ArrayList<() -> Unit>()
        for (profile in AppProfiles.ALL) {
            val card = card()
            card.addView(sectionLabel(profile.name))
            // 待开发的功能只做占位展示：不给可点的开关，也不挂包名校准 / 阈值行，
            // 避免「显示敬请期待、后台却仍在自动滑动」的自相矛盾形态。
            if (profile.comingSoon) {
                card.addView(TextView(this).apply {
                    text = profile.hint
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTextColor(resources.getColor(R.color.text_primary, theme))
                }, matchWrap())
                card.addView(TextView(this).apply {
                    text = "该 App 的自动滑动功能正在开发中，暂不提供开启开关与阈值设置。"
                    textSize = 11f
                }, matchWrap())
                renderTarget.addView(card, matchWrap())
                continue
            }
            card.addView(TextView(this).apply {
                text = profile.hint
                textSize = 13f
            }, matchWrap())

            val button = Button(this).apply {
                textSize = 16f
                setBackgroundColor(resources.getColor(R.color.primary, theme))
                setTextColor(0xFFFFFFFF.toInt())
            }
            fun paintButton() {
                val on = prefs.isProfileEnabled(profile.key)
                button.text = if (on) "✓ 已开启 · 点击停用"
                else "○ 未开启 · 点击开启「${profile.name}」"
                button.alpha = if (on) 1.0f else 0.55f
            }
            paintClosures.add { paintButton() }
            paintButton()
            button.setOnClickListener {
                val next = !prefs.isProfileEnabled(profile.key)
                // 集中式互斥入口：同组一起开关，开启本组同时关闭另一组。
                val autoClosedGroup = prefs.setProfileEnabledExclusive(profile.key, next)
                prefs.exclusiveModeInitialized = true
                applyExclusiveRuntimeState()
                if (next && profile.mode == AppProfiles.MODE_TIMED_ACTIONS) {
                    AutoScrollAccessibilityService.startActionLoop()
                }
                when {
                    autoClosedGroup == Prefs.EXCLUSIVE_GROUP_DRAMA -> {
                        showExclusiveToast("汽水音乐已开启，已自动关闭短剧/漫剧")
                    }
                    autoClosedGroup == Prefs.EXCLUSIVE_GROUP_QISHUI -> {
                        showExclusiveToast("短剧已开启，已自动关闭汽水音乐")
                    }
                    next -> {
                        if (!AutoScrollAccessibilityService.isServiceConnected()) {
                            Toast.makeText(
                                this@MainActivity,
                                "已开启。请在本页开启「自动滑动助手」的无障碍服务，再回来使用",
                                Toast.LENGTH_LONG
                            ).show()
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        } else {
                            Toast.makeText(this@MainActivity, "${profile.name} 已开启", Toast.LENGTH_SHORT).show()
                        }
                    }
                    else -> {
                        Toast.makeText(this@MainActivity, "${profile.name} 已停用", Toast.LENGTH_SHORT).show()
                    }
                }
                // 互斥可能改了别的卡片，必须重绘全部而不是只重绘当前卡片。
                paintClosures.forEach { paint -> paint() }
            }
            card.addView(button, matchWrap())

            card.addView(TextView(this).apply {
                text = "识别包名：${prefs.getProfilePackage(profile.key)}" +
                    if (prefs.lastActiveProfile == profile.name) "  ｜ 当前生效 ✓" else ""
                textSize = 11f
            }, matchWrap())

            // 只有短剧 / 漫剧走图像识别，才需要按方向单独标定阈值；抖音、汽水音乐不加。
            if (profile.mode == AppProfiles.MODE_DRAMA_READY) {
                card.addView(TextView(this).apply {
                    text = "本 App 竖屏 / 横屏各配一个命中阈值：竖屏看底部提示条，横屏看右上角提示条。"
                    textSize = 11f
                }, matchWrap())
                addProfileThresholdRow(card, profile.key, Prefs.ORIENTATION_PORTRAIT, "竖屏阈值")
                addProfileThresholdRow(card, profile.key, Prefs.ORIENTATION_LANDSCAPE, "横屏阈值")
            }
            renderTarget.addView(card, matchWrap())
        }
    }

    /**
     * 单个 App × 单个方向的阈值输入行，复用「保存灵敏度」的数字输入 + 保存按钮 + toast 样式。
     * 输入为百分比，落盘为千分制（pct*10、范围 40~95 / 400~950）。
     * 横屏负样本最高 0.6647，低于 665‰ 必然误触，保存时钳制到 665‰ 并明确提示。
     */
    private fun addProfileThresholdRow(
        card: LinearLayout,
        key: String,
        orientation: String,
        label: String
    ) {
        card.addView(TextView(this).apply {
            text = "${label}（默认 72%，范围 40~95%，改完下一帧生效）"
            textSize = 11f
        }, matchWrap())

        val current = prefs.getProfileThreshold(key, orientation)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.1f", current / 10f))
            hint = "${label}百分比（40~95，默认 72）"
            setSingleLine(true)
        }
        card.addView(input, matchWrap())

        val button = Button(this).apply { text = "保存${label}" }
        button.setOnClickListener {
            val pct = input.text.toString().toDoubleOrNull()?.coerceIn(40.0, 95.0) ?: 72.0
            var permille = (pct * 10).toInt().coerceIn(400, 950)
            val clamped = orientation == Prefs.ORIENTATION_LANDSCAPE &&
                permille < MIN_LANDSCAPE_THRESHOLD_PERMILLE
            if (clamped) permille = MIN_LANDSCAPE_THRESHOLD_PERMILLE
            prefs.setProfileThreshold(key, orientation, permille)
            input.setText(String.format(Locale.US, "%.1f", permille / 10f))
            AutoScrollAccessibilityService.applyVisualThreshold()
            toast(
                if (clamped) {
                    "横屏低于 66.5% 会误触，已调整为 66.5%"
                } else {
                    "${label}已设为 ${permille / 10f}%，下一帧生效"
                }
            )
        }
        card.addView(button, matchWrap())
    }

    /**
     * 图像识别主卡（1.7.0-test）：不再靠读文字，而是周期性截屏、用提示条图像做特征匹配，
     * 命中「上滑继续观看短剧」就上滑。提供「立即识别一次」让用户当场验证检测器是否工作。
     */
    private fun addVisualDetectCard() {
        val card = card()
        card.addView(sectionLabel("图像识别（本版主要判定方式）"))
        card.addView(TextView(this).apply {
            text = "本版已按你的要求改成看图片：系统每隔约 2 秒截一次屏，与你提供的「上滑继续观看短剧」提示条做图像特征匹配，命中就自动向上滑动。不再依赖无障碍能不能读到文字——短剧把提示画成图片 / 自绘文字也能识别。"
            textSize = 13f
        }, matchWrap())

        val supported = AutoScrollAccessibilityService.isVisualSupported()
        card.addView(TextView(this).apply {
            text = if (supported) {
                "系统截屏能力：支持 ✓（Android 11 及以上）\n检测实现：" +
                    AutoScrollAccessibilityService.visualTemplateInfo()
            } else {
                "系统截屏能力：不支持 ✗（需 Android 11 及以上）\n已自动退回文字判定，可在下方开启「兼容模式」。"
            }
            textSize = 11f
        }, matchWrap())

        val mainSwitch = Switch(this).apply {
            text = "启用图像识别（红果免费短剧 / 漫剧）"
            isChecked = prefs.visualDetectEnabled
        }
        mainSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.visualDetectEnabled = checked
            toast(if (checked) "图像识别已开启" else "图像识别已关闭")
        }
        card.addView(mainSwitch, matchWrap())

        val compatSwitch = Switch(this).apply {
            text = "兼容模式：同时用文字判定（默认关）"
            isChecked = prefs.visualTextFallbackEnabled
        }
        compatSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.visualTextFallbackEnabled = checked
            toast(if (checked) "已开启文字判定兼容模式" else "已关闭文字判定兼容模式")
        }
        card.addView(compatSwitch, matchWrap())

        val scanButton = Button(this).apply { text = "立即识别一次（当前屏幕自检）" }
        scanButton.setOnClickListener {
            val ok = AutoScrollAccessibilityService.requestVisualScan()
            toast(
                when {
                    ok -> "已发起一次截屏识别，看下方「实时识别」第 ⑥ 行的相似度"
                    prefs.pickModeActive -> "屏幕取点网格显示中，暂不截屏；退出网格后可识别"
                    else -> "无障碍服务未连接，请先开启服务"
                }
            )
        }
        card.addView(scanButton, matchWrap())

        card.addView(TextView(this).apply {
            text = "下方输入框仅为兼容默认值（默认 72%），不影响识别，点了保存也不会改变实际判定；" +
                "请到上方红果免费短剧 / 漫剧卡片按竖屏、横屏分别设置阈值（范围 40~95%）。"
            textSize = 11f
        }, matchWrap())

        val thresholdInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((prefs.visualThresholdPermille / 10).toString())
            hint = "兼容默认值（不影响识别）"
            setSingleLine(true)
        }
        card.addView(thresholdInput, matchWrap())
        val thresholdButton = Button(this).apply { text = "保存灵敏度" }
        thresholdButton.setOnClickListener {
            val pct = thresholdInput.text.toString().toIntOrNull()?.coerceIn(40, 95) ?: 72
            prefs.visualThresholdPermille = pct * 10
            AutoScrollAccessibilityService.applyVisualThreshold()
            toast("已保存兼容默认值 $pct%，并按当前 App / 方向重新应用实际阈值")
        }
        card.addView(thresholdButton, matchWrap())

        card.addView(TextView(this).apply {
            text = "说明：上方全局灵敏度仅保留为兼容默认值（默认 72%）；红果免费短剧 / " +
                "漫剧的竖屏、横屏阈值请在上方对应 App 卡片里分别设置，按当前生效 App 与屏幕方向优先生效。"
            textSize = 11f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "自检用法：把手机停在出现「上滑继续观看短剧 / 剧集」的画面，回到本页点上方按钮，再看「实时识别」第 ⑥ 行。相似度接近或超过阈值就是命中；若显示「近乎全黑」，说明该 App 禁止截屏，请开启「兼容模式」或「定时兜底」。竖屏看底部提示条，横屏看右上角提示条；若 ⑥ 行的方向 / ROI / 模板集与实际方向不符，或门控通过数为 0，先对照第 ⑥ 行排查方向自适应 ROI 与模板集。"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /**
     * 实时识别诊断卡：把「读到什么 / 判定什么 / 手势成没成功」直接摆到首屏，
     * 不用拉到页脚、也不用截图，用户当场就能看出自动滑动卡在哪一环。
     */
    private fun addLiveDiagnosticCard() {
        val card = card()
        card.addView(sectionLabel("实时识别（没生效就看这里）"))

        livePackageText = TextView(this).apply { textSize = 12f }
        card.addView(livePackageText, matchWrap())
        liveLowerText = TextView(this).apply { textSize = 12f }
        card.addView(liveLowerText, matchWrap())
        liveJudgeText = TextView(this).apply { textSize = 12f }
        card.addView(liveJudgeText, matchWrap())
        liveGestureText = TextView(this).apply { textSize = 12f }
        card.addView(liveGestureText, matchWrap())
        liveSwitchText = TextView(this).apply { textSize = 12f }
        card.addView(liveSwitchText, matchWrap())
        liveVisualText = TextView(this).apply { textSize = 12f }
        card.addView(liveVisualText, matchWrap())

        card.addView(TextView(this).apply {
            text = "判断方法：打开短剧广告页回到本页看这几行。图像识别看第 ⑥ 行的相似度与命中状态；" +
                "若显示「近乎全黑」，说明该 App 禁止截屏，请开启「兼容模式」或下方「定时兜底」。"
            textSize = 11f
        }, matchWrap())

        val dumpButton = Button(this).apply { text = "查看当前屏幕读到的全部文字" }
        dumpButton.setOnClickListener {
            val sample = prefs.lastEventSample.ifEmpty { "（空）" }
            val lower = prefs.lastLowerSample.ifEmpty { "（空）" }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("最近一次读到的文字")
                .setMessage(
                    "前台包名：${prefs.foregroundPackage.ifEmpty { "-" }}\n\n" +
                        "全部文字样本（前 80 字）：\n$sample\n\n" +
                        "视频下方文字（前 120 字）：\n$lower"
                )
                .setPositiveButton("知道了", null)
                .show()
        }
        card.addView(dumpButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /**
     * 定时兜底：默认关闭。短剧 / 漫剧常用自绘文字，无障碍读不到提示时，
     * 用户可手动开启按固定间隔上滑。间隔默认 30 秒并可调，尽量不打断正片。
     */
    private fun addTimedFallbackCard() {
        val card = card()
        card.addView(sectionLabel("定时兜底（自动识别读不到文字时才开）"))
        card.addView(TextView(this).apply {
            text = "如果上方「实时识别」里下半区文字一直是 0，说明 App 把「上滑继续观看短剧」画成了图片，无障碍读不到。开启本开关后，会按你设定的秒数自动上滑一次。注意：它是固定间隔滑动，可能打断正片，不需要时请关掉。"
            textSize = 12f
        }, matchWrap())

        val secondsInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.timedFallbackSeconds.toString())
            hint = "间隔秒数（3~3600）"
            setSingleLine(true)
        }
        card.addView(secondsInput, matchWrap())

        val running = AutoScrollAccessibilityService.isTimedFallbackRunning()
        val toggle = Button(this).apply {
            text = if (running) "停止定时滑动" else "开启定时滑动"
            if (running) alpha = 0.6f
        }
        toggle.setOnClickListener {
            if (AutoScrollAccessibilityService.isTimedFallbackRunning()) {
                prefs.timedFallbackEnabled = false
                AutoScrollAccessibilityService.stopTimedFallback()
                toast("定时滑动已停止")
            } else {
                val secs = secondsInput.text.toString().toIntOrNull()?.coerceIn(3, 3600) ?: 30
                prefs.timedFallbackSeconds = secs
                prefs.timedFallbackEnabled = true
                val ok = AutoScrollAccessibilityService.startTimedFallback()
                toast(if (ok) "已开启：每 $secs 秒上滑一次" else "无障碍服务未连接，请先开启服务")
            }
            render()
        }
        card.addView(toggle, matchWrap())

        card.addView(TextView(this).apply {
            text = "当前状态：${if (running) "运行中（每 ${prefs.timedFallbackSeconds} 秒一次）" else "已停止"}"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    private fun toast(message: String) {
        Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
    }

    /** 汽水音乐：屏幕取点 + 动作序列 + 循环启停。 */
    private fun addQishuiCard() {
        val card = card()
        card.addView(sectionLabel("汽水音乐 · 标记点与动作序列"))
        card.addView(TextView(this).apply {
            text = "用法：先在屏幕上取点（给按键或滑动位置起个名字），再添加动作，例如「等 5 秒后点击点赞按钮」「再等 8 秒后在封面处向上滑」。保存后启动循环，动作会按顺序一遍遍重复执行。"
            textSize = 12f
        }, matchWrap())

        val markers = ActionModels.decodeMarkers(prefs.markersJson)
        val actions = ActionModels.decodeActions(prefs.timedActionsJson)

        card.addView(TextView(this).apply {
            text = "已标记的点位（${markers.size} 个）"
            textSize = 13f
        }, matchWrap())
        if (markers.isEmpty()) {
            card.addView(TextView(this).apply {
                text = "还没有标记点，先点下方「屏幕取点」。"
                textSize = 11f
            }, matchWrap())
        }
        for (m in markers) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${m.name}  (${m.x}, ${m.y})"
                textSize = 12f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val del = Button(this).apply { text = "删除" }
            del.setOnClickListener {
                val list = ActionModels.decodeMarkers(prefs.markersJson)
                list.removeAll { it.name == m.name && it.x == m.x && it.y == m.y }
                prefs.markersJson = ActionModels.encodeMarkers(list)
                render()
            }
            row.addView(del)
            card.addView(row, matchWrap())
        }

        val pickBtn = Button(this).apply { text = "＋ 屏幕取点（添加标记点）" }
        pickBtn.setOnClickListener {
            MarkerPickerDialog(this@MainActivity, markers) { point ->
                val list = ActionModels.decodeMarkers(prefs.markersJson)
                list.add(point)
                prefs.markersJson = ActionModels.encodeMarkers(list)
                Toast.makeText(this@MainActivity, "已保存标记点：${point.name}", Toast.LENGTH_SHORT).show()
                render()
            }.show()
        }
        card.addView(pickBtn, matchWrap())

        card.addView(TextView(this).apply {
            text = "动作序列（${actions.size} 条，循环执行）"
            textSize = 13f
        }, matchWrap())
        if (actions.isEmpty()) {
            card.addView(TextView(this).apply {
                text = "还没有动作，点下方「添加动作」。"
                textSize = 11f
            }, matchWrap())
        }
        for ((index, a) in actions.withIndex()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${index + 1}. 等 ${a.delaySeconds} 秒 → ${ActionModels.typeLabel(a.type)} @ ${a.markerName}"
                textSize = 12f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val del = Button(this).apply { text = "删除" }
            del.setOnClickListener {
                val list = ActionModels.decodeActions(prefs.timedActionsJson)
                if (index in list.indices) list.removeAt(index)
                prefs.timedActionsJson = ActionModels.encodeActions(list)
                AutoScrollAccessibilityService.stopActionLoop()
                render()
            }
            row.addView(del)
            card.addView(row, matchWrap())
        }

        val addBtn = Button(this).apply { text = "＋ 添加动作（等几秒 → 在标记点点击 / 上下滑）" }
        addBtn.setOnClickListener { showAddActionDialog() }
        card.addView(addBtn, matchWrap())

        val running = AutoScrollAccessibilityService.isActionLoopRunning()
        card.addView(TextView(this).apply {
            text = "循环状态：${if (running) "运行中" else "已停止"}"
            textSize = 12f
        }, matchWrap())
        val loopBtn = Button(this).apply {
            text = if (running) "停止循环" else "启动循环（循环执行）"
        }
        loopBtn.setOnClickListener {
            if (AutoScrollAccessibilityService.isActionLoopRunning()) {
                AutoScrollAccessibilityService.stopActionLoop()
            } else {
                if (actions.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请先添加至少一条动作", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val ok = AutoScrollAccessibilityService.startActionLoop()
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "循环已启动" else "无障碍服务未连接，请先在设置里开启服务",
                    Toast.LENGTH_LONG
                ).show()
            }
            render()
        }
        card.addView(loopBtn, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 添加一条动作：等待秒数 + 动作类型 + 标记点。 */
    private fun showAddActionDialog() {
        val markers = ActionModels.decodeMarkers(prefs.markersJson)
        if (markers.isEmpty()) {
            Toast.makeText(this, "请先「屏幕取点」添加至少一个标记点", Toast.LENGTH_LONG).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        box.addView(TextView(this).apply { text = "执行这条动作前等待几秒" })
        val delayInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("5")
            setSingleLine(true)
        }
        box.addView(delayInput)
        box.addView(TextView(this).apply { text = "动作类型" })
        val typeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                ActionModels.TYPE_LABELS
            )
        }
        box.addView(typeSpinner)
        box.addView(TextView(this).apply { text = "在哪个标记点执行" })
        val markerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                markers.map { it.name }
            )
        }
        box.addView(markerSpinner)

        AlertDialog.Builder(this)
            .setTitle("添加动作")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val secs = delayInput.text.toString().toIntOrNull()?.coerceIn(1, 3600) ?: 5
                val type = ActionModels.typeAt(typeSpinner.selectedItemPosition)
                val marker = markers.getOrNull(markerSpinner.selectedItemPosition)
                    ?: return@setPositiveButton
                val list = ActionModels.decodeActions(prefs.timedActionsJson)
                list.add(TimedAction(secs, type, marker.name))
                prefs.timedActionsJson = ActionModels.encodeActions(list)
                Toast.makeText(this, "已添加：等 $secs 秒 → ${ActionModels.typeLabel(type)} @ ${marker.name}", Toast.LENGTH_SHORT).show()
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 免费版总开关：只保留一个开关，模式 / 关键词全部收进高级设置。 */
    private fun addSimpleGlobalCard() {
        val card = card()
        card.addView(sectionLabel("总开关"))
        val master = Switch(this).apply {
            text = "启用自动滑动"
            isChecked = prefs.masterEnabled
        }
        master.setOnCheckedChangeListener { _, checked ->
            prefs.masterEnabled = checked
            if (checked) ForegroundController.ensureStarted(this@MainActivity)
        }
        card.addView(master, matchWrap())
        card.addView(TextView(this).apply {
            text = "四个 App 各自的开关在上方卡片里；关掉总开关会一次性停止全部自动操作。"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 高级设置默认折叠，避免普通用户面对一堆用不上的配置。 */
    private fun addAdvancedSettingsCard() {
        val card = card()
        val toggle = Button(this).apply { text = "高级设置（一般不需要改）" }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        toggle.setOnClickListener {
            if (inner.visibility == View.VISIBLE) {
                inner.visibility = View.GONE
                toggle.text = "高级设置（一般不需要改）"
            } else {
                if (inner.childCount == 0) {
                    renderTarget = inner
                    addProfilePackageCard()
                    addKeywordCard()
                    addTargetsCard()
                    addCustomPackageCard()
                    renderTarget = container
                }
                inner.visibility = View.VISIBLE
                toggle.text = "收起高级设置"
            }
        }
        card.addView(toggle, matchWrap())
        card.addView(inner, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 万一商店渠道包名不同，可在这里校准已开放的固定 App 的包名（待开发的功能不显示）。 */
    private fun addProfilePackageCard() {
        val card = card()
        card.addView(sectionLabel("固定 App 包名校准"))
        card.addView(TextView(this).apply {
            text = "已内置官方包名，通常不用改。若某个 App 完全不生效，可对照手机里实际的包名修改后保存。"
            textSize = 11f
        }, matchWrap())
        for (p in AppProfiles.ALL) {
            if (p.comingSoon) continue
            card.addView(TextView(this).apply { text = p.name; textSize = 12f }, matchWrap())
            val input = EditText(this).apply {
                setText(prefs.getProfilePackage(p.key))
                hint = p.name
                setSingleLine(true)
            }
            card.addView(input, matchWrap())
            val btn = Button(this).apply { text = "保存包名" }
            btn.setOnClickListener {
                val value = input.text.toString()
                if (value.isEmpty()) {
                    Toast.makeText(this@MainActivity, "包名不能为空", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.setProfilePackage(p.key, value)
                Toast.makeText(this@MainActivity, "${p.name} 包名已保存", Toast.LENGTH_SHORT).show()
            }
            card.addView(btn, matchWrap())
        }
        renderTarget.addView(card, matchWrap())
    }

    /**
     * 已退款失效专用提示。
     * 不放在 addLicenseStatusCard() 里：授权被撤销后该卡因 isLicensed=false 根本不会挂载，
     * 用户会永远看不到提示。render() 全量重建时按 prefs.licenseRevoked 决定是否添加。
     * 只用现有 R.color 与 TextView 样式，不新增资源文件。
     */
    private fun addRevokedNotice() {
        if (!prefs.licenseRevoked) return
        val notice = TextView(this).apply {
            text = LicenseManager.REVOKED_DETAIL
            textSize = 15f
            setTextColor(resources.getColor(R.color.accent, theme))
            setBackgroundColor(resources.getColor(R.color.card_background, theme))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        renderTarget.addView(notice, matchWrap())
    }

    /** 兑换激活码区（常驻）；激活码由服务端校验，可反复兑换叠加授权时长。 */
    private fun addActivationCard() {
        val card = card()
        card.addView(sectionLabel("激活授权 · 兑换激活码"))

        card.addView(TextView(this).apply {
            text = "激活码档位：周卡（7 天） / 月卡（30 天） / 年卡（365 天）"
            textSize = 14f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "请输入服务商发放的激活码兑换授权，可继续兑换新码叠加授权时长；" +
                "也可在「购买会员」卡片用支付宝付款开通；旧版离线码不再由本机放行，需由服务端导入后兑换。"
            textSize = 12f
        }, matchWrap())

        val input = EditText(this).apply {
            hint = "请输入激活码，例如 AS-M-20261231-XXXXXX"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine(true)
        }
        // render() 全量重建视图，回填缓存文本；输入变化实时写回缓存，
        // 这样兑换成功回调 / 异步 verify 触发的 render() 都不会打断继续输入下一个码。
        input.setText(pendingActivationInput)
        input.setSelection(input.text.length)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                pendingActivationInput = s?.toString().orEmpty()
            }
        })
        card.addView(input, matchWrap())

        val redeemButton = Button(this).apply { text = "兑换激活码" }
        redeemButton.setOnClickListener {
            val code = input.text.toString().trim()
            if (code.isEmpty()) {
                Toast.makeText(this, "请输入激活码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            redeemButton.isEnabled = false
            licenseManager.redeem(deviceId, code) { result ->
                redeemButton.isEnabled = true
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                if (result.success) {
                    // 兑换新码成功后清除已退款失效提示，避免残留；只在回调里清一次。
                    prefs.licenseRevoked = false
                    // 码已用掉，清空缓存；失败 / 其它 render() 一律保留输入内容。
                    pendingActivationInput = ""
                    lastKnownLicensed = true
                    render()
                }
            }
        }
        card.addView(redeemButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 已激活状态下的授权信息卡片。 */
    private fun addLicenseStatusCard() {
        val card = card()
        card.addView(sectionLabel("授权状态"))
        licenseStatusText = TextView(this).apply {
            text = licenseSummary()
            textSize = 14f
        }
        card.addView(licenseStatusText, matchWrap())

        card.addView(TextView(this).apply {
            text = connectionSummary()
            textSize = 12f
        }, matchWrap())

        val changeButton = Button(this).apply { text = "解除本机授权" }
        changeButton.setOnClickListener {
            licenseManager.clearLocal()
            prefs.masterEnabled = false
            lastKnownLicensed = false
            AutoScrollAccessibilityService.stopCallback?.invoke()
            AutoScrollAccessibilityService.onLicenseChanged(false)
            Toast.makeText(this, "本机授权已清除，可重新兑换激活码", Toast.LENGTH_SHORT).show()
            render()
            syncLicense()
        }
        card.addView(changeButton, matchWrap())

        card.addView(TextView(this).apply {
            text = "「解除本机授权」仅清除本机缓存并重新登录，不会作废激活码；" +
                "服务端仍有效的授权会写回本机。要叠加时长请继续在下方兑换新码。"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 购买会员：固定支付宝 APP 支付，三个档位与订单状态查询。 */
    private fun addPurchaseCard() {
        val card = card()
        card.addView(sectionLabel("购买会员"))

        val serviceReady = ApiClient.isConfigured()
        serverStatusText = TextView(this).apply {
            text = if (serviceReady) connectionSummary() else SERVICE_NOT_READY_HINT
            textSize = 13f
            setTextColor(resources.getColor(if (serviceReady) R.color.text_primary else R.color.accent, theme))
        }
        card.addView(serverStatusText, matchWrap())

        card.addView(TextView(this).apply {
            text = if (serviceReady) {
                "选择会员档位后点按钮，会唤起支付宝 App 完成付款；付款成功后由服务端确认并自动解锁会员。" +
                    "是否到账一律以服务端为准，不以支付宝页面提示为准。"
            } else {
                "会员购买入口会在服务开通后自动启用；无需在本机填写任何地址。"
            }
            textSize = 12f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "支付方式：支付宝"
            textSize = 13f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "选择会员套餐（付款成功自动解锁）"
            textSize = 13f
        }, matchWrap())

        val plansRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // 按钮文字统一从 MemberPlans.byCode() 取 name 与 priceYuan，
        // 不再硬编码价格，避免服务端调价后 App 展示与 /api/plans 不同步。
        fun planButton(code: String): Button {
            val plan = checkNotNull(MemberPlans.byCode(code)) { "会员套餐档位缺失：$code" }
            return Button(this@MainActivity).apply {
                text = "${plan.name}\n${plan.priceYuan} 元"
                isEnabled = serviceReady
            }
        }
        val weekButton = planButton("W")
        val monthButton = planButton("M")
        val yearButton = planButton("Y")
        for (button in listOf(weekButton, monthButton, yearButton)) {
            button.isEnabled = serviceReady
            plansRow.addView(
                button,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        card.addView(plansRow, matchWrap())

        weekButton.setOnClickListener { startPayment("W", weekButton) }
        monthButton.setOnClickListener { startPayment("M", monthButton) }
        yearButton.setOnClickListener { startPayment("Y", yearButton) }

        paymentStatusText = TextView(this).apply {
            text = paymentStatusValue.ifEmpty { defaultPaymentStatus() }
            textSize = 12f
        }
        card.addView(paymentStatusText, matchWrap())

        val queryButton = Button(this).apply {
            text = "我已完成支付，立即查询"
            isEnabled = serviceReady
        }
        queryButton.setOnClickListener {
            if (prefs.pendingOrderNo.isEmpty()) {
                Toast.makeText(this, "请先选择档位创建订单", Toast.LENGTH_SHORT).show()
            } else {
                queryOrderStatus()
            }
        }
        card.addView(queryButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /**
     * 创建订单并唤起支付宝 APP 支付。渠道固定为 alipay；微信二维码链路
     * （fetchAndShowQrCode / 二维码弹窗 / 存相册）代码完整保留，只是本版不提供入口。
     */
    private fun startPayment(plan: String, paymentButton: Button) {
        // 与 onCreate / onResume 的 !FREE_TEST_BUILD 隔离方式一致：免费测试版
        // 不发任何网络请求、不创建订单，任何调用来源都在这里短路。
        if (ServerConfig.FREE_TEST_BUILD) {
            Toast.makeText(this, "免费功能测试版不提供购买会员，无需付费", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ApiClient.isConfigured()) {
            Toast.makeText(this, "授权服务暂不可用，暂无法下单", Toast.LENGTH_SHORT).show()
            return
        }
        val channel = "alipay"
        paymentButton.isEnabled = false
        ApiClient.createOrderAsync(deviceId, plan, channel, object : ApiCallback<OrderResult> {
            override fun onSuccess(result: OrderResult) {
                paymentButton.isEnabled = true
                if (result.orderNo.isEmpty()) {
                    Toast.makeText(this@MainActivity, "服务器未返回订单号，请稍后重试", Toast.LENGTH_LONG).show()
                    return
                }
                prefs.pendingOrderNo = result.orderNo
                prefs.pendingOrderExpireAt = result.expireAt
                lastOrderError = ""
                if (channel == "alipay") {
                    startAlipayAppPay(result)
                } else {
                    // 保留微信二维码链路供以后启用；本版 channel 固定 alipay，不会走到这里。
                    setPaymentStatus("订单 ${result.orderNo} 已创建，请用微信扫一扫付款")
                    startOrderPolling(true)
                    fetchAndShowQrCode(channel, result)
                }
            }

            override fun onError(code: Int, message: String) {
                paymentButton.isEnabled = true
                val text = when (code) {
                    ApiClient.CODE_TOKEN_INVALID -> "登录状态已失效，请稍后重试"
                    ApiClient.CODE_SERVER -> "服务器错误，请稍后重试"
                    else -> message
                }
                Toast.makeText(this@MainActivity, "创建订单失败：$text", Toast.LENGTH_LONG).show()
                setPaymentStatus("创建订单失败：$text")
            }
        })
    }

    /**
     * 支付宝 APP 支付：官方口径为「商家在移动端 App 中集成支付宝 SDK，调起支付宝完成付款」。
     * 服务端 alipay.trade.app.pay 生成 order_string，客户端用官方 SDK 的
     * PayTask.payV2(orderString, true) 在**非 UI 线程**唤起，结果经 Handler 回主线程。
     *
     * 二维码弹窗与「保存二维码到相册」代码完整保留，但 APP 支付不再产生 qr_code，
     * 当前没有二维码降级的数据来源，因此本路径不调用 fetchQrCodeAsync，也不把
     * order_string 伪装成二维码 / 支付链接兜底。
     *
     * 客户端 resultStatus 只作提示，是否发货一律以服务端 /api/pay/alipay/notify
     * 异步通知与 /order/status 查单为准。
     */
    private fun startAlipayAppPay(result: OrderResult) {
        val orderString = try {
            ApiClient.appPayOrderString(result)
        } catch (e: ApiException) {
            val text = e.message ?: "服务器未返回支付宝支付参数"
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            setPaymentStatus("唤起支付宝失败：$text")
            return
        }
        setPaymentStatus("订单 ${result.orderNo} 已创建，正在唤起支付宝")
        startOrderPolling(true)
        Thread {
            try {
                val payResult = PayTask(this@MainActivity).payV2(orderString, true)
                handler.post { handleAlipayPayResult(payResult) }
            } catch (e: Exception) {
                val text = "唤起支付宝失败：${e.message ?: "未知错误"}"
                handler.post {
                    if (isFinishing) return@post
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                    setPaymentStatus(text)
                }
            }
        }.start()
    }

    /** 在主线程处理 payV2 结果；任何非成功分支都给出明确 Toast，不静默吞掉。 */
    private fun handleAlipayPayResult(payResult: Map<String, String>) {
        if (isFinishing) return
        val status = payResult["resultStatus"].orEmpty()
        val memo = payResult["memo"].orEmpty()
        val text = when (status) {
            "9000" -> "支付流程已结束，到账以服务端确认为准"
            "8000" -> "支付结果正在处理中，请稍后查询订单状态"
            "6001" -> "已取消支付宝支付"
            "6002" -> "支付宝支付网络连接出错，请检查网络后重试"
            "4000" -> "支付宝支付失败${if (memo.isEmpty()) "" else "：$memo"}"
            else -> "支付宝支付未完成（resultStatus=$status）${if (memo.isEmpty()) "" else "：$memo"}"
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        setPaymentStatus(text)
        if (status == "9000" || status == "8000") queryOrderStatus()
    }

    /** 微信渠道：下载并显示二维码，同时保留二维码弹窗/保存到相册的完整链路。 */
    private fun fetchAndShowQrCode(channel: String, result: OrderResult) {
        ApiClient.fetchQrCodeAsync(deviceId, result.orderNo, object : ApiCallback<Bitmap> {
            override fun onSuccess(bitmap: Bitmap) {
                if (!isFinishing) {
                    showQrCodeDialog(channel, result.orderNo, bitmap, result.payUrl, result.qrCode)
                }
            }

            override fun onError(code: Int, message: String) {
                val text = when (code) {
                    ApiClient.CODE_ORDER_MISSING -> "订单不存在，请重新下单"
                    ApiClient.CODE_NOT_PAID -> "订单已支付、关闭或过期，请重新下单"
                    ApiClient.CODE_TOKEN_INVALID -> "登录状态已失效，请稍后重试"
                    else -> message
                }
                Toast.makeText(
                    this@MainActivity,
                    "二维码获取失败：$text，可使用浏览器打开支付链接",
                    Toast.LENGTH_LONG
                ).show()
                val orderUnavailable = code == ApiClient.CODE_ORDER_MISSING ||
                    code == ApiClient.CODE_NOT_PAID
                if (orderUnavailable) handleOrderUnavailable(code)
                if (!isFinishing && !orderUnavailable) {
                    showQrCodeDialog(
                        channel, result.orderNo, null, result.payUrl, result.qrCode, text
                    )
                }
                if (code == ApiClient.CODE_TOKEN_INVALID) {
                    licenseManager.refresh(deviceId) { state -> handleLicenseState(state, false) }
                }
            }
        })
    }

    /** 每 3 秒查询订单状态，最长 5 分钟；支付成功后刷新授权并停止轮询。 */
    private fun startOrderPolling(restart: Boolean) {
        if (prefs.pendingOrderNo.isEmpty()) return
        if (restart || pollStartedAt <= 0L) pollStartedAt = System.currentTimeMillis()
        orderPollRunnable?.let { handler.removeCallbacks(it) }

        val runnable = object : Runnable {
            override fun run() {
                if (isFinishing || prefs.pendingOrderNo.isEmpty()) {
                    stopOrderPolling()
                    return
                }
                if (System.currentTimeMillis() - pollStartedAt >= POLL_MAX_MS) {
                    stopOrderPolling()
                    setPaymentStatus("订单查询已超时，请点击“我已完成支付，立即查询”")
                    Toast.makeText(this@MainActivity, "订单查询已超时，请手动查询", Toast.LENGTH_LONG).show()
                    return
                }
                queryOrderStatus()
                if (orderPollRunnable === this && !isFinishing) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
        orderPollRunnable = runnable
        handler.post(runnable)
    }

    /** 停止订单轮询并清理回调。 */
    private fun stopOrderPolling() {
        orderPollRunnable?.let { handler.removeCallbacks(it) }
        orderPollRunnable = null
        pollStartedAt = 0L
    }

    /**
     * 在应用内展示订单二维码。
     * bitmap 为空时展示获取失败的中文提示，并提供浏览器打开兜底入口。
     */
    private fun showQrCodeDialog(
        channel: String,
        orderNo: String,
        bitmap: Bitmap?,
        payUrl: String,
        qrCode: String,
        errorText: String = ""
    ) {
        dismissQrDialog()
        val dialog = Dialog(this)
        dialog.setTitle("订单 $orderNo")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        if (bitmap != null) {
            val image = ImageView(this).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
            }
            root.addView(
                image,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(280)
                ).apply { bottomMargin = dp(12) }
            )
            root.addView(TextView(this).apply {
                text = if (channel == "alipay") {
                    "请用支付宝扫一扫扫描二维码完成支付"
                } else {
                    "请用微信扫一扫扫描二维码完成支付"
                }
                textSize = 14f
            }, matchWrap())
        } else {
            root.addView(TextView(this).apply {
                text = "二维码获取失败：${errorText.ifEmpty { "请稍后重试" }}"
                textSize = 14f
            }, matchWrap())
        }

        val queryButton = Button(this).apply { text = "我已完成支付，立即查询" }
        queryButton.setOnClickListener { queryOrderStatus() }
        root.addView(queryButton, matchWrap())

        val browserButton = Button(this).apply { text = "在浏览器中打开" }
        browserButton.setOnClickListener {
            val target = payUrl.ifEmpty { qrCode }
            if (target.isEmpty()) {
                Toast.makeText(this, "服务器未返回支付链接，请联系管理员", Toast.LENGTH_LONG).show()
            } else {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, "未找到浏览器，请安装浏览器后重试", Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(browserButton, matchWrap())

        val saveButton = Button(this).apply { text = "保存二维码到相册" }
        saveButton.isEnabled = bitmap != null
        saveButton.setOnClickListener {
            val target = bitmap
            if (target == null) {
                toastSaveResult("二维码未获取成功，无法保存")
            } else {
                saveQrBitmapToGallery(target, orderNo)
            }
        }
        root.addView(saveButton, matchWrap())

        val closeButton = Button(this).apply { text = "关闭" }
        closeButton.setOnClickListener { dialog.dismiss() }
        root.addView(closeButton, matchWrap())

        dialog.setContentView(root)
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.85).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.setOnDismissListener { qrDialog = null }
        qrDialog = dialog
        dialog.show()
    }

    /**
     * 把弹窗里正在展示的二维码 PNG 存进系统相册，解决同一台手机无法扫自己屏幕的问题。
     * API>=29 走分区存储 MediaStore（无需权限）；API<=28 需要 WRITE_EXTERNAL_STORAGE 运行时授权。
     * 全流程只做 Toast 提示，不 dismiss 二维码对话框，也不触碰订单轮询。
     */
    private fun saveQrBitmapToGallery(bitmap: Bitmap, orderNo: String) {
        try {
            if (isFinishing) {
                toastSaveResult("页面已关闭，保存二维码失败")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveQrBitmapScopedStorage(bitmap, orderNo)
            } else if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                pendingSaveBitmap = bitmap
                pendingSaveOrderNo = orderNo
                requestPermissions(
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_SAVE_QR
                )
            } else {
                saveQrBitmapLegacy(bitmap, orderNo)
            }
        } catch (e: Exception) {
            pendingSaveBitmap = null
            pendingSaveOrderNo = ""
            toastSaveResult("保存二维码失败：${e.message ?: "未知错误"}")
        }
    }

    /** 两个 SDK 分支共用的无损 PNG 写入，不用 insertImage（它固定压缩成 JPEG 质量 50）。 */
    private fun writeQrPngToUri(uri: Uri, bitmap: Bitmap) {
        val out = contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法打开相册文件")
        out.use {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                throw IllegalStateException("二维码图片编码失败")
            }
        }
    }

    private fun qrFileName(orderNo: String): String =
        "autoscroll_qr_${orderNo.ifEmpty { System.currentTimeMillis().toString() }}.png"

    /** API>=29：写入 Pictures/autoscroll，IS_PENDING 先置 1、写完置 0。不需要任何运行时权限。 */
    @Suppress("NewApi")
    private fun saveQrBitmapScopedStorage(bitmap: Bitmap, orderNo: String) {
        val name = qrFileName(orderNo)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/autoscroll"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法创建相册条目")
        var published = false
        try {
            writeQrPngToUri(uri, bitmap)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            if (contentResolver.update(uri, values, null, null) <= 0) {
                throw IllegalStateException("无法发布相册条目")
            }
            published = true
        } finally {
            if (!published) {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
            }
        }
        toastSaveResult("二维码已保存到相册，可用微信/支付宝扫一扫→相册选择")
    }

    /**
     * API<=28：已拿到 WRITE_EXTERNAL_STORAGE 后用 MediaStore 的 DATA 列指定
     * Pictures/autoscroll/<name>.png，与 >=29 分支共用无损 PNG 写入；补齐 DATE_* 列并扫描刷新相册。
     * DISPLAY_NAME/DATA/TITLE/MIME_TYPE/DATE_ADDED/DATE_MODIFIED 均为 API 1 起就有的列；
     * RELATIVE_PATH 与 IS_PENDING 是 API 29 才引入的列，此分支不放，避免低版本 insert 失败。
     */
    @Suppress("DEPRECATION")
    private fun saveQrBitmapLegacy(bitmap: Bitmap, orderNo: String) {
        val name = qrFileName(orderNo)
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "autoscroll"
        )
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建相册目录")
        }
        val file = File(dir, name)
        val nowMillis = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.TITLE, name.substringBeforeLast('.'))
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
            put(MediaStore.Images.Media.DATE_ADDED, nowMillis / 1000L)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMillis)
            put(MediaStore.Images.Media.DATE_MODIFIED, nowMillis / 1000L)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法创建相册条目")
        var saved = false
        try {
            writeQrPngToUri(uri, bitmap)
            saved = true
        } finally {
            if (!saved) {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                try {
                    if (file.exists()) file.delete()
                } catch (_: Exception) {
                }
            }
        }
        try {
            MediaScannerConnection.scanFile(
                this,
                arrayOf(file.absolutePath),
                arrayOf("image/png"),
                null
            )
        } catch (_: Exception) {
        }
        toastSaveResult("二维码已保存到相册，可用微信/支付宝扫一扫→相册选择")
    }

    /** 保存结果提示；Toast 本身出错也不允许影响支付流程。 */
    private fun toastSaveResult(message: String) {
        try {
            if (!isFinishing) {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_SAVE_QR) return
        val pending = pendingSaveBitmap
        val orderNo = pendingSaveOrderNo
        pendingSaveBitmap = null
        pendingSaveOrderNo = ""
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (pending != null) {
                saveQrBitmapToGallery(pending, orderNo)
            } else {
                toastSaveResult("二维码已失效，请重新下单后保存")
            }
        } else {
            toastSaveResult("需要存储权限才能保存二维码")
        }
    }

    /** 关闭二维码对话框，支付完成或订单关闭时调用。 */
    private fun dismissQrDialog() {
        qrDialog?.dismiss()
        qrDialog = null
    }

    /** 订单不存在（1005）或已支付/关闭/过期（1006）时停止轮询并提示重新下单。 */
    private fun handleOrderUnavailable(code: Int) {
        if (code != ApiClient.CODE_ORDER_MISSING && code != ApiClient.CODE_NOT_PAID) return
        prefs.pendingOrderNo = ""
        prefs.pendingOrderExpireAt = 0L
        stopOrderPolling()
        dismissQrDialog()
        setPaymentStatus("订单已不可用，请重新选择档位下单")
    }

    /** 查询一次订单状态，由轮询定时器和手动按钮共用。 */
    private fun queryOrderStatus() {
        val orderNo = prefs.pendingOrderNo
        if (orderNo.isEmpty()) return
        ApiClient.orderStatusAsync(deviceId, orderNo, object : ApiCallback<OrderStatusResult> {
            override fun onSuccess(result: OrderStatusResult) {
                lastOrderError = ""
                when (result.status) {
                    "paid" -> {
                        result.license?.let { licenseManager.applyOrderLicense(it) }
                        prefs.pendingOrderNo = ""
                        prefs.pendingOrderExpireAt = 0L
                        stopOrderPolling()
                        dismissQrDialog()
                        setPaymentStatus("支付成功，授权已生效")
                        lastKnownLicensed = licenseManager.isLicensed
                        render()
                        Toast.makeText(this@MainActivity, "支付成功，授权已生效", Toast.LENGTH_LONG).show()
                        syncLicense()
                    }
                    "closed" -> {
                        prefs.pendingOrderNo = ""
                        prefs.pendingOrderExpireAt = 0L
                        stopOrderPolling()
                        dismissQrDialog()
                        setPaymentStatus("订单已关闭，请重新选择档位下单")
                        Toast.makeText(this@MainActivity, "订单已关闭，请重新下单", Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        setPaymentStatus("订单 $orderNo 待支付，请用微信或支付宝扫一扫二维码完成付款")
                    }
                }
            }

            override fun onError(code: Int, message: String) {
                val text = when (code) {
                    ApiClient.CODE_ORDER_MISSING -> "订单不存在，请重新下单"
                    ApiClient.CODE_NOT_PAID -> "订单已支付、关闭或过期，请重新下单"
                    ApiClient.CODE_TOKEN_INVALID -> "登录状态已失效，正在自动重连"
                    else -> "订单查询失败：$message"
                }
                if (text != lastOrderError) {
                    lastOrderError = text
                    setPaymentStatus(text)
                }
                handleOrderUnavailable(code)
                if (code == ApiClient.CODE_TOKEN_INVALID) {
                    licenseManager.refresh(deviceId) { state -> handleLicenseState(state, false) }
                }
            }
        })
    }

    /** 启动、回到界面时执行注册/登录同步。 */
    private fun syncLicense() {
        lastSyncAttemptAt = System.currentTimeMillis()
        lastConnection = "正在连接"
        lastDetail = "正在与服务器同步授权状态..."
        refreshServiceStatus()
        licenseManager.bootstrap(deviceId) { state -> handleLicenseState(state, false) }
    }

    /** 每 30 分钟主动 verify 一次，防止缓存授权长期离线使用。 */
    private fun startPeriodicVerify() {
        val runnable = object : Runnable {
            override fun run() {
                if (!isFinishing) {
                    licenseManager.refresh(deviceId) { state -> handleLicenseState(state, false) }
                }
                handler.postDelayed(this, VERIFY_INTERVAL_MS)
            }
        }
        verifyRunnable = runnable
        handler.postDelayed(runnable, VERIFY_INTERVAL_MS)
    }

    /** 统一处理授权状态回调，只在授权状态变化时重建界面。 */
    private fun handleLicenseState(state: LicenseState, forceRender: Boolean) {
        val licensedBefore = lastKnownLicensed
        lastConnection = state.connection
        lastDetail = state.detail
        if (!state.licensed) {
            // 授权到期或被撤销时立即关闭总开关，并主动停掉无障碍服务中的引擎。
            prefs.masterEnabled = false
            AutoScrollAccessibilityService.stopCallback?.invoke()
        }
        AutoScrollAccessibilityService.onLicenseChanged(state.licensed)
        lastKnownLicensed = state.licensed
        // 撤销标记可能在授权态未翻转时发生变化，也需要重建界面才能显示 / 撤掉专用提示。
        val revokedChanged = prefs.licenseRevoked != lastKnownRevoked
        if (forceRender || state.licensed != licensedBefore || revokedChanged) {
            render()
        } else {
            refreshServiceStatus()
            licenseStatusText?.text = licenseSummary()
        }
    }

    /** 更新支付状态并记住文本，界面重建后仍可恢复显示。 */
    private fun setPaymentStatus(value: String) {
        paymentStatusValue = value
        paymentStatusText?.text = value
    }

    private fun defaultPaymentStatus(): String {
        return if (prefs.pendingOrderNo.isEmpty()) {
            "当前没有待支付订单"
        } else {
            "待查询订单：${prefs.pendingOrderNo}"
        }
    }

    /** 服务状态行：未开通时显示固定引导语，已开通时显示连接摘要。 */
    private fun refreshServiceStatus() {
        serverStatusText?.text = if (ApiClient.isConfigured()) {
            connectionSummary()
        } else {
            SERVICE_NOT_READY_HINT
        }
    }

    private fun connectionSummary(): String {
        val detail = lastDetail.ifEmpty { licenseManager.statusDetail() }
        return "服务状态：$lastConnection；$detail"
    }

    private fun licenseSummary(): String {
        val info = licenseManager.currentInfo() ?: return "当前档位：-；到期时间：-；来源：-"
        return "当前档位：${info.typeLabel}\n到期时间：${info.expireDate}\n授权来源：${licenseManager.sourceLabel()}"
    }

    /** 总开关与全局模式单选。 */
    private fun addGlobalCard() {
        val card = card()
        card.addView(sectionLabel("总开关与模式"))

        val licensed = licenseManager.isLicensed
        val master = Switch(this).apply {
            text = "启用自动滑动"
            isChecked = prefs.masterEnabled && licensed
            isEnabled = licensed
        }
        if (!licensed) {
            card.addView(TextView(this).apply {
                text = "请先兑换激活码，总开关已禁用"
                textSize = 12f
            }, matchWrap())
        }
        master.setOnCheckedChangeListener { _, checked ->
            if (checked && !licenseManager.isLicensed) {
                master.isChecked = false
                Toast.makeText(this, "授权无效，请先兑换激活码", Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }
            prefs.masterEnabled = checked
            AutoScrollAccessibilityService.onLicenseChanged(checked)
            if (checked) ForegroundController.ensureStarted(this)
        }
        card.addView(master, matchWrap())

        card.addView(TextView(this).apply {
            text = "全局默认模式（每个目标 App 可单独覆盖）"
            textSize = 13f
        }, matchWrap())

        val group = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val timed = RadioButton(this).apply {
            id = View.generateViewId()
            text = "定时滑动（按秒数上滑，适合普通短视频）"
            textSize = 13f
        }
        val smart = RadioButton(this).apply {
            id = View.generateViewId()
            text = "智能识别（命中播放结束关键词时上滑）"
            textSize = 13f
        }
        val drama = RadioButton(this).apply {
            id = View.generateViewId()
            text = "短剧广告（推荐：看完广告自动翻下一集）"
            textSize = 13f
        }
        group.addView(timed)
        group.addView(smart)
        group.addView(drama)
        group.check(
            when (prefs.currentMode) {
                AppTargets.MODE_SMART -> smart.id
                AppTargets.MODE_DRAMA -> drama.id
                else -> timed.id
            }
        )
        group.setOnCheckedChangeListener { _, checkedId ->
            prefs.currentMode = when (checkedId) {
                smart.id -> AppTargets.MODE_SMART
                drama.id -> AppTargets.MODE_DRAMA
                else -> AppTargets.MODE_TIMED
            }
            prefs.dramaPhaseLabel = "模式已切换，等待识别"
        }
        card.addView(group, matchWrap())
        card.addView(TextView(this).apply {
            text = "短剧广告模式流程：正片进度条走到最后 → 广告倒计时期间等待 → " +
                "出现「上滑继续看下一集」时自动上滑。正片与广告期间不会滑动。"
            textSize = 12f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 识别关键词编辑区：定时/智能模式一组，短剧广告模式一组。 */
    private fun addKeywordCard() {
        val card = card()
        card.addView(sectionLabel("识别关键词（逗号分隔）"))

        card.addView(TextView(this).apply {
            text = "以下两项供「定时滑动 / 智能识别」模式使用"
            textSize = 12f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "广告关键词：命中时不滑动。单字关键词仅作为辅助线索。"
            textSize = 12f
        }, matchWrap())
        val adInput = EditText(this).apply {
            setText(prefs.adKeywords)
            textSize = 14f
        }
        card.addView(adInput, matchWrap())

        card.addView(TextView(this).apply {
            text = "播放结束关键词：命中时滑动一次。"
            textSize = 12f
        }, matchWrap())
        val endInput = EditText(this).apply {
            setText(prefs.endKeywords)
            textSize = 14f
        }
        card.addView(endInput, matchWrap())

        card.addView(TextView(this).apply {
            text = "智能模式兜底超时（秒，最小 10）"
            textSize = 12f
        }, matchWrap())
        val waitInput = EditText(this).apply {
            setText(prefs.smartMaxWaitSeconds.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        card.addView(waitInput, matchWrap())

        card.addView(sectionLabel("短剧广告模式（推荐）"))
        card.addView(TextView(this).apply {
            text = "按实际界面文字填写。三态流程：倒计时 → 等待 → 出现可上滑提示才滑动。" +
                "若目标 App 文案不同，只改下面三项即可，无需改代码。"
            textSize = 12f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "可上滑关键词（命中即自动上滑，例如「上滑继续看下一集」）"
            textSize = 12f
        }, matchWrap())
        val readyInput = EditText(this).apply {
            setText(prefs.readyKeywords)
            textSize = 14f
        }
        card.addView(readyInput, matchWrap())

        card.addView(TextView(this).apply {
            text = "倒计时 / 广告中关键词（命中时绝不滑动，例如「1秒后进入广告」「7 秒后可继续看下一集」）"
            textSize = 12f
        }, matchWrap())
        val adWaitInput = EditText(this).apply {
            setText(prefs.adWaitKeywords)
            textSize = 14f
        }
        card.addView(adWaitInput, matchWrap())

        card.addView(TextView(this).apply {
            text = "排除词（常驻按钮文字，判定前剔除，例如「免广告」）"
            textSize = 12f
        }, matchWrap())
        val excludeInput = EditText(this).apply {
            setText(prefs.excludeKeywords)
            textSize = 14f
        }
        card.addView(excludeInput, matchWrap())

        card.addView(TextView(this).apply {
            text = "广告等待超时兜底（秒，最小 30；超时未出现可上滑提示才补滑一次）"
            textSize = 12f
        }, matchWrap())
        val adTimeoutInput = EditText(this).apply {
            setText(prefs.adWaitTimeoutSeconds.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        card.addView(adTimeoutInput, matchWrap())

        val progressSwitch = Switch(this).apply {
            text = "检测播放进度条走到最后（作为进入广告等待态的辅助信号）"
            isChecked = prefs.progressDetectEnabled
            textSize = 13f
        }
        card.addView(progressSwitch, matchWrap())

        val saveButton = Button(this).apply { text = "保存全部关键词设置" }
        saveButton.setOnClickListener {
            prefs.adKeywords = adInput.text.toString()
            prefs.endKeywords = endInput.text.toString()
            prefs.readyKeywords = readyInput.text.toString()
            prefs.adWaitKeywords = adWaitInput.text.toString()
            prefs.excludeKeywords = excludeInput.text.toString()
            prefs.smartMaxWaitSeconds =
                (waitInput.text.toString().toIntOrNull() ?: 90).coerceAtLeast(10)
            prefs.adWaitTimeoutSeconds =
                (adTimeoutInput.text.toString().toIntOrNull() ?: 180).coerceAtLeast(30)
            prefs.progressDetectEnabled = progressSwitch.isChecked
            prefs.dramaPhaseLabel = "关键词已更新，等待识别"
            Toast.makeText(this, "已保存，返回短剧界面即可生效", Toast.LENGTH_SHORT).show()
        }
        card.addView(saveButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 预置目标与自定义目标列表。 */
    private fun addTargetsCard() {
        val card = card()
        card.addView(sectionLabel("目标应用配置"))

        val targets = LinkedHashMap<String, TargetApp>()
        for (target in AppTargets.PRESET_TARGETS) {
            targets[target.packageName] = target
        }
        for (packageName in prefs.getCustomPackages().sorted()) {
            targets[packageName] = TargetApp(packageName, packageName, 15, "自定义包名")
        }
        for (target in targets.values) {
            card.addView(buildTargetRow(target), matchWrap())
        }
        renderTarget.addView(card, matchWrap())
    }

    /** 构造单个目标应用配置行。 */
    private fun buildTargetRow(target: TargetApp): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resources.getColor(R.color.card_background, theme))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val config = prefs.getTargetConfig(target.packageName)
        row.addView(TextView(this).apply {
            text = "${target.name}（${target.packageName}）"
            textSize = 14f
        }, matchWrap())
        if (target.note.isNotEmpty()) {
            row.addView(TextView(this).apply {
                text = target.note
                textSize = 11f
            }, matchWrap())
        }

        val enabledSwitch = Switch(this).apply {
            text = "启用该应用"
            isChecked = config.enabled
        }
        val saveButton = Button(this).apply { text = "保存" }

        val horizontal = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        horizontal.addView(
            enabledSwitch,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        horizontal.addView(
            saveButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        row.addView(horizontal, matchWrap())

        row.addView(TextView(this).apply {
            text = "间隔秒数（定时模式生效）"
            textSize = 11f
        }, matchWrap())
        val intervalInput = EditText(this).apply {
            setText(config.intervalSeconds.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "间隔秒数"
        }
        row.addView(intervalInput, matchWrap())

        row.addView(TextView(this).apply {
            text = "模式覆盖"
            textSize = 11f
        }, matchWrap())
        val modes = arrayOf("跟随全局", "定时滑动", "智能识别", "短剧广告")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modes)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spinner = Spinner(this).apply {
            this.adapter = adapter
            setSelection(
                when (config.mode) {
                    AppTargets.MODE_TIMED -> 1
                    AppTargets.MODE_SMART -> 2
                    AppTargets.MODE_DRAMA -> 3
                    else -> 0
                }
            )
        }
        row.addView(spinner, matchWrap())

        saveButton.setOnClickListener {
            val seconds = intervalInput.text.toString().toIntOrNull()
                ?: target.defaultIntervalSeconds
            val mode = when (spinner.selectedItemPosition) {
                1 -> AppTargets.MODE_TIMED
                2 -> AppTargets.MODE_SMART
                3 -> AppTargets.MODE_DRAMA
                else -> AppTargets.MODE_FOLLOW
            }
            prefs.setTargetConfig(
                TargetConfig(target.packageName, enabledSwitch.isChecked, seconds.coerceAtLeast(3), mode)
            )
            Toast.makeText(this, "已保存 ${target.name}", Toast.LENGTH_SHORT).show()
        }

        // 自定义项的名称与包名相同，据此显示删除按钮。
        if (target.name == target.packageName) {
            val deleteButton = Button(this).apply { text = "删除自定义项" }
            deleteButton.setOnClickListener {
                prefs.removeCustomPackage(target.packageName)
                render()
            }
            row.addView(deleteButton, matchWrap())
        }
        return row
    }

    /** 自定义包名添加区。 */
    private fun addCustomPackageCard() {
        val card = card()
        card.addView(sectionLabel("添加自定义包名"))
        card.addView(TextView(this).apply {
            text = "短剧类 App 包名众多，可通过 adb 或应用详情查看包名后在此添加。"
            textSize = 12f
        }, matchWrap())

        val input = EditText(this).apply {
            hint = "例如 com.example.drama"
            setSingleLine(true)
        }
        card.addView(input, matchWrap())

        val addButton = Button(this).apply { text = "添加" }
        addButton.setOnClickListener {
            val packageName = input.text.toString().trim()
            if (!packageName.matches(Regex("[A-Za-z0-9_.]+")) || packageName.length < 4) {
                Toast.makeText(this, "包名格式不正确", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.addCustomPackage(packageName)
            render()
        }
        card.addView(addButton, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 权限跳转与常驻/悬浮控制区。 */
    private fun addPermissionCard() {
        val card = card()
        card.addView(sectionLabel("权限与常驻控制"))
        card.addView(TextView(this).apply {
            text = "首次使用：先点「打开无障碍设置」开启本 App 的无障碍服务；" +
                "必要时再点「开启悬浮窗权限」。开启后回到上方四张卡片点「开启」。"
            textSize = 12f
        }, matchWrap())

        val accessibilityButton = Button(this).apply { text = "打开无障碍设置" }
        accessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        card.addView(accessibilityButton, matchWrap())

        val overlayPermissionButton = Button(this).apply { text = "开启悬浮窗权限" }
        overlayPermissionButton.setOnClickListener {
            // 记录「请求过授权」，从系统设置页返回时 onResume 自动显示面板。
            OverlayController.markPermissionRequested()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
        card.addView(overlayPermissionButton, matchWrap())

        val overlayButton = Button(this).apply {
            text = if (OverlayController.isShowing()) "隐藏悬浮按钮" else "显示悬浮按钮"
        }
        overlayButton.setOnClickListener {
            if (OverlayController.isShowing()) {
                OverlayController.hide(this)
            } else {
                OverlayController.show(this)
            }
            overlayButton.text = if (OverlayController.isShowing()) "隐藏悬浮按钮" else "显示悬浮按钮"
        }
        card.addView(overlayButton, matchWrap())

        val startForegroundButton = Button(this).apply { text = "启动常驻通知" }
        startForegroundButton.setOnClickListener {
            ForegroundController.ensureStarted(this)
        }
        card.addView(startForegroundButton, matchWrap())

        val stopForegroundButton = Button(this).apply { text = "停止常驻通知" }
        stopForegroundButton.setOnClickListener {
            ForegroundController.stop(this)
        }
        card.addView(stopForegroundButton, matchWrap())

        val pauseButton = Button(this).apply {
            text = if (prefs.paused) "继续滑动" else "暂停滑动"
        }
        pauseButton.setOnClickListener {
            prefs.paused = !prefs.paused
            pauseButton.text = if (prefs.paused) "继续滑动" else "暂停滑动"
        }
        card.addView(pauseButton, matchWrap())

        renderTarget.addView(card, matchWrap())
    }

    /**
     * 后台保活与自启动。分两层讲清楚，避免用户以为「开个开关就能一直后台运行」：
     * ① 系统层「允许自启动 / 关联启动 / 关电池优化」只能降低进程被杀概率，App 无法代开；
     * ② 无障碍服务即使进程还在，也可能被 ROM 从系统启用列表里移除（显示为「已开启但无法运行」），
     *    此时由 AccessibilityStateObserver 只读监听并给出一键恢复引导。
     */
    private fun addBackgroundKeepAliveCard() {
        val card = card()
        card.addView(sectionLabel("后台保活与自启动"))
        card.addView(TextView(this).apply {
            text = "小米神隐模式 / 华为应用启动管理 / vivo 自启动管理等厂商规则会单独查杀后台服务，" +
                "只关「电池优化」不够。需要你在系统里手动打开「允许自启动 / 允许关联启动」" +
                "并「关闭电池优化」；App 无法代开任何系统开关。\n" +
                "另外，系统也可能把无障碍服务从启用列表里移除（设置里显示「已开启但无法运行」），" +
                "这层自启动开关救不了。本 App 会只读监听该状态，被关闭时发通知提醒你一键重新开启。"
            textSize = 12f
        }, matchWrap())

        val listed = AccessibilityStateObserver.isEffectivelyEnabled(this)
        card.addView(TextView(this).apply {
            text = if (listed) "系统无障碍授权：已启用"
            else "系统无障碍授权：未启用或已被系统关闭（自动滑动不会运行）"
            textSize = 12f
        }, matchWrap())
        card.addView(TextView(this).apply {
            text = "最近被关闭：${formatStamp(prefs.lastAccessibilityLostAtMillis)} · " +
                "最近开机恢复：${formatStamp(prefs.lastBootRecoveryAtMillis)}"
            textSize = 11f
        }, matchWrap())
        card.addView(TextView(this).apply {
            text = "最近只读检查：${formatStamp(prefs.lastAccessibilityCheckAtMillis)} · " +
                "最近开机广播未动作（App 内开关未开）：${formatStamp(prefs.lastBootSkippedAtMillis)}\n" +
                "「最近只读检查」长时间不更新，说明前台服务 / 进程已被系统回收、监听不在；" +
                "「开机广播未动作」有值说明广播到了，只是 App 内开关没开。"
            textSize = 11f
        }, matchWrap())
        val autoGuardGranted =
            checkCallingOrSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
                PackageManager.PERMISSION_GRANTED
        val autoGuardState = if (!prefs.keepAliveAutoGuard) {
            "未开启"
        } else if (!autoGuardGranted) {
            "已开启但权限未授予"
        } else {
            val ago = if (prefs.lastAutoRestoreAtMillis <= 0L) "尚无写回"
            else "${(System.currentTimeMillis() - prefs.lastAutoRestoreAtMillis) / 1000L} 秒前"
            "已开启且已授权（已自动修复 ${prefs.autoRestoreCount} 次，最近 $ago）"
        }
        card.addView(TextView(this).apply {
            text = "自动守护：$autoGuardState ｜ 最近结果：${prefs.lastAutoRestoreResult}"
            textSize = 11f
        }, matchWrap())

        val keepAliveSwitch = Switch(this).apply {
            text = "开机后恢复后台保活（App 内开关）"
            isChecked = prefs.keepAliveArmed
        }
        keepAliveSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.keepAliveArmed = checked
            if (checked) {
                try {
                    ForegroundController.ensureStarted(this@MainActivity)
                } catch (e: Throwable) {
                }
                Toast.makeText(
                    this@MainActivity,
                    "已开启。这是 App 内开关，系统「允许自启动 / 关联启动」仍需你在 i管家或设置里手动打开",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        card.addView(keepAliveSwitch, matchWrap())

        val autoGuardSwitch = Switch(this).apply {
            text = "无障碍自动守护（可选，需一次性授权 WRITE_SECURE_SETTINGS）"
            isChecked = prefs.keepAliveAutoGuard
        }
        autoGuardSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.keepAliveAutoGuard = checked
            Toast.makeText(
                this@MainActivity,
                if (checked) "已开启自动守护开关；还需一次性 adb / Shizuku 授权才会写回，未授权时仍走原来的手动恢复引导"
                else "已关闭自动守护：恢复为只读监听 + 一键恢复引导",
                Toast.LENGTH_LONG
            ).show()
        }
        card.addView(autoGuardSwitch, matchWrap())

        card.addView(TextView(this).apply {
            text = "「无障碍自动守护」是可选增强：只有「App 内开关打开」+「系统已授予写入安全设置权限」" +
                "同时满足，才会在检测到本 App 无障碍服务被移除时把服务名追加写回系统启用列表" +
                "（只追加，不改任何已有条目）；权限是系统签名级，App 自己申请不到，也不会弹权限框，" +
                "需要你用下面任一种方式一次性授予：\n" +
                "① 电脑 + 数据线（需开启 USB 调试），在电脑命令行执行下面这行（长按可复制）：\n" +
                "② 免电脑：安装 Shizuku（github.com/RikkaApps/Shizuku/releases），用无线调试启动后" +
                "由其代跑同一条 pm grant 命令。\n" +
                "授权一次永久有效，重启与更新 App 不掉，Shizuku 不用常开；不做授权时行为与 1.9.3-code " +
                "完全一致，仍由只读监听发通知引导你手动重新开启。写回有 3 秒最小间隔与连续失败上限，" +
                "成功写回后先给系统重新绑定留窗口，超时仍不恢复就照常弹通知。"
            textSize = 11f
        }, matchWrap())
        card.addView(TextView(this).apply {
            text = "adb shell pm grant com.autoscroll.app android.permission.WRITE_SECURE_SETTINGS"
            textSize = 11f
            setTextIsSelectable(true)
        }, matchWrap())

        val accessibilityButton = Button(this).apply { text = "打开无障碍设置（服务被关闭时点这里）" }
        accessibilityButton.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Throwable) {
                Toast.makeText(this@MainActivity, "未找到无障碍设置页，请到系统设置里手动开启", Toast.LENGTH_LONG).show()
            }
        }
        card.addView(accessibilityButton, matchWrap())

        val button = Button(this).apply { text = "打开自启动 / 电池优化设置" }
        button.setOnClickListener { openBackgroundWhitelistSettings() }
        card.addView(button, matchWrap())

        // 独立入口：厂商「允许高耗电 / 后台高耗电」与 AOSP「忽略电池优化」不是同一项，
        // 不复用 openBackgroundWhitelistSettings()，避免落到错误的候选链。
        val powerButton = Button(this).apply { text = "打开后台耗电 / 允许高耗电设置" }
        powerButton.setOnClickListener { openPowerWhitelistSettings() }
        card.addView(powerButton, matchWrap())

        card.addView(TextView(this).apply {
            text = "各厂商路径：vivo → i管家 → 应用管理 → 权限管理 → 自启动（或「后台高耗电」）；" +
                "小米 → 设置 → 应用设置 → 自启动管理；华为 → 设置 → 应用 → 启动管理；" +
                "OPPO/一加 → 设置 → 权限管理 → 自启动。\n" +
                "厂商「允许高耗电 / 后台高耗电」与 AOSP「忽略电池优化」不是同一项，" +
                "App 只能带你到对应设置页，不能代替你打开任何开关。\n" +
                "安装或更新后请先手动打开一次本 App，系统才会投递开机广播；" +
                "若曾点过「强制停止」，需要再打开一次。"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    private fun formatStamp(ts: Long): String {
        if (ts <= 0L) return "尚无记录"
        return try {
            java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                .format(java.util.Date(ts))
        } catch (e: Throwable) {
            ts.toString()
        }
    }

    /**
     * 只把用户带到系统设置页，绝不代替用户修改任何系统设置、绝不擅自启动组件。
     * 厂商页组件名随 ROM 版本变化，故逐个 resolveActivity 判空；某个页面存在却拒绝
     * 外部启动时由 try/catch(Throwable) 吞掉并继续下一级兜底，最后给中文 Toast。
     */
    private fun openBackgroundWhitelistSettings() {
        val candidates = ArrayList<Intent>()
        for (page in VENDOR_AUTOSTART_PAGES) {
            val component = ComponentName.unflattenFromString(page) ?: continue
            candidates.add(Intent().setComponent(component))
        }
        candidates.add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        candidates.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(packageManager) == null) continue
                startActivity(intent)
                return
            } catch (e: Throwable) {
                // 该 ROM 页面可能存在但对外部启动不可见 / 拒绝启动，继续尝试下一级兜底。
            }
        }
        try {
            Toast.makeText(
                this,
                "未找到自启动 / 电池优化设置页，请到系统「设置 → 应用 → 自动滑动助手」手动允许自启动",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Throwable) {
        }
    }

    /**
     * 「允许高耗电 / 后台高耗电」独立入口：只把用户带到厂商耗电管理页或系统电池页。
     * 绝不代替用户修改任何设置，不申请 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，
     * 也不调用 ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 直接弹框。
     * 厂商页组件名随 ROM 版本变化且未经实机验证，故逐个 resolveActivity 判空；
     * 某个页面存在却拒绝外部启动时由 try/catch(Throwable) 吞掉并继续下一级兜底，
     * 最后给中文 Toast 引导手动路径。
     */
    private fun openPowerWhitelistSettings() {
        val candidates = ArrayList<Intent>()
        for (page in VENDOR_POWER_PAGES) {
            val component = ComponentName.unflattenFromString(page) ?: continue
            candidates.add(Intent().setComponent(component))
        }
        candidates.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        candidates.add(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
        candidates.add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(packageManager) == null) continue
                startActivity(intent)
                return
            } catch (e: Throwable) {
                // 该 ROM 页面可能存在但对外部启动不可见 / 拒绝启动，继续尝试下一级兜底。
            }
        }
        try {
            Toast.makeText(
                this,
                "未找到后台耗电设置页，请到系统设置 → 应用 → 自动滑动助手 → 电池/耗电管理手动允许高耗电",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Throwable) {
        }
    }

    /** 底部调试信息与免责声明。 */
    private fun addFooterCard() {
        val card = card()
        foregroundText = TextView(this).apply {
            text = "当前前台包名：${prefs.foregroundPackage.ifEmpty { "-" }}"
            textSize = 12f
        }
        card.addView(foregroundText, matchWrap())

        accessibilityText = TextView(this).apply {
            text = "无障碍服务状态：${if (isAccessibilityEnabled()) "已开启" else "未开启"}"
            textSize = 12f
        }
        card.addView(accessibilityText, matchWrap())

        phaseText = TextView(this).apply {
            text = "当前识别状态：${prefs.dramaPhaseLabel}"
            textSize = 12f
        }
        card.addView(phaseText, matchWrap())

        scrollReasonText = TextView(this).apply {
            text = "最近一次滑动：${prefs.lastScrollReason}"
            textSize = 12f
        }
        card.addView(scrollReasonText, matchWrap())

        diagModeText = TextView(this).apply { textSize = 12f }
        card.addView(diagModeText, matchWrap())
        diagEventText = TextView(this).apply { textSize = 12f }
        card.addView(diagEventText, matchWrap())
        diagSampleText = TextView(this).apply { textSize = 12f }
        card.addView(diagSampleText, matchWrap())

        card.addView(TextView(this).apply {
            text = "停在目标 App 界面时，可对照下方诊断判断为何没滑动；「当前生效」在上方四个卡片里显示。"
            textSize = 11f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "版本 1.9.5-code（激活码版 · 支付宝购买会员 · 会员服务商品页与支付确认页 · 方向自适应 ROI · 截屏图像识别 · 实时诊断 · 手势四态诊断 · 可选无障碍自动守护 · 允许高耗电设置入口 · 定时兜底 · 后台保活引导）"
            textSize = 11f
        }, matchWrap())

        card.addView(TextView(this).apply {
            text = "使用风险由用户自行承担，请遵守各平台用户协议。"
            textSize = 11f
        }, matchWrap())
        renderTarget.addView(card, matchWrap())
    }

    /** 每秒刷新前台包名与无障碍开关状态，便于用户排查。 */
    private fun startRefresh() {
        val runnable = object : Runnable {
            override fun run() {
                foregroundText?.text =
                    "当前前台包名：${prefs.foregroundPackage.ifEmpty { "-" }}"
                accessibilityText?.text =
                    "无障碍服务状态：${if (isAccessibilityEnabled()) "已开启" else "未开启"}"
                phaseText?.text = "当前识别状态：${prefs.dramaPhaseLabel}"
                scrollReasonText?.text = "最近一次滑动：${prefs.lastScrollReason}"
                // ①–⑥ 行诊断两个分支共用：正式版也要能看到第 ⑥ 行图像识别排障信息。
                val ago = if (prefs.lastEventAtMillis == 0L) "尚无"
                else "${(System.currentTimeMillis() - prefs.lastEventAtMillis) / 1000L} 秒前"
                diagModeText?.text = "当前模式：${prefs.currentMode} ｜ 总开关：${if (prefs.masterEnabled) "开" else "关"} ｜ 前台：${prefs.foregroundPackage.ifEmpty { "-" }}"
                diagEventText?.text = "最近无障碍事件：$ago ｜ 抓到文本 ${prefs.lastEventTextCount} 条 ｜ 应用窗口 ${prefs.lastEventWindowCount} 个 ｜ 来自 ${prefs.lastEventPackage.ifEmpty { "-" }}"
                diagSampleText?.text = "文本样本：${prefs.lastEventSample.ifEmpty { "（空：目标 App 未暴露文字）" }}"
                val connected = isAccessibilityEnabled()
                val fg = prefs.foregroundPackage.ifEmpty { "-" }
                livePackageText?.text = "① 前台：$fg ｜ 无障碍：${if (connected) "已连接" else "未连接（去开服务）"}"
                liveLowerText?.text = "② 读到文字 ${prefs.lastEventTextCount} 条 ｜ 下半区 ${prefs.lastLowerTextCount} 条 ｜ 窗口 ${prefs.lastEventWindowCount} 个"
                liveJudgeText?.text = "③ 本次判定：${prefs.lastJudgeText}"
                // 手势执行层四态：dispatchGesture 的 true 只是「排队成功」，必须与
                // GestureResultCallback 的「已完成 / 被取消」区分，否则屏幕没动却显示成功。
                val gAgo = if (prefs.lastGestureAtMillis == 0L) "尚无"
                else "${(System.currentTimeMillis() - prefs.lastGestureAtMillis) / 1000L} 秒前"
                val gState = when (prefs.lastGestureState) {
                    "已完成" -> "已完成（系统确认）"
                    "被取消" -> "被取消（系统未执行，不算滑动成功）"
                    "已派发" -> "已派发（等待系统回调）"
                    "派发被拒" -> "派发被拒"
                    else -> "尚未派发"
                }
                liveGestureText?.text = "④ 最近一次滑动：${prefs.lastScrollReason} ｜ " +
                    "手势：$gState（$gAgo）｜ 完成 ${prefs.gestureCompletedCount} / 取消 ${prefs.gestureCancelledCount} ｜ " +
                    "轨迹 ${prefs.lastGesturePath} ｜ 派发返回值：${if (prefs.lastGestureOk) "true（仅代表排队）" else "false"}" +
                    "（此项含点击/局部滑动，仅供参考；四态·计数·轨迹只针对上滑）"
                liveSwitchText?.text = "⑤ 总开关：${if (prefs.masterEnabled) "开" else "关"} ｜ 暂停：${if (prefs.paused) "是（去权限卡点继续滑动）" else "否"} ｜ 生效：${prefs.lastActiveProfile.ifEmpty { "-" }}"
                val vAgo = if (prefs.lastVisualAtMillis == 0L) "尚未"
                else "${(System.currentTimeMillis() - prefs.lastVisualAtMillis) / 1000L} 秒前"
                val vScale = prefs.lastVisualScale
                val scaleText = if (vScale < 0f) "-" else String.format("%.2f", vScale)
                // ⑥ 行显示当前生效的 (App, 方向) 阈值，不再显示全局兼容默认值避免误报。
                val metrics = resources.displayMetrics
                val effOrientation = Prefs.orientationOfScreen(metrics.widthPixels, metrics.heightPixels)
                val effKey = prefs.activeDramaThresholdKey()
                val effThreshold = prefs.getProfileThreshold(effKey, effOrientation)
                val effApp = AppProfiles.byKey(effKey)?.name ?: "-"
                val effOrientName = Prefs.orientationLabel(effOrientation)
                liveVisualText?.text = "⑥ 图像识别：$vAgo ｜ 相似度 " +
                    "${prefs.lastVisualScorePermille / 10f}%（阈值 ${effThreshold / 10f}% · $effApp/$effOrientName）｜ " +
                    "${if (prefs.lastVisualHit) "命中 ✓" else "未命中"} ｜ " +
                    "尺度 $scaleText ｜ 第 ${prefs.visualScanCount} 次 ｜ ${prefs.lastVisualStatus} ｜ " +
                    "方向 ${prefs.lastVisualOrientation.ifEmpty { "-" }} ｜ " +
                    "ROI ${prefs.lastVisualRoi.ifEmpty { "-" }} ｜ " +
                    "模板集 ${prefs.lastVisualTemplateSet.ifEmpty { "-" }} ｜ " +
                    "门控 ${prefs.lastVisualGatePassed}/${prefs.lastVisualGateTotal}"
                handler.postDelayed(this, REFRESH_INTERVAL_MS)
            }
        }
        refreshRunnable = runnable
        handler.postDelayed(runnable, REFRESH_INTERVAL_MS)
    }

    /** 检测本应用的无障碍服务是否真正连接，优先用服务自身的活跃标记。 */
    private fun isAccessibilityEnabled(): Boolean {
        // 部分 ROM（vivo 等）不写 ENABLED_ACCESSIBILITY_SERVICES，或写成短 component
        // 格式，纯读系统设置会误报「未开启」；服务 onCreate / onServiceConnected
        // 置位是最可靠的判据，自检手势能派发成功也证明服务确实连着。
        if (AutoScrollAccessibilityService.isServiceConnected()) return true
        return try {
            val enabled = Settings.Secure.getInt(
                contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            )
            if (enabled == 0) return false
            val services = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val cls = AutoScrollAccessibilityService::class.java
            val full = "$packageName/${cls.name}"
            val short = "$packageName/.${cls.simpleName}"
            services.split(':').any {
                it.equals(full, ignoreCase = true) || it.equals(short, ignoreCase = true)
            }
        } catch (e: Settings.SettingNotFoundException) {
            false
        }
    }

    /** Android 13 及以上申请通知权限，否则常驻通知不会显示。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATION
            )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun matchWrap(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(8) }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(resources.getColor(R.color.card_background, theme))
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTextColor(resources.getColor(R.color.primary, theme))
    }

    companion object {
        /** 支付确认页确认后回传给本 Activity 的档位码（W / M / Y）。 */
        const val EXTRA_PAYMENT_PLAN = "com.autoscroll.app.payment.plan"
        private const val REFRESH_INTERVAL_MS = 1000L
        private const val REQUEST_NOTIFICATION = 1001
        private const val REQUEST_SAVE_QR = 1002
        private const val VERIFY_INTERVAL_MS = 30L * 60L * 1000L
        private const val RESUME_SYNC_INTERVAL_MS = 60L * 1000L
        /** 横屏阈值下限（千分制）：负样本最高 0.6647，低于 665‰ 会误触。 */
        private const val MIN_LANDSCAPE_THRESHOLD_PERMILLE = 665
        private const val POLL_INTERVAL_MS = 3000L
        private const val POLL_MAX_MS = 5L * 60L * 1000L

        /** 常见国产 ROM 的自启动管理页（pkg/cls）；仅用于跳转引导，不做任何自动设置。 */
        private val VENDOR_AUTOSTART_PAGES = arrayOf(
            "com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oppo.safe/com.oppo.safe.permission.startup.StartupAppListActivity"
        )
        /**
         * 常见国产 ROM 的「后台耗电 / 允许高耗电 / 耗电管理」页（pkg/cls）**候选**。
         * 组件名随 ROM 版本变化，且**未经实机验证**：仅用于跳转引导，
         * 由 openPowerWhitelistSettings() 逐个 resolveActivity 判空 + try/catch 兜底，
         * 找不到就落到系统电池页 / 本 App 详情页，不做任何自动设置。
         */
        private val VENDOR_POWER_PAGES = arrayOf(
            "com.miui.powerkeeper/com.miui.powerkeeper.ui.PowerHideModeActivity",
            "com.miui.powerkeeper/com.miui.powerkeeper.ui.PowerConsumeRankActivity",
            "com.huawei.systemmanager/com.huawei.systemmanager.power.ui.HighPowerAppActivity",
            "com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgPowerManagerActivity",
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.PowerAppListActivity",
            "com.oppo.safe/com.oppo.safe.permission.startup.PowerAppListActivity"
        )
        private const val SERVICE_NOT_READY_HINT =
            "授权服务暂不可用：请检查网络后重试，或先用激活码兑换；若持续失败请联系代理商。"
    }
}
