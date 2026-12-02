# 分发上线手册：让用户「输入网址就能下载 APK」

本文回答一个问题：**不上架应用商店，怎么让用户在手机浏览器打开一个网址、点一下就下载安装并正常使用？**
照着第 4 节从头做到尾即可上线。仓库里目前**没有任何 `.apk` 文件**，本文只讲「拿到 APK 之后怎么分发」，不会凭空生成安装包。

> 文中所有 `YOUR_GITHUB_USER`、`你的域名` 都是**显眼占位符**，必须按第 5 节替换。不要编造真实域名或用户名。

---

## 1. 一句话原理图

```
源码 (autoscroll-android)
   → GitHub Actions 云编译出 app-debug.apk
   → 免登录直链（GitHub Releases）或 自建目录 web/apk/app.apk
   → 下载页 (autoscroll-server/web/index.html)
   → 手机浏览器打开 https://你的域名/ → 点「下载 APK」→ 安装
   → 开启无障碍/悬浮窗 → App 内填 https://你的域名/api → 连接 / 激活 → 能用
```

下载页自己不存 APK，它只是**按优先级找地址**；找不到就诚实地显示「安装包暂未上传」并禁用按钮。

**下载地址解析优先级（页面已实现，全部有失败降级）**：

| 顺序 | 来源 | 失败时的行为 |
| --- | --- | --- |
| 1 | 同源 `GET /download/version.json`，返回 200 且 `apk_url` 非空 | 落到第 2 步 |
| 2 | `https://api.github.com/repos/<CONFIG.repo>/releases/latest` 的 assets 里取 `browser_download_url` | 落到第 3 步 |
| 3 | `CONFIG.apkUrl` 手工填写的直链 | 落到第 4 步 |
| 4 | 都没有 | 显示「安装包暂未上传」，禁用下载按钮，提示看本文 |

页面**绝不伪造可下载按钮**，也不会假装已就绪。

---

## 2. 三条路径对比

| 路径 | 做法 | 成本 | 是否需登录才能下载 | 是否需自有域名 | 推荐度 |
| --- | --- | --- | --- | --- | --- |
| **A. GitHub Releases 直链** | 打 `v*` tag 触发 Actions 自动建 Release，用户访问 `https://github.com/<OWNER>/<REPO>/releases/latest/download/app-debug.apk`；下载页可托管在 GitHub Pages 或任意静态空间 | 零成本，最快 | **否**（仓库必须 Public） | 否 | ★★★★☆ 最快上线、适合先跑通 |
| **B. 复用自建服务端域名（推荐）** | 部署 `autoscroll-server`，打开 `https://你的域名/` 就是下载页，APK 放 `web/apk/app.apk`；授权仍用 `https://你的域名/api` | 一台服务器 + 域名 + HTTPS 证书 | **否** | 是 | ★★★★★ 一处部署，下载与授权同域名，国内访问稳定 |
| **C. 对象存储 / CDN** | 把 APK 传到腾讯云 COS / 阿里云 OSS 等，配自定义域名 + HTTPS，下载页的 `apk_url` 指向该直链 | 按流量计费，需备案域名 | **否** | 是（绑定自定义域名时） | ★★★☆☆ 适合量大、要多节点加速时；本文不展开，配置点同路径 B 的 `version.json` |

> 建议：**先用 A 跑通全流程**，再把同一份 APK 放进 B（或把 A 的直链填进 `CONFIG.apkUrl`）作为长期方案。
> 两条路径可以同时存在：下载页会优先用自建 `version.json`，其后才是 GitHub API。

**为什么不能只靠现在的 Artifact**：`.github/workflows/build-apk.yml` 原来只做 `upload-artifact@v4`，下载 Artifact 必须登录 GitHub，不满足「输入网址就能下」。改造后同一工作流会额外发布 Release 免登录直链。

---

## 3. 前置条件清单

**路径 A 需要**

- [ ] GitHub 账号，仓库 `autoscroll-android` 已设为 **Public（公开）**。私有仓库的 Release 资源下载要登录，等于没解决诉求。
- [ ] 代码已推到 GitHub，且 `.github/workflows/build-apk.yml` 是本次改造后的版本。
- [ ] 至少一次成功的 Actions 构建（`assembleDebug` 通过）。
- [ ] 一个能托管 `web/index.html` 的静态位置（GitHub Pages 即可；也可以直接用路径 B 的服务端域名）。

**路径 B 额外需要**

- [ ] 一个域名，中国大陆服务器需完成 **ICP 备案**才能用 80/443 对外服务。
- [ ] HTTPS 证书（Let's Encrypt / certbot 免费即可）。App 内服务器地址、支付回调都必须是 `https://`。
- [ ] 云服务器（2 核 2G 足够）+ Python 3.11 环境 + Gunicorn + Nginx。
- [ ] 已按 `autoscroll-server/README.md` 第 4 节部署好授权服务，`curl https://你的域名/api/health` 返回 `{"code":0,"status":"ok"}`。

**两端共同**

- [ ] 安卓手机 Android 7.0（API 24）及以上；**iOS 不支持**。
- [ ] 用户能开启「安装未知来源应用」「无障碍服务」「悬浮窗权限」。

---

## 4. 分步操作（命令可直接复制）

### 4.0 第一步：把代码推上 GitHub 并拿到 APK

```bash
cd autoscroll-android
git init                                   # 已有仓库可跳过
git add .
git commit -m "chore: 支持网址分发 APK"
git remote add origin https://github.com/YOUR_GITHUB_USER/autoscroll-android.git
git push -u origin main
```

打开仓库 `Actions` 标签页 → 左侧「构建安卓 APK」→ `Run workflow`。
`release_tag` **留空**时只构建并上传 Artifact（日志会给出提示）；构建成功后在 `Artifacts` 里下载 `autoscroll-debug-apk`，解压得到 `app-debug.apk`。

> 本机没有 Java / Android SDK / Gradle，无法本地编译，这很正常；用云构建即可。
> 本地有 Android Studio 时也可用 `docs/BUILD_GUIDE.md` 第四节构建，产物为
> `app/build/outputs/apk/debug/app-debug.apk`。

### 4.1 打 tag 生成免登录直链（路径 A）

```bash
cd autoscroll-android
git tag v1.2.0
git push origin v1.2.0
```

工作流 `on.push.tags: ['v*']` 会触发，自动：

1. 构建 `app-debug.apk`；
2. 生成 `SHA256SUMS.txt`；
3. 仍上传 `upload-artifact@v4`（原有能力保留）；
4. 用内置 `GITHUB_TOKEN` 执行 `gh release create`（`permissions: contents: write`），把
   **`app-debug.apk`（固定文件名）** 与 `SHA256SUMS.txt` 挂到 Release 上。

若同名 Release 已存在，工作流会先 `gh release delete --yes` 再重建，避免重复执行失败。
也可在 Actions 页面 `Run workflow` 时填写 `release_tag`（如 `v1.2.0`）手动发布；**留空则只构建不发布**。

到仓库 `Actions` 确认本次运行全绿，再到 `Releases` 页面确认 `app-debug.apk` 与 `SHA256SUMS.txt` 都在。

**免登录直链（把 `<OWNER>/<REPO>` 换成你自己的）**：

```
https://github.com/YOUR_GITHUB_USER/autoscroll-android/releases/latest/download/app-debug.apk
```

因为文件名固定，`/releases/latest/download/app-debug.apk` 是**稳定地址**，发新版也不会变。

验证「真的免登录」——不带任何 Cookie / Token，跟着 302 看最后是 200：

```bash
curl -IL https://github.com/YOUR_GITHUB_USER/autoscroll-android/releases/latest/download/app-debug.apk
# 期望：HTTP/2 302 → ... → HTTP/2 200，Content-Type: application/vnd.android.package-archive
curl -sI https://api.github.com/repos/YOUR_GITHUB_USER/autoscroll-android/releases/latest | head -n 1
```

### 4.2 路径 A：让下载页用上直链

编辑 `autoscroll-server/web/index.html` 顶部 `CONFIG`，二选一（也可都填）：

```js
const CONFIG = {
  repo: "YOUR_GITHUB_USER/autoscroll-android",   // 改成 你的用户名/仓库名
  apkUrl: "https://github.com/YOUR_GITHUB_USER/autoscroll-android/releases/latest/download/app-debug.apk",
  version: "1.2.0",
  updatedAt: "2026-12-02",
  sha256: "",          // 可把 SHA256SUMS.txt 里的值填进来，供用户核对
  sizeText: "",        // 可填 "3.8 MB" 之类的可读大小
  apiBase: "/api"
};
```

- **填 `repo`**：页面自动调用 GitHub API `/releases/latest` 解析 `browser_download_url`（优先级 2），
  会带上 Release 的版本号、发布时间与文件大小。`api.github.com` 无需登录，但有未鉴权限流、
  且国内偶有超时，页面已做 6 秒超时与降级。
- **填 `apkUrl`**：作为优先级 3 的兜底，最稳定、不依赖 API。**建议至少填这一项**。
- 把 `web/index.html` 放到任意静态托管（GitHub Pages / 你的服务器）即可。页面零外部依赖，
  无网络/无后端也能完整渲染，只会把下载状态显示为「安装包暂未上传」。

用浏览器打开下载页，确认状态变为绿色的「安装包已就绪，可以下载」，再点一下下载。

### 4.3 路径 B：复用自建服务端域名（推荐，一处部署）

**① 放 APK**

```bash
cd /var/www/autoscroll-server           # 按你的实际部署目录调整
mkdir -p web/apk
cp /path/to/app-debug.apk web/apk/app.apk    # 必须重命名为固定文件名 app.apk
sha256sum web/apk/app.apk
du -h web/apk/app.apk
```

**② 写 `version.json`**

```bash
cp web/apk/version.json.example web/apk/version.json
nano web/apk/version.json
```

内容示例（字段含义见 `web/apk/README.md`）：

```json
{
  "available": true,
  "apk_url": "/download/app.apk",
  "version": "1.2.0",
  "updated_at": "2026-12-02",
  "sha256": "把 sha256sum 的结果粘到这里，或留空字符串",
  "size": "3.8 MB"
}
```

> `apk_url` 也可以直接写路径 A 的 GitHub 直链——两条路径可混用。
> `available: false` 或 `apk_url` 为空时，服务端仍返回 **200**（不是 404），下载页会诚实显示未就绪。

**③ 启动服务（不改 `/api/*` 契约）**

```bash
cd /var/www/autoscroll-server
source venv/bin/activate
gunicorn -w 2 -b 127.0.0.1:8000 --access-logfile /var/log/autoscroll-access.log --error-logfile /var/log/autoscroll-error.log app:app
# 或开发环境：python app.py  （监听 127.0.0.1:5000）
```

`app.py` 已注册 `download_bp`（无 `url_prefix`），路由为：

| 路由 | 作用 | 文件缺失时 |
| --- | --- | --- |
| `GET /` | 下载页 | 中文提示页（200） |
| `GET /download/` | 同一个下载页 | 中文提示页（200） |
| `GET /download/version.json` | 下载地址与元信息 | 200 + `available:false`（**不是 404**） |
| `GET /download/app.apk` | 下载 APK，MIME `application/vnd.android.package-archive`，文件名 `autoscroll-v1.2.0.apk` | 中文「安装包暂未上传」提示页（200），不抛 500、不回退全局 JSON 404 |

**④ Nginx 反代 + HTTPS**

```nginx
server {
    listen 443 ssl;
    server_name 你的域名.com;

    ssl_certificate     /etc/letsencrypt/live/你的域名.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/你的域名.com/privkey.pem;

    # 下载页 + /download/* + /api/* 全部反代给 Flask，Flask 已自带这些路由
    location / {
        proxy_pass http://127.0.0.1:8000;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 30s;
    }

    # 可选：让 Nginx 直接发 APK（不经 Flask），固定文件名 + 强制下载
    # 注意：types 会覆盖所在 location 的默认类型表，务必只放在这个精确匹配的
    # location 里，不要放到 server/http 顶层，否则 CSS/PNG 的 Content-Type 会被一起覆盖。
    location = /download/app.apk {
        alias /var/www/autoscroll-server/web/apk/app.apk;
        types { application/vnd.android.package-archive apk; }
        default_type application/vnd.android.package-archive;
        add_header Content-Disposition 'attachment; filename="autoscroll-v1.2.0.apk"' always;
    }
}

server {
    listen 80;
    server_name 你的域名.com;
    return 301 https://$host$request_uri;
}
```

启用这个精确 location 后，该 URL 由 Nginx 直接发文件，Flask 的同名路由不再被调用；两者行为等价，
**二选一即可**（不写它也没问题，Flask 已经处理了 MIME 与 `Content-Disposition`）。

HTTPS 要点：

```bash
sudo nginx -t && sudo systemctl reload nginx
sudo certbot --nginx -d 你的域名.com
sudo certbot renew --dry-run
```

- App 内服务器地址、微信/支付宝支付回调地址都必须是 `https://`；Android 7+ 默认禁止明文流量。
- 证书过期会导致 App 连不上授权服务，certbot 会自动续期，建议加监控。
- 若前面挂了 CDN，给 `/download/version.json` 与 `/download/app.apk` 设不缓存或短缓存，
  否则发新版后用户拿到的还是旧包（Flask 已给 `version.json` 加 `Cache-Control: no-store`）。

**⑤ 服务端自检**

```bash
curl -i https://你的域名/download/version.json          # 200 + available:true
curl -I https://你的域名/download/app.apk               # 200 + application/vnd.android.package-archive
curl   https://你的域名/api/health                     # {"code":0,"status":"ok"}
curl   https://你的域名/ | head -n 5                   # 下载页 HTML
```

### 4.4 二维码（可选，已内联实现）

下载页二维码**由页面内联的纯 JS 编码器生成**，内容是当前页面 URL，零外部依赖、不引用任何 CDN。
如需换成预生成的二维码图片：

1. 部署后用任意离线二维码工具把完整网址（`https://你的域名/`）生成 `qr.png`；
2. 把 `qr.png` 放到 `autoscroll-server/web/`（与 `index.html` 同目录）；
3. 把 `index.html` 里 `<div id="qrBox">` 自动生成的 SVG 容器换成
   `<img src="./qr.png" alt="下载页二维码" width="220" height="220">`；
4. 同步更新本节说明。

编码器只实现「字节模式 / 纠错等级 L / 版本 1~9」，网址过长或环境异常时会自动降级为
**醒目展示网址文本 + 「复制网址」**，不会显示扫不出来的假二维码。

### 4.5 手机浏览器全流程验证

1. 手机浏览器打开 `https://你的域名/`（路径 A 则是你的静态页地址），状态显示「安装包已就绪」。
2. 点「下载 APK」→ 系统提示「安装未知来源应用」→ 按引导给浏览器开权限 → 完成安装。
3. 打开 App → 开启**无障碍服务** → 开启**悬浮窗权限** → Android 13+ 允许通知权限。
4. 发布方把 `https://你的域名/api` 写入 ServerConfig.API_BASE_URL 并重新打包发版；App 内无需任何配置，服务开通后首屏付费入口自动可用；页面上的
   「授权服务状态」可用于快速判断服务端是否可达。
5. 用激活码兑换或购买套餐激活（周卡 0.5 元 / 月卡 1.5 元 / 年卡 10 元，与 `/api/plans` 一致）。
6. 选「短剧广告（推荐）」模式，勾选目标 App，打开总开关，按 `docs/DRAMA_MODE.md` 核对关键词。

> 微信里打开链接可能被拦截或无法直接下载 APK，请点右上角「…」→**在浏览器打开**（见第 7 节）。

---

## 5. 占位符替换清单

| 占位符 | 出现在哪里 | 改成什么 |
| --- | --- | --- |
| `YOUR_GITHUB_USER` | `autoscroll-server/web/index.html` 的 `CONFIG.repo`；本文所有示例链接；`docs/BUILD_GUIDE.md` 第七节 | 你的 GitHub 用户名或组织名（如 `zhangsan`） |
| `autoscroll-android`（仓库名部分） | `CONFIG.repo`、Release 直链、页脚三个文档链接 | 你实际的仓库名；改了仓库名要同步改 `CONFIG.repo` |
| `CONFIG.apkUrl` | `web/index.html` 顶部 `CONFIG` | 路径 A 填 `https://github.com/<OWNER>/<REPO>/releases/latest/download/app-debug.apk`；路径 B **留空**（由 `version.json` 接管） |
| `CONFIG.repo` | `web/index.html` 顶部 `CONFIG` | `你的用户名/你的仓库名`，用于 GitHub API 解析与页脚链接 |
| `CONFIG.version` / `CONFIG.updatedAt` / `CONFIG.sha256` / `CONFIG.sizeText` | `web/index.html` 顶部 `CONFIG` | 与 `version.json`、`SHA256SUMS.txt`、实际包一致；`sha256`/`sizeText` 没有就留空 |
| `version.json`（`available`、`apk_url`、`sha256`、`size`、`updated_at`） | `autoscroll-server/web/apk/version.json`（由 `version.json.example` 复制） | `available: true`、`apk_url: "/download/app.apk"`、真实 SHA-256 与文件大小、真实日期 |
| `你的域名` / `your-domain.com` / `你的域名.com` | 本文、`autoscroll-server/README.md`、Nginx 配置、ServerConfig.API_BASE_URL | 已备案且配好 HTTPS 的真实域名 |
| App 内服务地址 | 代码常量 ServerConfig.API_BASE_URL（无界面输入框） | `https://你的域名/api`（必须以 `/api` 结尾） |
| `release_tag` | GitHub Actions `Run workflow` 输入 | `v1.2.0`；留空表示只构建不发布 |
| `/var/www/autoscroll-server` | 第 4.3 节命令、Nginx `alias` | 你服务器上实际的项目目录 |
| `pay.你的域名.com` | `autoscroll-server/README.md` 支付回调示例 | 若授权与下载同域名，改成 `https://你的域名/api/pay/wechat/notify` 等实际回调地址 |

---

## 6. 更新发版流程

1. **改版本号**：`autoscroll-android/app/build.gradle` 里 `versionCode` 必须递增（当前 `3` → `4`），
   `versionName` 改成新版本（当前 `1.2.0`）。Android 只允许覆盖安装 `versionCode` 更大的包。
2. **改展示信息**：同步 `web/index.html` 的 `CONFIG.version` / `CONFIG.updatedAt`，以及
   `web/apk/version.json` 的 `version` / `updated_at` / `sha256` / `size` / `apk_url`。
3. **重新构建**：`git tag v1.2.1 && git push origin v1.2.1`，或 Actions 手动填 `release_tag`。
   工作流会自动删除同名旧 Release 再重建，`/releases/latest/download/app-debug.apk` 地址不变。
4. **替换自建包**：路径 B 还要把新 `app-debug.apk` 覆盖到 `web/apk/app.apk`。
5. **清缓存**：`version.json` 已设 `no-store`；若用了 CDN/Nginx 缓存，刷新缓存；
   告诉用户下拉刷新下载页再重新下载。
6. **通知用户重新下载安装**：直接覆盖安装即可（**前提是签名一致**）；若提示「应用未安装」，
   见第 8 节签名说明。
7. **不要改价格**：周卡 0.5 元 / 月卡 1.5 元 / 年卡 10 元对应服务端 `config.py` 的
   `PLANS`（50 / 150 / 1000 分），`GET /api/plans` 是唯一权威，改价需服务端与文档一起改。

---

## 7. 常见问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 浏览器拦截 APK / 提示「文件可能有害」 | Chrome、国产浏览器对 `.apk` 有安全提醒；HTTP 明文下载更容易被拦 | 必须 HTTPS；确认响应 `Content-Type: application/vnd.android.package-archive` 与 `Content-Disposition: attachment`；让用户点「仍要下载/保留」 |
| 微信里点下载没反应 | 微信内置浏览器限制 APK 下载 | 右上角「…」→**在浏览器打开**，或用二维码扫码在系统浏览器打开 |
| 「禁止安装未知来源应用」 | Android 默认策略 | 系统设置里给**当前浏览器**开启「安装未知应用」权限（Android 8+ 是按应用授权），不同品牌入口在「设置 → 安全 / 应用管理」 |
| 安装时报毒 / 提示「应用未安装」 | 本工作流构建的是 **debug 签名**包；杀软对未签名来源的自动滑动/无障碍类 App 敏感；也可能是与旧包签名不一致 | 向用户说明是自建 debug 包；正式分发应生成正式签名（release keystore）并**全链路统一使用**；签名不一致时先卸载旧版再装 |
| 下载页能打开，但按钮是灰的「安装包暂未上传」 | 4 级地址解析全失败：`version.json` 缺文件/缺 `apk_url`、GitHub 仓库仍是占位符或无 Release、`CONFIG.apkUrl` 为空 | 按第 4.2 / 4.3 节逐项检查；页面会把每一步失败原因列在按钮下方；`curl -i https://你的域名/download/version.json` 看 `available` 与 `apk_url` |
| GitHub Actions 构建失败 | Gradle 下载超时、SDK Platform 34 未装、JDK 不是 17、`gradlew` 缺执行权限 | 看 Actions 日志；工作流已固定 `setup-java@v4` JDK 17 + `setup-android@v3` + `sdkmanager "platforms;android-34" "build-tools;34.0.0"` + `chmod +x ./gradlew`；仍失败按 `docs/BUILD_GUIDE.md` 第六节排查 |
| 直链下载要登录 / 返回 404 | 仓库是 **Private**，或 Release 资源文件名不是 `app-debug.apk` | 把仓库设为 Public；确认 Release 里文件名固定为 `app-debug.apk`；用 `curl -IL` 验证最终 200 |
| 用户是 iPhone | iOS 沙盒限制，无法跨 App 模拟滑动 | **不支持**，见 `docs/IOS_FEASIBILITY.md`；下载页顶部已醒目提示 |
| `api.github.com` 超时，下载页一直转圈 | 未鉴权 API 限流或国内网络波动 | 页面 6 秒超时后自动降级到 `CONFIG.apkUrl`；建议直接填路径 A 稳定直链，或改用路径 B |
| `/download/app.apk` 返回「接口不存在」JSON | 说明请求落到了全局 404 handler（例如部署的不是本次改造后的 `app.py`） | 确认 `app.py` 已 `register_blueprint(download_bp)`（无 `url_prefix`）；本次实现的缺失文件分支返回的是中文 HTML 提示页，不是该 JSON |

---

## 8. 合规与风险提示

- **个人分发**：本方案是个人/小范围分发，不是应用商店上架。请在自己的用户范围内发放，不要公开大规模传播。
- **目标平台用户协议**：自动滑动可能影响短剧/短视频平台的广告与播放数据。使用前须阅读并遵守平台
  《用户协议》，不得用于刷量、作弊、批量观看等违规行为（见下载页免责声明与 `README.md`）。
- **收款资质**：收费档位（周 0.5 / 月 1.5 / 年 10 元）走微信支付 V3 / 支付宝当面付，
  需要企业实名商户号与签约资质；个人主体通常无法开通，收款合规责任由运营方自行承担。
- **备案与证书**：中国大陆服务器对外提供 80/443 必须 ICP 备案；HTTPS 证书必须有效，
  否则 App 连不上授权服务、支付回调也会失败。
- **无障碍权限**：自动滑动依赖无障碍服务，属于高敏感权限；请在 App 内与下载页明确告知用途，
  不要索取与功能无关的权限。
- **debug 签名与正式签名不能混用**：当前工作流产出的是 `assembleDebug` 的 debug 签名包。
  若以后换成正式 release keystore 签名，**旧用户无法直接覆盖安装**（签名不一致会报
  「应用未安装」），只能卸载重装，且会丢失本地配置。请从一开始就决定用哪套签名并保持一致。
- **SHA-256 校验**：Release 附带的 `SHA256SUMS.txt` 与 `version.json.sha256` 供用户核对，
  避免下载到被篡改的安装包；建议每次发版都更新。
- **仓库里不要提交真实 APK 二进制**：`autoscroll-server/.gitignore` 目前未排除 `*.apk`，
  推荐用 `scp`/`rsync` 把包直接放到服务器，或自行加忽略规则。

---

## 9. 与现有文档的关系

| 文档 | 关系 |
| --- | --- |
| `docs/BUILD_GUIDE.md` 第七节 | 讲「没有 Android Studio 时怎么云构建」；本文在其基础上补充「打 tag 生成 Release 免登录直链」与「把 APK 放进服务端 `web/apk/`」两种分发方式 |
| `autoscroll-server/README.md` 第 10 节 | 讲服务端路由、`version.json` 字段、启动命令与 Nginx 要点；本文是面向最终上线的操作总纲，两者互为索引 |
| `autoscroll-server/web/apk/README.md` | 放包与字段的就地速查；本文第 4.3 节是完整流程 |
| `docs/DRAMA_MODE.md` | 用户装完 App 后调「短剧广告」关键词的指南，下载页页脚有链接 |
| `docs/IOS_FEASIBILITY.md` | 解释 iOS 为什么不支持，下载页顶部醒目提示 |
| `autoscroll-server/docs/PAYMENT_SMOKE_TEST.md` | 支付联调与实测；收费档位以服务端 `PLANS` / `GET /api/plans` 为准 |
| `README.md`（安卓）「通过网址下载安装」 | 一句话入口，指向本文 |

**最小可上线路径（3 步）**：推 tag 触发云编译并自动发布 Release → 把直链填进 `CONFIG.apkUrl`
（或把 APK 放进 `web/apk/app.apk` 并写好 `version.json`）→ 手机浏览器打开下载页点一下。
