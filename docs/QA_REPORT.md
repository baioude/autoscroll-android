# QA 独立验证报告（第 1 轮）

- 项目：短视频 / 短剧自动滑动切换工具（核心可用版）
- 审查人：严过关（QA 工程师）
- 审查日期：2026-12-01
- 审查方式：静态代码审查 + Python 可执行验证 + 联网事实核查
- 环境限制：本机无 Java / Android SDK / Gradle，**未编译、未真机运行**，所有结论均来自静态与可执行脚本验证，不声称编译通过

## 摘要

- 验证项总数：5 大类、共 18 个检查点
- 通过：14；发现问题：9（其中 P0=1，P1=2，P2=6）
- 智能路由判定：**ROUTE: Engineer**（发现源码/配置 Bug，需工程师修复）

---

## 一、授权码算法两端一致性（优先级最高）

### 1.1 签名算法逐字符比对——通过

Python 端（`tools/generate_license.py` 第 40-48 行）：
```
message = "autoscroll-v1|<类型>|<到期日>"
signature = hmac.new(SALT.encode("utf-8"), message.encode("utf-8"), sha256).hexdigest()[:6].upper()
```

Kotlin 端（`LicenseManager.kt` 第 132-145 行）：
```
message = "$MAGIC|$type|$expireDate"
key = SecretKeySpec(SALT.toByteArray(UTF_8), "HmacSHA256")
digest = mac.doFinal(message.toByteArray(UTF_8))
逐字节 value = byte and 0xFF；不足 16 补 '0'；toString(16).uppercase(Locale.US)
最后 take(6)
```

两端 key、message 拼接顺序、`HmacSHA256`、UTF-8 编码、hex 大写、前 6 位截取完全一致；Kotlin 的 `and 0xFF` 正确处理了 Java 有符号 byte，补 0 逻辑与 Python `hexdigest()` 等价。

### 1.2 实际运行证据——通过

运行 `python tools/generate_license.py`（Python 3.13.14）生成三种码：

| 档位 | 起始日 | 到期日 | 授权码 |
| --- | --- | --- | --- |
| W | 20260101 | 2026-01-08 | AS-W-20260108-9B9D18 |
| M | 20260101 | 2026-01-31 | AS-M-20260131-028875 |
| Y | 20260101 | 2027-01-01 | AS-Y-20270101-4023B7 |
| W | 今天 | 2026-12-08 | AS-W-20261208-975B47 |

用 Python 逐字节重现 Kotlin 算法交叉验证 6 组（含带前导 0 的 `028875`、极端日期 `20991231`），全部 `match=True`、`ALL_MATCH=True`。

### 1.3 解析与过期判断逻辑——通过

`LicenseManager.kt` 第 85-100 行 `parse()`：
- `split("-")` 后要求 `parts.size == 4` 且 `parts[0] == "AS"`，索引 1=类型、2=到期日、3=签名，正确
- `DAYS[type]` 白名单校验 W/M/Y（第 90 行），非法类型返回 null
- 到期日严格 8 位数字（第 94 行），签名严格 6 位 `[0-9A-F]`（第 95 行）
- 先校验签名（第 96 行）再解析日期（第 98 行），顺序合理
- `parseExpireDate()`（第 103-121 行）用 `SimpleDateFormat("yyyyMMdd")` + `isLenient=false` 严格校验日期，取当天 23:59:59.999 为到期时刻
- `activate()`（第 66-76 行）先 `trim().uppercase(Locale.US)`，再判过期（`expireMillis < now`），校验顺序与注释一致
- `isLicensed`（第 56-60 行）用 `expireMillis >= now`，到期当天仍算有效，语义正确

### 1.4 边界输入——通过

| 输入 | Python 工具实际行为 | 与 Kotlin 预期是否一致 |
| --- | --- | --- |
| 非法类型 `X` | argparse 拒绝：`invalid choice: 'X'` | 一致（Kotlin 第 90 行 DAYS 白名单拒绝） |
| 非法日期 `20261301` | strptime 拒绝并提示格式 | 一致（Kotlin isLenient=false 拒绝） |
| 不存在的 `20260230` | strptime 拒绝 | 一致（Kotlin 严格校验拒绝） |
| 过期码 `AS-W-20200108-67B496` | 工具仍生成（工具只负责生成，不校验有效期） | 一致（Kotlin activate 第 70 行判过期拒绝激活） |

说明：Python 工具本身不含校验函数，任务中"Python 工具与 Kotlin 校验行为一致"仅就生成侧格式与 Kotdin 解析侧的契约一致性而言；已逐项确认契约吻合。

**结论：授权码算法与校验逻辑两端完全一致，无 Bug。**

---

## 二、资源引用与组件声明完整性

### 2.1 Manifest 组件 vs Kotlin 源码——通过

`AndroidManifest.xml`：
- 第 19 行 `.MainActivity` → `MainActivity.kt` 第 33 行 `class MainActivity : Activity()`，包名 `com.autoscroll.app` 一致
- 第 28 行 `.AutoScrollAccessibilityService` → `AutoScrollAccessibilityService.kt` 第 21 行，一致
- 第 40 行 `.ForegroundController` → `ForegroundController.kt` 第 17 行，一致
- namespace（`app/build.gradle` 第 7 行）= applicationId（第 11 行）= Kotlin package = `com.autoscroll.app`，四处一致

### 2.2 资源引用逐项核对——通过

| Manifest/代码引用 | 定义位置 | 结果 |
| --- | --- | --- |
| `@string/app_name`（Manifest 14） | strings.xml 第 3 行 | 有 |
| `@style/AppTheme`（Manifest 16） | styles.xml 第 4 行，parent 为 `@android:style/Theme.Material.Light.NoActionBar` | 有 |
| `@drawable/ic_launcher`（Manifest 13） | drawable/ic_launcher.xml | 有 |
| `@xml/accessibility_service_config`（Manifest 36） | res/xml/accessibility_service_config.xml | 有 |
| `@string/accessibility_description`（config 第 8 行） | strings.xml 第 4 行 | 有 |
| `@color/primary/accent/window_background/text_primary`（styles.xml 5-8） | colors.xml 3-6 行 | 有 |
| `R.color.card_background/text_primary/primary`（MainActivity 106/282/554） | colors.xml 第 4/7 行 | 有 |
| `R.drawable.ic_stat_notify`（ForegroundController 85/90/91） | drawable/ic_stat_notify.xml | 有 |

`accessibility_service_config.xml` 第 10 行 `settingsActivity="com.autoscroll.app.MainActivity"` 与真实包名类名一致；`canPerformGestures="true"`、`canRetrieveWindowContent="true"` 已声明，满足手势派发前提。

### 2.3 androidx 禁用检查——通过

grep 全部 8 个 .kt 文件与所有 gradle 脚本，无任何 `androidx.*` 引用；`gradle.properties` 第 3 行 `android.useAndroidX=false`；仅依赖 `kotlin-stdlib-jdk8:1.9.10`（app/build.gradle 第 36 行）。技术约定符合。

---

## 三、Kotlin 源码静态审查

### 3.1 导入与语法——总体通过

8 个 .kt 文件 import 齐全，未见明显语法错误或未定义符号。`MainActivity` 继承 `android.app.Activity`（第 33 行），使用传统 View 代码构建 UI，主题为平台自带 NoActionBar，符合约定。`View.generateViewId()`（第 192/196 行）需 API 17+，minSdk 24 满足。`resources.getColor(id, theme)`（第 106/282/547/554 行）需 API 23+，minSdk 24 满足。

### 3.2 AutoScrollAccessibilityService——发现 1 个 P1

- 手势构造正确：`Path.moveTo(0.75H) → lineTo(0.25H)` + `StrokeDescription(path, 0, 300)` + `GestureDescription.Builder().addStroke().build()`（第 103-108 行），`dispatchGesture(gesture, callback, handler)`（第 110-118 行）用法正确。`canPerformGestures`（第 98 行）为 API 24 引入，与 minSdk 24 匹配，无需额外版本判断。
- 锁屏广播注册/注销成对：`onCreate` 第 45 行 `registerReceiver`，`onDestroy` 第 82-89 行 `unregisterReceiver` 并捕获 `IllegalArgumentException`，正确。
- `onServiceConnected`（第 51-62 行）正确补充 eventTypes / flags。
- **P1：服务中断恢复后引擎不重启。** `onInterrupt()`（第 76-78 行）调用 `engine.stop()`，但 `onServiceConnected()`（第 51-62 行）只设置 `serviceInfo`，**没有调用 `engine.start()`**；引擎仅在 `onCreate()` 第 48 行启动一次。一旦系统中断无障碍服务随后恢复（系统会再次回调 onServiceConnected），`running` 保持 false，自动滑动永久失效，用户只能手动关闭再打开无障碍服务才能恢复。

### 3.3 ScrollEngine——发现 1 个 P2（另见第四节）

- 定时/智能模式切换：`resolveMode()`（第 130-138 行）支持单目标覆盖全局，`MODE_FOLLOW` 回落到 `prefs.currentMode`，正确。
- 1.5 秒冷却：`canScroll()`（第 125-127 行）统一拦截；`doScroll()`（第 118-122 行）同步刷新 `lastScrollAt` 与 `lastAutoScrollAt`。所有调用点（`evaluateTicker` 与 `onAccessibilityEvent`）都运行在 `Looper.getMainLooper()`（主线程），不存在多线程竞态。
- 广告态 4 秒有效期：`updateAdState`（第 141-148 行）刷新时间戳，`isAdActive()`（第 151-153 行）以 `AD_FRESH_MS=4000` 为窗口，能自动过期，不会长期卡死。
- 90 秒兜底：`Prefs.smartMaxWaitSeconds` 默认 90（Prefs.kt 第 46 行），`evaluateTicker` 第 111-112 行按 `maxWait` 触发；`MIN_SMART_WAIT_SECONDS=10` 下限（第 209 行）与 UI 提示一致。
- 内存泄漏：`handler` 绑定主线程 Looper，`ticker` 持有 this，但 `stop()` 第 51 行 `removeCallbacks(ticker)`，且 `onInterrupt`/`onDestroy` 均调用 `stop()`，无泄漏风险。
- 默认目标配置 `enabled=false`（Prefs.kt 第 66 行）是刻意设计（需用户逐项启用并在 UI 保存），BUILD_GUIDE 第 73 行有对应指引，不算 Bug。

### 3.4 ForegroundController——发现 1 个 P2

- 通知渠道 `createChannelIfNeeded()`（第 46-60 行）兼容 Android 8.0 前后，正确。
- `PendingIntent` flags 使用 `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`（第 64 行），已适配 Android 12+。
- `ensureStarted()`（第 107-114 行）对 O+ 用 `startForegroundService`，正确。
- Android 13 通知运行时权限在 `MainActivity.requestNotificationPermissionIfNeeded()`（第 526-536 行）申请，Manifest 第 9 行已声明 `POST_NOTIFICATIONS`。
- **P2：未声明 foregroundServiceType。** Manifest 第 39-41 行的 `<service>` 无 `android:foregroundServiceType`。当前 targetSdk 33 尚不强制，但在 Android 14（API 34）+ 设备上，无 type 的前台服务存在被系统拒绝（`MissingForegroundServiceTypeException`）或受限的兼容风险，可能导致常驻通知失效。

### 3.5 OverlayController——通过

- `SYSTEM_ALERT_WINDOW` 用 `Settings.canDrawOverlays()` 判断（第 38 行），未授权跳系统设置页并加 `FLAG_ACTIVITY_NEW_TASK`（第 39-45 行），正确。
- 窗口类型：`SDK_INT >= O(26)` 用 `TYPE_APPLICATION_OVERLAY`，否则 `TYPE_PHONE`（第 139-144 行）。Android 10+ 必然走 `TYPE_APPLICATION_OVERLAY`，不会因 `TYPE_PHONE` 在 Android 10 被禁而崩溃。
- `addView`/`updateViewLayout`/`removeView` 均有异常捕获（第 76-101、113-117 行）。仅为 P2 体验问题：悬浮按钮文字只在点击/显示时 `updateButtonText()`（第 129-133 行），通过通知栏暂停后按钮文字不同步。

---

## 四、功能性逻辑审查

### 4.1 广告关键词单字「秒」——通过（无误判）

用 Python 模拟 `containsAdSignal`（ScrollEngine 第 173-178 行）：默认广告词（AppTargets 第 42 行）中 strong=`[广告,推广,剩余,跳过广告,跳过,赞助,立即购买]`，weak 仅 `[秒]`。由于 `weak.count >= 2` 才生效，而默认只有 1 个单字，故「秒」实际上永不单独触发广告态。实测：`00:05 播放进度`、`视频还剩 5秒`、`12秒后开始` 均判为非广告；`广告剩余15秒`、`跳过广告`、`赞助商` 判为广告。结论：播放进度条不会被误判为广告，权重设计安全（附带 P2：注释宣称单字为辅助线索，但默认配置下形同虚设，属表述与实效不一致，不影响功能）。

### 4.2 「下一集」常驻导致连续狂滑——P2

`DEFAULT_END_KEYWORDS`（AppTargets 第 45 行）包含「下一集」「继续观看」；`isEndState()`（ScrollEngine 第 156-160 行）只要命中任一关键词即判为结束。若目标 App 界面常驻「下一集」文字（如选集面板展开），智能模式下每 `MIN_SMART_DWELL_MS=4000`（第 207 行）就会滑一次，形成连续狂滑。虽有 4 秒最短停留 + 1.5 秒冷却防呆，但不足以杜绝。建议增加"同一结束信号需消失后才可再次触发"的边沿判定。

### 4.3 核心场景一：红果短剧广告后滑下一集——P1（源头包名错误）

`AppTargets.PRESET_TARGETS` 第 53 行将"红果短剧"的包名写为 `com.dragon.read`。联网核查（小米应用商店、脚本之家、当快软件园等多源一致）：
- `com.dragon.read` = **番茄免费小说 / 红果免费小说**（北京臻鼎科技有限公司），主打小说阅读；
- 真正的**红果免费短剧**包名是 `com.phoenix.read`（北京笔墨留香科技有限公司，抖音集团旗下）。

引擎以 `event.packageName`（AutoScrollAccessibilityService 第 67-70 行）与 `getTargetConfig(packageName)` 的 key 精确匹配。用户勾选启用"红果短剧"后，实际前台包名 `com.phoenix.read` 无法匹配预置的 `com.dragon.read`，`config.enabled` 取到默认 false → **引擎永不滑动**。虽然 UI 有"当前前台包名"调试信息、代码有 note 提示可加自定义包名，但预置值错误直接让核心场景开箱失效，多数用户不会察觉需要手动加包。

### 4.4 核心场景二：抖音播放完自动切换——通过（需用户启用）

抖音包名 `com.ss.android.ugc.aweme`（第 52 行）正确；定时模式默认 15 秒（第 52 行 `defaultIntervalSeconds=15`），`evaluateTicker` 第 106-109 行按间隔滑动，路径可走通。前提：用户在 UI 勾选启用该目标并保存（设计如此）。

### 4.5 自定义包名功能——通过（非摆设）

`MainActivity.addCustomPackageCard()`（第 377-403 行）→ 正则校验 → `Prefs.addCustomPackage()`（第 88-92 行）写入 → `getCustomPackages()`（第 83-85 行）→ `addTargetsCard()`（第 269-271 行）合并进配置列表 → 用户启用保存后写入 `target_enabled_<包名>` → 引擎 `getTargetConfig()`（Prefs 第 63-71 行）读取匹配。全链路闭环，功能真实可用（需两步：添加 + 启用保存，BUILD_GUIDE 第 74 行有说明）。

---

## 五、文档真实性审查

### 5.1 IOS_FEASIBILITY.md——通过

如实声明非越狱 iOS 无法跨 App 自动滑动（第 5 行结论先行），逐条分析沙盒/无障碍 API/快捷指令/辅助触控/企业签名的局限（第 9-42 行），明确"不提供越狱方案"（第 42 行），替代方案与对外表述建议克制、无虚假承诺（第 44-60 行）。无虚假方案。

### 5.2 BUILD_GUIDE.md——基本通过，1 处需连带修

- 步骤自洽，APK 产物路径 `app/build/outputs/apk/debug/app-debug.apk`（第 47 行）与 Gradle 标准输出路径、CI 上传路径（workflow 第 35 行）一致，正确。
- 关于 wrapper.jar：仓库确实不携带 `gradle/wrapper/gradle-wrapper.jar`（已核验文件系统），而 `gradlew`/`gradlew.bat` 是自定义脚本，首运行会自动从 `https://raw.githubusercontent.com/gradle/gradle/v8.2.0/gradle/wrapper/gradle-wrapper.jar` 下载（gradlew 第 3-21 行、gradlew.bat 第 2-16 行），故第 30 行"脚本会自动下载缺失的 jar"表述**准确**。
- 需连带修：第七节把 GitHub Actions 云构建作为无 Android Studio 用户的主要方案，但该 workflow 因 P0 必然失败，修复 CI 后文档才成立。

### 5.3 .github/workflows/build-apk.yml——P0（致命）

- YAML 语法、checkout@v4、setup-java@v4（temurin 17）、upload-artifact@v4、`if-no-files-found: error` 均合理。
- **P0：第 24 行 `uses: gradle/actions/setup-wrapper@v3` 是一个不存在的 action。** 联网核查 Gradle 官方 `gradle/actions` 仓库：只有 `setup-gradle`、`dependency-submission`、`wrapper-validation` 三个 action，**没有 `setup-wrapper`**（见 gradle/actions v3.3.0 release 与 Marketplace）。GitHub Actions 解析不到该 action，工作流会在"生成 Gradle Wrapper"步骤直接失败，后续构建与上传都不会执行。README 第 36 行、BUILD_GUIDE 第七节推荐的"无 Android Studio 云构建"路径完全不可用。
- 讽刺的是，本项目自带的自定义 `gradlew` 已自动下载 wrapper.jar（见 5.2），该步骤本就是多余。
- 附带 P2：未显式安装/配置 Android SDK（ubuntu-latest 预装 SDK，但 platform 34 不一定齐全），建议加 `android-actions/setup-android@v3`。

### 5.4 README.md——通过

收费档位周 0.5 / 月 1.5 / 年 10 元明确列出（第 24-31 行，与 generate_license.py 第 27-31 行 PLANS 一致）；第 32 行明确"离线授权、不含真实支付、无法防逆向"；免责声明（第 78-83 行）覆盖用户自担、遵守平台协议、不刷量作弊、第三方变更免责，到位。

---

## 六、问题清单与修复建议

| 编号 | 级别 | 文件:行号 | 问题描述 | 修复建议 |
| --- | --- | --- | --- | --- |
| Q1 | **P0** | `.github/workflows/build-apk.yml:24` | 引用不存在的 `gradle/actions/setup-wrapper@v3`，云构建必然失败 | 删除该步骤（自定义 gradlew 已自动下载 jar），或改为 `gradle/actions/setup-gradle@v3` |
| Q2 | **P1** | `AppTargets.kt:53` | "红果短剧"包名写成 `com.dragon.read`（实为番茄/红果小说），真短剧包名为 `com.phoenix.read`，核心场景开箱失效 | 改为 `com.phoenix.read`；可把 `com.dragon.read` 另列为"番茄小说/红果小说" |
| Q3 | **P1** | `AutoScrollAccessibilityService.kt:76-78`、`51-62` | `onInterrupt()->engine.stop()` 后，`onServiceConnected()` 未 `engine.start()`，服务中断恢复后自动滑动永久停止 | 在 `onServiceConnected()` 末尾调用 `engine.start()`（start 内部有 `if (running) return` 幂等保护） |
| Q4 | P2 | `ScrollEngine.kt:86-90,207`、`AppTargets.kt:45` | 默认结束词含常驻「下一集」，智能模式可能每 4 秒狂滑 | 增加边沿判定：同一结束文本需先消失再出现才触发；或精简默认结束词为瞬时信号 |
| Q5 | P2 | `AndroidManifest.xml:39-41`、`ForegroundController.kt:40-42` | 前台服务未声明 `foregroundServiceType`，Android 14+ 有兼容风险 | 声明合适 type 并适配 Android 14 FGS 限制 |
| Q6 | P2 | `ScrollEngine.kt:173-178`、`AppTargets.kt:42` | 单字「秒」默认仅 1 个 weak，权重逻辑使其永不生效，与注释宣称不符（不影响功能） | 补充至少 1 个单字辅助词，或修正注释说明 |
| Q7 | P2 | `.github/workflows/build-apk.yml`（整体） | 未显式配置 Android SDK，platform 34 可能缺失 | 加 `android-actions/setup-android@v3` 并接受 SDK 许可 |
| Q8 | P2 | `OverlayController.kt:129-133` | 通知栏暂停后悬浮按钮文字不同步 | 统一暂停状态刷新入口，或在 onResume/定时刷新中同步按钮文字 |
| Q9 | P2 | `res/drawable/ic_launcher.xml` | 用 vector drawable 作 launcher icon，在 API 24/25 部分桌面可能显示异常 | 提供 mipmap PNG 图标（非致命，可后续优化） |

## 七、路由判定与后续

- **ROUTE: Engineer**
- Q1 会直接阻断 GitHub Actions 构建（用户下载 APK 的主路径之一）；Q2、Q3 直接导致核心场景不可用或悄然失效。三者均为源码/配置问题，QA 不自行修改，交回工程师修复。
- Q4-Q9 为体验与健壮性改进，建议同批处理。
- 第 2 轮回归：待工程师修复 Q1/Q2/Q3 后，QA 将复核对应文件行、重跑授权码验证并确认无回归。

---
---

# 第 2 轮回归验证报告

- 验证日期：2026-12-01
- 方式：静态审查 + Python 可执行验证 + 联网核实 action 真实性
- 环境：无 Java / Android SDK / Gradle，未编译、未真机运行

## 一、逐项修复核实（不轻信工程师自查，独立复核）

### 修复1（Q1 P0 + Q7 P2）：`.github/workflows/build-apk.yml` —— 已修复，通过

- before（第1轮）：第 22-26 行为 `uses: gradle/actions/setup-wrapper@v3`（不存在的 action），必然失败；且未配置 Android SDK。
- after（本轮读取全文件）：
  - `setup-wrapper` 全文件零命中（grep 确认），已彻底删除
  - 第 22-23 行新增 `uses: android-actions/setup-android@v3`
  - 第 25-26 行新增 `run: yes | sdkmanager "platforms;android-34" "build-tools;34.0.0"`
  - checkout@v4（第14行）、setup-java@v4 temurin 17（第16-20行）、assembleDebug（第29行）、upload-artifact@v4（第32行）保持原样
  - upload-artifact path 仍为 `app/build/outputs/apk/debug/app-debug.apk`（第35行），与 APK 实际产物路径一致
- **联网核实新 action 真实性**（吸取第1轮教训）：`android-actions/setup-android` 仓库真实存在，`v3` 标签确实存在（2024-11-09 发布，指向 v3.2.2），README 明确其用于配置 Android SDK 并自动接受许可。此次 action 有效，不再是虚构引用。
- YAML 语法结构有效，steps 顺序合理（checkout → JDK → SDK → 装 platform34 → 构建 → 上传）。
- 结论：Q1（P0）与 Q7（P2）均已解决。`sdkmanager` 安装 platform 34 与 build-tools 34.0.0，与 compileSdk 34 匹配。

### 修复2（Q2 P1）：`AppTargets.kt` —— 已修复，通过

- before：第 53 行 `TargetApp("红果短剧", "com.dragon.read", 20, ...)`。
- after：
  - 第 53 行改为 `TargetApp("红果免费短剧", "com.phoenix.read", 20, "中国版包名；若无效请添加自定义包名")`
  - 第 57 行新增 `TargetApp("番茄小说(非短剧)", "com.dragon.read", 20, "这是小说阅读App，不是红果短剧；仅供自定义参考")`
  - 第 49 行注释同步为"红果免费短剧中国版包名为 com.phoenix.read"
- 核实：com.phoenix.read 与第1轮联网结论一致（正版红果免费短剧，北京笔墨留香，抖音集团旗下）。com.dragon.read 在源码中仅作为"番茄小说(非短剧)"出现（grep 确认），note 明确标注"不是红果短剧"，不会误导用户。默认间隔 20 秒合理。
- README / BUILD_GUIDE 未提及具体包名（grep 确认无 com.dragon.read / com.phoenix.read），无需修改，未改。
- 结论：Q2（P1）已解决。

### 修复3（Q3 P1）：`AutoScrollAccessibilityService.kt` —— 已修复，通过

- before：onInterrupt 调 `engine.stop()` 后，服务恢复只回调 onServiceConnected，其中无 `engine.start()`。
- after：
  - `onCreate()` 第 48 行 `engine.start()` 保留
  - `onServiceConnected()` 第 61-63 行在 `serviceInfo = info` 之后新增 `engine.start()` 并附注释
- 核实：两处 start 均在；`ScrollEngine.start()` 第 42-48 行幂等保护 `if (running) return` 完整保留（本轮已读取），重复调用无副作用；未发现误删其他逻辑（广播注册、手势构造、onDestroy 注销仍完整）。
- 结论：Q3（P1）已解决。

### 修复4（Q4 P2 边沿判定）：`ScrollEngine.kt` —— 已修复，逻辑正确，通过

- after：
  - 第 29-30 行新增 `private var endSignalLatched = false`
  - `onForegroundChanged()` 第 72 行重置 `endSignalLatched = false`
  - `onAccessibilityEvent()` 第 88-97 行改为边沿判定：`endNow=false` 时清 latch 并返回；`endNow=true` 时仅当 `!latch && canScroll() && 距上次滑动>=4s` 才 doScroll 并置 latch=true
- **Python 逐帧模拟验证**（COOLDOWN=1500ms / DWELL=4000ms / 兜底=90000ms）：
  - 场景A 常驻「下一集」20 秒：仅第 4 秒滑动 1 次 → 狂滑防护有效（原问题 Q4 解决）
  - 场景B 瞬时结束信号 3 轮（预热 4s 后）：第 5/9/13 秒各滑 1 次，共 3 次 → 可连续触发
  - 场景B' 两条短剧各播放 10s、结尾出现 2s「重播」：第 9/19 秒各滑 1 次，共 2 次 → 核心场景正确
  - 场景C 常驻文本 200 秒：第 4/94/184 秒滑动 → 90 秒兜底独立于 latch 仍生效，**无永久死局**
  - 场景D 新视频出现但旧文本仍在：latch 保持 true，智能识别锁存，靠 90 秒兜底推进 → 有降级但不卡死
  - 场景E 包名切换重置 latch：重置后可再次滑动 → 重置机制有效
- 关于 team-lead 关注的两点疑虑：
  - "永远不触发"：**否**。90 秒兜底（evaluateTicker 第 117-120 行）不检查 latch，始终可触发。
  - "只触发一次后再也不触发"：**仅在结束文本常驻不消失时成立**（场景D），这是设计上的必要取舍——宁可少滑也不狂滑，且有兜底兜底。真实短视频/短剧的结束词（重播/再看一遍）是瞬时出现的，可正常连续触发（场景B'）。
- 测试脚本自查：初版场景B 期望 3 次实际 2 次，经分析是我把首个信号放在启动 4s dwell 保护窗内所致，属测试期望设置错误（源码行为正确），已按 QA 职责自行加预热修正，修正后通过。
- 结论：Q4（P2）已解决，边沿判定无死局、无回归。

### 修复5（Q6 P2 表述）：注释修正 —— 已完成，通过

- `ScrollEngine.kt` 第 176-181 行注释现如实说明"默认只有一个单字词「秒」，因此它不会单独触发广告判定；用户可自行添加至少两个单字关键词启用组合判定"；`AppTargets.kt` 第 41 行同步。
- 逻辑未变（第 182-187 行 strong/weak 权重判定与第1轮一致），无新误判风险。表述与实际一致。

## 二、授权码验证重跑（最高优先级项）—— 通过

- 运行 `python tools/generate_license.py M --date 20260101` 输出 `AS-M-20260131-028875`，与第1轮完全一致。
- 交叉验证 M/W/Y 三组：python hexdigest 与 kotlin 字节级算法全部 match=True。
- 读取 `LicenseManager.kt` 全文：MAGIC / SALT / DAYS / calculateSignature（第 123-146 行）与第1轮逐字符一致，签名算法未被改动。

## 三、第1轮已通过 14 项的回归复核 —— 无回归

| 检查点 | 本轮证据 | 结论 |
| --- | --- | --- |
| 资源引用与组件声明 | Manifest 全文重读，三组件与资源引用未变 | 通过 |
| 无 androidx | grep 全库无 `androidx.`（仅 QA_REPORT.md 历史描述含该词） | 通过 |
| 手势构造 / API24 兼容 | AutoScrollAccessibilityService 第 99-121 行未变 | 通过 |
| 锁屏广播成对 | 第 45 行注册 / 第 84-91 行注销仍完整 | 通过 |
| 1.5s 冷却无竞态 | ScrollEngine 第 131-134 行未变 | 通过 |
| 广告态 4s 过期 | 第 157-160 行未变 | 通过 |
| 90s 兜底 | 第 117-120 行未变，模拟场景C验证仍生效 | 通过 |
| Handler 无泄漏 | stop() 第 51-54 行 removeCallbacks 未变 | 通过 |
| PendingIntent FLAG_IMMUTABLE | ForegroundController 本轮未改动 | 通过 |
| WindowManager 类型 | OverlayController 第 137-156 行未变 | 通过 |
| 单字「秒」不误判进度条 | 逻辑第 182-187 行未变 | 通过 |
| iOS 文档如实 | 本轮未改 | 通过 |
| README 收费档位与免责声明 | grep 确认 0.5/1.5/10 元、不含真实支付、免责声明均在 | 通过 |
| 包名精确匹配链路 | Prefs/引擎匹配逻辑未变，仅目标包名录入值修正 | 通过 |

## 四、遗留项（P2）未被乱改确认

- Q5：`AndroidManifest.xml` 第 39-41 行 ForegroundController 仍无 `foregroundServiceType`；`ForegroundController.kt` 未改 → 保持原状（未引入新代码路径）
- Q8：`OverlayController.kt` 第 128-133 行 `updateButtonText()` 仍原样 → 保持原状
- Q9：`ic_launcher.xml` 仍为 vector（第 2 行 `<vector>`）→ 保持原状
- 三项均为第1轮记录的非致命 P2，本次未修也未恶化。

## 五、第 2 轮结论

- 修复项：Q1(P0)、Q2(P1)、Q3(P1)、Q4(P2)、Q6(P2)、Q7(P2) —— **6 项全部验证通过**
- 回归：第1轮 14 项通过项 **全部无回归**
- 遗留：Q5、Q8、Q9 三项 P2 保持原状（非阻断，属后续优化项）
- 新增问题：0

### 最终路由判定：**ROUTE: NoOne**

### 最终交付意见
第1轮发现的 P0/P1 阻断性问题已全部修复并经独立验证，授权码核心算法稳定，边沿判定无死局风险，核心场景（红果免费短剧 com.phoenix.read、抖音）代码路径可走通。**建议交付给用户**（核心可用版）。需向用户如实说明三点遗留边界（不阻断交付）：(1) Android 14+ 前台服务类型未声明，个别机型常驻通知可能受限；(2) 通知栏暂停后悬浮按钮文字可能有短暂不同步；(3) launcher 图标为 vector，极旧机型桌面可能显示异常。另需重申：本机无编译环境，以上均为静态与脚本验证结论，真机行为建议用户按 BUILD_GUIDE 实测确认。
