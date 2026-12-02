# 从零打包 APK 完整指南

本指南写给没有任何安卓开发经验的用户。按步骤操作即可得到一个可以安装到手机上的 APK 文件。

## 一、准备电脑环境

### 1. 安装 Android Studio

1. 打开 Android Studio 官网 `developer.android.com/studio`，下载 Windows 安装包。
2. 双击安装，一路选择默认选项。安装组件时确保勾选 **Android SDK** 和 **Android SDK Platform 34**。
3. 安装完成后启动 Android Studio，首次启动会提示导入设置，选择不导入即可。

### 2. 确认 JDK 17

Android Studio 自带 JDK 17，通常无需单独安装。若需要确认：

1. 打开 `File` → `Project Structure` → `SDK Location`。
2. 查看 `JDK location` 一栏，路径中应包含 `jbr`（Android Studio 自带的 JDK 17）。
3. 如果版本低于 17，点击下载按钮安装新版本。

### 3. 安装 Python（仅生成授权码时需要）

到 `python.org` 下载并安装 Python 3，安装时勾选“Add Python to PATH”。本项目的授权码生成工具只用标准库，不需要额外安装包。

## 二、打开项目并同步

1. 打开 Android Studio，选择 `File` → `Open`，选中 `autoscroll-android` 文件夹（就是包含 `settings.gradle` 的那一层）。
2. 首次打开会看到 `Gradle Sync` 进度条，等待 2 到 10 分钟。需要联网下载 Gradle 8.2 和 Android Gradle Plugin 8.1.4。
3. 同步完成后，底部状态栏不再显示转圈图标，即表示成功。
4. 如果提示 `Gradle wrapper JAR missing`，在项目根目录打开命令行执行 `gradle wrapper --gradle-version 8.2`，然后重新同步；或者直接执行 `./gradlew assembleDebug`（Windows 用 `gradlew.bat assembleDebug`），脚本会自动下载缺失的 jar。

## 三、连接真机

1. 在手机上打开 `设置` → `关于手机`，连续点击“版本号”7 次，开启开发者选项。
2. 返回设置，进入 `开发者选项`，打开 `USB 调试`。
3. 用 USB 数据线连接电脑，手机弹出“允许 USB 调试”时点击允许。
4. Android Studio 右上角设备下拉框中应出现你的手机型号。

> 本指南以打包 APK 为主，不强制要求连接真机。如果只想拿到 APK，可以跳过这一步。

## 四、构建 APK

1. 菜单栏选择 `Build` → `Build Bundle(s) / APK(s)` → `Build APK(s)`。
2. 等待构建完成，右下角弹出提示，点击 `locate` 可直接打开产物目录。
3. 产物路径为：
   ```
   autoscroll-android/app/build/outputs/apk/debug/app-debug.apk
   ```
4. 把这个文件复制到手机上安装即可。

也可以使用命令行构建（在项目根目录执行）：

```bash
# Windows
gradlew.bat assembleDebug

# macOS / Linux
chmod +x ./gradlew
./gradlew assembleDebug
```

## 五、手机端安装与配置

1. 将 APK 传到手机，点击安装。系统提示“禁止安装未知来源应用”时，按提示打开对应来源的安装权限。
2. 首次打开 App 会显示激活页。当前版本使用**服务端授权**，需先部署服务端（见 `autoscroll-server/README.md`），发布方把 `https://你的域名/api` 内置到 `app/src/main/java/com/autoscroll/app/ServerConfig.kt` 的 `API_BASE_URL` 后重新打包；App 内无输入入口，服务未开通时首屏会明确提示。
   注意：`tools/generate_license.py` 是历史离线码工具，仅供迁移排查，**不能**再用于激活；当前激活码请用服务端 `python tools/gen_codes.py M 100` 生成，或在「购买授权」区扫码购买套餐。
3. 点击主界面的 `打开无障碍设置`，在系统设置中找到“自动滑动助手”，打开开关。不同品牌手机的入口名称可能是“无障碍服务”“辅助功能”。
4. 点击 `开启悬浮窗权限`，在系统设置中允许本应用显示悬浮窗。授权后回到 App 点击“显示悬浮按钮”。
5. Android 13 及以上，首次启动会弹出通知权限请求，请选择允许，否则常驻通知不显示。
6. 打开总开关，确认模式为「短剧广告（推荐）」，勾选目标 App（看短剧勾选抖音或红果免费短剧），点击该行的“保存”。若用定时模式再设置间隔秒数。
7. 切换到抖音短剧或红果短剧，观察底部“当前前台包名”是否变化；若包名与预置值不同，请回到主界面添加自定义包名并启用。
8. 正常播放一集：广告播完、界面出现「上滑继续看下一集」时应自动上滑到下一集。用底部“当前识别状态”与“最近一次滑动”确认引擎判定，详见 `docs/DRAMA_MODE.md`。

## 六、常见问题

### 1. Gradle 同步失败

- 确认网络可访问 `services.gradle.org`、`dl.google.com` 和 `repo.maven.apache.org`。
- 确认 Android Studio 已安装 SDK Platform 34 和 Build Tools。
- 如果报 JDK 版本错误，在 `Project Structure` → `SDK Location` 中把 JDK 指向 17。
- 执行 `File` → `Invalidate Caches / Restart` 后重试。

### 2. 找不到无障碍权限入口

- 在系统设置顶部搜索框输入“无障碍”或“辅助功能”。
- 小米 / 红米：设置 → 更多设置 → 无障碍。
- 华为：设置 → 辅助功能 → 无障碍。
- OPPO / vivo：设置 → 其他设置 → 无障碍。

### 3. 滑动没有生效

按以下顺序排查：

1. 底部“无障碍服务状态”是否显示“已开启”。
2. 底部“当前前台包名”是否与目标 App 一致；不一致说明包名不对，需要添加自定义包名。
3. 总开关是否打开，是否处于“已暂停”状态（通知栏或悬浮按钮可切换）。
4. 目标 App 这一行的开关是否打开；模式是否为“短剧广告”（默认全局已选中，但单个 App 可被单独覆盖）。
5. **看底部“当前识别状态”与“最近一次滑动”**：这是短剧广告模式排查的第一步。
   - 显示“正片播放中”→ 正确，正片期间本就不滑动。
   - 显示“广告倒计时中 / 进度条到底·广告中”→ 正确，广告未播完不滑动。
   - 广告播完了仍显示上述状态 → 倒计时关键词或残留节点仍命中，检查“排除词”是否包含界面上的常驻按钮文字。
   - 广告播完了显示“正片播放中”→ 可上滑提示文字与关键词不一致，把界面底部实际文字抄进“可上滑关键词”。
6. 部分手机对无障碍手势有限制，请在系统设置中关闭该 App 的电池优化。
7. 短剧广告模式**正片期间没有兜底滑动**，只有广告等待超过设定超时（默认 180 秒）才会补滑一次。智能模式另有 90 秒兜底；若想按固定秒数滑动请改用定时模式。
8. 关键词、超时、进度条检测都可在主界面修改，保存后立即生效，不必重启应用或重新开启无障碍服务。完整三态说明与调参表见 `docs/DRAMA_MODE.md`。

### 4. 悬浮按钮不显示

- 确认已授予悬浮窗权限，部分手机在应用详情页的“显示在其他应用上层”中。
- 授权后需要回到 App 再次点击“显示悬浮按钮”。

### 5. 授权码提示格式或签名不正确

- 确认授权码完整复制，没有多余空格；App 会自动转大写。
- 确认生成工具与 App 中的 salt 一致，不要修改源码中的常量。
- 周卡 / 月卡 / 年卡的类型字母必须是 W / M / Y 之一。

## 七、没有 Android Studio：GitHub Actions 云构建

1. 把整个 `autoscroll-android` 目录作为仓库上传到 GitHub（新建仓库后推送代码）。
2. 打开仓库页面，进入 `Actions` 标签页。
3. 左侧选择工作流 `构建安卓 APK`，点击右侧 `Run workflow`，再点击绿色按钮确认。
4. 等待执行完成（通常 3 到 8 分钟），进入本次运行详情页。
5. 在页面底部 `Artifacts` 区域下载 `autoscroll-debug-apk`，解压后得到 `app-debug.apk`。
6. 把 APK 传到手机按第五节步骤安装。

> 提示：GitHub Actions 免费额度有限，频繁构建可能受限。推送到 `main` 或 `master` 分支也会自动触发构建。

### 7.1 打 tag 发布「Release 免登录直链」（推荐给最终用户）

上面的 Artifact 下载**需要登录 GitHub**，不满足「手机浏览器输入网址就能下」。改造后的工作流会在
`push` 匹配 `v*` 的 tag 时，额外用内置 `GITHUB_TOKEN` 执行 `gh release create`，把
`app-debug.apk`（**固定文件名**）与 `SHA256SUMS.txt` 挂到 Release 上：

```bash
git tag v1.3.0
git push origin v1.3.0
```

也可以在 `Actions` → `Run workflow` 时填写输入 `release_tag`（例如 `v1.3.0`）手动发布；
**留空则只构建、不发布**（日志会给出提示）。同名 Release 已存在时工作流会先删除再重建，
避免重复失败。最终免登录直链格式为（把 `<OWNER>/<REPO>` 换成自己的，仓库必须 **Public**）：

```
https://github.com/<OWNER>/<REPO>/releases/latest/download/app-debug.apk
```

验证不要登录：`curl -IL https://github.com/<OWNER>/<REPO>/releases/latest/download/app-debug.apk`，
跟随 302 后最终应为 `HTTP/2 200`。把这条直链填进 `autoscroll-server/web/index.html` 的
`CONFIG.apkUrl`，或把 `CONFIG.repo` 改成 `<OWNER>/<REPO>` 让下载页自动通过 GitHub API 解析。

### 7.2 把 APK 放进服务端 `web/apk/`（与授权服务同域名）

如果已经部署了 `autoscroll-server`，推荐把同一个 APK 放到服务端托管，用户打开
`https://你的域名/` 就能下载，授权仍走 `https://你的域名/api`，一处部署：

```bash
cd /var/www/autoscroll-server
mkdir -p web/apk
cp /path/to/app-debug.apk web/apk/app.apk     # 必须重命名为固定的 app.apk
sha256sum web/apk/app.apk
cp web/apk/version.json.example web/apk/version.json
nano web/apk/version.json                      # available:true, apk_url:"/download/app.apk"
```

服务端路由：`GET /` 与 `GET /download/` 返回下载页，`GET /download/version.json` 返回地址与元信息
（文件缺失时返回 **200 + available:false**），`GET /download/app.apk` 以下载方式返回 APK。
字段说明见 `autoscroll-server/web/apk/README.md`，Nginx 与 HTTPS 配置见
`autoscroll-server/README.md` 第 10 节。

> 完整上线清单、三条路径对比、占位符替换表、常见问题与合规提示见
> **[docs/DISTRIBUTION.md](DISTRIBUTION.md)**。
