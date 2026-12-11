# KuaiChuan：快传 — 构建与设计全记录

> 本文记录这个 APK 从“拿官方源码”到“能装、能用、能发布”的全部思路：架构、每个功能的实现路径、关键取舍、构建环境和踩过的坑。
> 配套文档：`KuaiChuan-改动记录.md`（按批次列改动）、`YunX-Lite-README.md`（用户向说明）。

---

## 1. 目标与约束

**目标**：基于开源项目 YunX 做一个独立、简洁、可长期自用的 Android 客户端，最终定名 **KuaiChuan：快传**。

硬约束（贯穿所有决策）：

1. **不与官方版冲突**：官方 `com.yunx.app` 与本包 `com.yunx.app.lite` 并存；签名不同，绝不能覆盖安装官方版。
2. **界面简洁**：底部只留「解析 / 下载」两个 Tab，其余入口收进顶栏图标。
3. **能用、可验证**：每个功能必须有实机验证，不靠“应该能跑”。
4. **开源合规**：上游 AGPL-3.0，修改版再分发必须保留源码与协议；不能把别人的署名抹掉。
5. **构建可复现**：所有构建参数、签名、路径写进脚本，换机器照着做能出一样的包。

---

## 2. 总体架构

```
app/src/main/kotlin/com/yunx/app
├── MainActivity.kt            入口：主题、边到边、深链/磁力分发、壁纸窗口标记
├── YunXApp.kt                 Application：初始化字符串、语言、HeadlessWebView、WifiOnlyGuard
├── ui/
│   ├── MainScreen.kt          主壳：顶栏 + 2 Tab + 二级页（OverlayPage）+ 全局 Snackbar
│   ├── theme/                 主题、动态色、PageSurface（壁纸透明页底色）
│   ├── screens/               解析、下载、设置、主题、关于、支持、收藏、局域网…
│   └── viewmodel/             Resolve / Download / Bookmark / 各网盘浏览 VM
├── data/
│   ├── network/               各平台 API、视频解析器、HttpClients、HeadlessWebView
│   ├── download/              DownloadManager、ChunkDownloader、HlsDownloader、
│   │                          DownloadService、WifiOnlyGuard、CompletionAlert
│   ├── lan/                   LanDiscovery、LanHttpServer、LanShare、LanShareService
│   ├── db/                    Room：DownloadTask、Bookmark
│   └── prefs/                 SettingsRepository（SharedPreferences 封装）
└── util/                      AppLinks、AppStrings、日志、存储、分享
```

**UI 结构的关键设计**：主界面不是标准 Navigation，而是一个 `SharedTransitionLayout`：

- 主界面（解析/下载）常驻，二级页走 `OverlayPage`，用 `sharedBounds` 做容器变换；
- 顶栏图标控制 `overlayRoute`，返回时形变回原卡片；
- 全屏引导页是 early-return（不进 Scaffold），避免弹窗层级问题。

这样做的原因：官方原版进入设置是“切换页面”，观感割裂；容器变换让“设置行 → 整页”连续，符合 Material 3 Expressive 的动效语言。
### 2.1 组件关系

```mermaid
flowchart TB
    subgraph UI["Compose UI"]
        RES["解析页 ResolveScreen"]
        DLS["下载页 DownloadScreen"]
        SET["设置 / 主题 / 关于"]
        LANP["局域网 LanScreen"]
    end
    subgraph VM["ViewModels"]
        RVM["ResolveViewModel"]
        DVM["DownloadViewModel"]
        BVM["BookmarkViewModel"]
    end
    subgraph DATA["data 层"]
        NET["network: 各平台解析器 / HttpClients"]
        SNIFF["WebVideoSniffer（隐藏 WebView）"]
        DL["DownloadManager"]
        CH["ChunkDownloader（Range 分片）"]
        HLS["HlsDownloader（m3u8 + AES-128）"]
        LANS["LanShare"]
        DISC["LanDiscovery（UDP 45454）"]
        HTTP["LanHttpServer（NanoHTTPD）"]
        ROOM[("Room: 任务 / 收藏")]
        PREFS[("SharedPreferences")]
    end
    SVC["DownloadService（前台保活 + 通知）"]
    LSV["LanShareService（前台保活）"]

    RES --> RVM --> NET
    RES --> SNIFF
    DLS --> DVM --> DL
    DL --> CH
    DL --> HLS
    DL --> ROOM
    DL --> SVC
    LANP --> LANS
    LANS --> DISC
    LANS --> LSV
    LSV --> HTTP
    SET --> PREFS
    BVM --> ROOM
```

### 2.2 局域网一次发送的时序

```mermaid
sequenceDiagram
    participant A as 手机 A（发送）
    participant D as UDP 45454
    participant B as 手机 B（接收）
    participant S as LanHttpServer

    B->>D: 每 2s 广播 {alias, port, ver}
    A->>D: 监听广播
    D-->>A: 发现 B（9s 内有效）
    A->>S: POST /api/upload?name=&size=
    S-->>A: 200 {"ok":true}
    S->>B: 落到 Pictures/Movies/Download（MediaStore）
    B-->>A: 列表刷新 / 通知
```

### 2.3 HLS 下载流水线

```mermaid
flowchart LR
    P["m3u8（主列表）"] --> SEL["按 BANDWIDTH 选最高档"]
    SEL --> MED["媒体播放列表"]
    MED --> KEY{"有 #EXT-X-KEY?"}
    KEY -- "AES-128" --> K["取 key / IV"]
    KEY -- "无" --> SEG
    K --> SEG["6 路并发下载分片"]
    SEG --> DEC["按段解密（AES-CBC）"]
    DEC --> ORDER["按序号拼接"]
    SEG --> ORDER
    ORDER --> OUT["目标文件"]
```

---

## 3. 构建环境（可复现）

### 3.1 工具链

| 组件 | 版本/位置 |
|---|---|
| JDK | Microsoft OpenJDK 17.0.21.1（`tools/android-build/jdk-17.0.21.1+2`） |
| Android SDK | `C:\asdk`：platform-tools、platforms;android-36、build-tools;36.0.0 |
| Gradle | 9.0.0（wrapper） |
| AGP / Kotlin | 8.13.0 / 2.1.0（KSP 用于 Room） |
| 签名 | `keytool` 自签，keystore `keys/yunx-lite.jks`，alias `yunx` |

### 3.2 为什么项目在 `Y:` 盘

构建时 Gradle/JVM 子进程受沙箱限制，不能随便写工作区之外；于是：

- 把项目放在工作区内，用 `subst Y: <workspace>` 映射成短路径，绕开中文/空格路径；
- `TMP`/`TEMP` 指到 `Y:\tmp\sys-temp`，避免 Gradle 写系统临时目录被拒；
- Gradle user home 放工作区 `.gradle-home`。

### 3.3 网络与证书

构建机经过 SteamTools 的 MITM 代理，JDK 默认不信任其 CA，Gradle 下载依赖会 PKIX 失败。处理：

1. 导出代理 CA 到 `Y:\tmp\truststore.jks`；
2. `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=... -Djavax.net.ssl.trustStorePassword=changeit`；
3. Maven 走镜像（`YUNX_USE_MIRROR=true`）。

### 3.4 构建脚本

`tmp/build-yunx4.ps1` 做的事：

```powershell
$env:JAVA_HOME = "<jdk17>"
$env:JAVA_TOOL_OPTIONS = "-Djavax.net.ssl.trustStore=Y:\tmp\truststore.jks ..."
$env:TMP = "Y:\tmp\sys-temp"; $env:TEMP = $env:TMP
cd Y:\yunx-build\YunX
.\gradlew.bat <task> --no-daemon --stacktrace 2>&1 | Tee-Object -FilePath <log>
```

常用 task：

| task | 耗时 | 用途 |
|---|---|---|
| `compileReleaseKotlin` | ~1.5 min | 改完代码先做编译检查，不打包 |
| `assembleDebug` | ~1.5 min | 调试验证（签名不同，不能覆盖 release） |
| `assembleRelease` | ~4–4.5 min | 正式包（R8 + lintVital） |

### 3.5 签名与安装

```powershell
zipalign -f -p 4 app-release-unsigned.apk aligned.apk
apksigner sign --ks keys/yunx-lite.jks --ks-key-alias yunx `
  --ks-pass pass:yunx2026 --key-pass pass:yunx2026 `
  --out out/KuaiChuan-1.3.1.apk aligned.apk
adb install -r out/KuaiChuan-1.3.1.apk
```

注意：

- **release 与 debug 签名不同**，debug 包不能覆盖安装 release，只能先卸载（会丢数据），所以验证尽量用 release；
- 覆盖安装后 `POST_NOTIFICATIONS` 可能被系统重置，测试通知前用 `adb shell pm grant com.yunx.app.lite android.permission.POST_NOTIFICATIONS` 补授权。

---

## 4. 功能实现思路

### 4.1 界面精简

**问题**：官方版 4 个 Tab + 顶栏公告 + 每次冷启动安全弹窗，信息密度高。

**做法**：

1. `MainScreen` 底栏只保留 `MainTab.Resolve` 与 `MainTab.Download`；
2. 「账号」「设置」「局域网」「收藏」改为顶栏 `actions` 图标，二级页打开时变成返回箭头；
3. 删除公告入口、红点、启动公告弹窗；删除 `SafetyNoticeDialog()`；
4. 应用名与包名独立，避免和官方版混淆。

**取舍**：没有做“隐藏功能开关”，直接删——少一个入口比多一个设置更符合“简洁”。

### 4.2 局域网互传（App → App）

**需求**：同一 Wi-Fi 下两台装了本应用的设备互传文件，不经过浏览器、不输 IP。

**方案演进**：

| 方案 | 结果 |
|---|---|
| NsdManager（mDNS） | 失败：系统解析器 EOF，路由器不转发组播 |
| UDP 广播 45454 | 成功：每 2 秒广播 `{"alias","port","ver":1}`，9 秒过期 |

**接收端**：NanoHTTPD 起 HTTP 服务（端口 8080 起，占用则 +1）：

- `GET /api/info` → `{"alias":"...","version":"1.3.1"}`；
- `POST /api/upload?name=&size=` → 按 `Content-Length` 限流读取，落盘后返回 JSON。

坑：最初直接 `inputStream.read()` 到 EOF，HTTP keep-alive 下永远等不到 EOF，上传挂起。改成 `LimitedInput`（按长度读）后正常。

**发送端**：OkHttp POST 到对端，回调里累计字节，250ms 节流更新通知（“正在发送 42% · 文件名”）。

**落盘**：按媒体类型分目录（Pictures/Movies/Music/Download），Android Q+ 走 MediaStore，低版本回退文件路径。

**保活**：`LanShareService` 前台服务（`foregroundServiceType="dataSync"`），通知常驻，息屏不断。

**安全**：对端 IP 运行时才知道，`network_security_config.xml` 的 `base-config` 放开明文；这是必要取舍，其余请求仍 https。

### 4.3 下载管理

**仅 Wi-Fi 下载**

- `WifiOnlyGuard` 注册 `registerDefaultNetworkCallback`；
- 计量网络（metered）+ 开关开启 → 把 `status IN (0,1)` 的任务逐个 `pause()`；
- 回到非计量 → 只恢复“它自己暂停的”（内存/DB 记录 `autoPaused`），手动暂停的不动；
- 挂在 `YunXApp.onCreate`，进程启动即生效。

**搜索 / 筛选**

- 下载页批量栏加放大镜，展开 `OutlinedTextField` + 4 个 `FilterChip`；
- 状态用 `rememberSaveable`，切换 Tab 返回不丢；
- 过滤后空列表显示「没有匹配的任务」，而不是空白。

**通知栏暂停/继续**

- `DownloadService` 增加两个 action：`PAUSE_ALL` / `RESUME_ALL`；
- 前台通知 `addAction` 两个按钮，`PendingIntent.getService`；
- 暂停后前台通知会随服务停止消失，所以额外发一条普通通知「已暂停全部下载」，带「继续全部」，避免用户没有恢复入口；
- 新下载启动时取消这条通知，防止堆积。

**完成提示音 + 震动**

- `ToneGenerator(STREAM_NOTIFICATION)` + `Vibrator`，`VIBRATE` 权限；
- 开关在设置 → 通用，默认开；
- 在两条完成路径（内置下载器 / Gopeed 引擎）都挂钩子，避免漏。

### 4.4 任意网页视频嗅探

**目标**：给一个任意网页，自动找出可下载的视频地址。

**实现**：

1. `WebVideoSniffer.sniff(activity, url)`：
   - `WebView` 挂到 Activity（1×1、alpha=0），让页面脚本正常跑；
   - `WebViewClient.shouldInterceptRequest` 记录所有媒体请求 → 覆盖 JS 动态拼接的地址；
   - `onPageFinished` 注入 JS，扫 `<video>/<source>/performance.getEntriesByType('resource')` → 补上缓存命中/未走网络的地址；
   - 12 秒后收敛，按 `m3u8 > mp4 > 其他` 排序返回。
2. 正则识别扩展名 + 无扩展名特征（`mime=video`、`videoplayback`）。
3. 弹窗列出候选，点一条 → `DownloadManager.enqueue(url, name, headers)`。

**防盗链**：这是“有些网页视频下不下来”的头号原因。

- 嗅探时记录页面 URL 作 `Referer`，统一 UA；
- 页面 Cookie 只发给**同站**媒体地址，跨站 CDN 不带（避免泄露登录态）；
- 下载时把这组头带进 OkHttp 请求，403 消失。

**做不到的**（明确不装）：DRM、必须登录且服务端校验签名的站点、纯 `blob:` 的 MSE。

### 4.5 HLS 下载与 AES-128

**旧实现**：`HlsDownloader` 看到 `#EXT-X-KEY` 直接判失败。

**新实现**：

1. 解析媒体播放列表，主列表按 `BANDWIDTH` 选最高一档；
2. `#EXT-X-KEY:METHOD=AES-128` → 取 key（同源策略），记录每段的 key 与显式 IV；
3. 无显式 IV 时按规范用「媒体序号」16 字节大端；
4. 分片 **6 路并发**下载，AES 分片先解密到临时文件；
5. 按序拼接写目标文件（乱序写会得到坏文件）；
6. SAMPLE-AES 明确失败，不假装能下。

**为什么并发**：HLS 是一串小文件，串行时速度被单连接 RTT 和单连接限速钉死。实测局域网 400 MB 普通文件能到 44.2 MB/s，但串行 HLS 只有单连接速度。

### 4.6 系统壁纸

**需求**：主题与外观里新增「使用系统壁纸」，主界面和二级页都透出桌面壁纸。

**第一版（失败）**：`WallpaperManager.getDrawable()` 转 Bitmap 画在 Compose 背景。

- 在 MIUI/Android 16 上对第三方应用返回 `null`（logcat `YunX-WP: wallpaper=null`），壁纸不显示。

**第二版（成功）**：窗口级方案。

- `MainActivity.onCreate`：开关开启时 `window.addFlags(FLAG_SHOW_WALLPAPER)` + `window.setBackgroundDrawableResource(透明)`；
- Compose 根背景、Scaffold `containerColor` 在开启时设为透明；
- 页面底色统一走 `pageSurfaceColor()`（`ui/theme/PageSurface.kt`）：开启返回 `Color.Transparent`，关闭返回 `surface`；
- `WallpaperBackdrop` 再盖一层 82% surface 蒙版，保证文字可读；
- 切换开关时 `recreate()` 一次，让窗口标记立即生效。

**范围**：主界面 + 12 个二级页（设置、主题、关于、支持、收藏、局域网、下载引擎、下载设置、语言、链接唤起、网络与更新、多账号下载）。

**刻意不做**：卡片、弹窗、登录页、底部面板保持实色——透明后文字看不清，得不偿失。

### 4.7 开源信息页

- 关于页「开源仓库」改为 10 条清单，每条 `名称（许可证）+ 短地址`，点击开浏览器；
- 只列真正用到的：YunX、YunX-Desktop、Gopeed（引擎 jar）、NanoHTTPD、OkHttp、Compose/Room、Media3、Coil、Kotlin、Markwon；
- 技术栈标签同步补 `Gopeed 引擎`、`Markwon`。

### 4.8 品牌与图标

- 应用名 `KuaiChuan：快传`（`app_name`），引导页、关于页标题、副标题同步；
- 中文字符串里的「云析」统一改「快传」（24 处），崩溃报告/调试日志/收藏导出文件名同步；
- **存储目录 `云析简版` 不改**：改了会让已下载文件“消失”；
- 图标生成（Pillow）：
  - 方图裁剪 → 五档 mipmap（48/72/96/144/192）；
  - 圆形图标做椭圆遮罩；
  - 自适应图标前景 432×432，内容占中间 288（72dp 安全区）；
  - 背景改纯色 `#2B2B2B`，避免旧向量背景露出；
  - 应用内 `drawable/icon.png` 同步替换。

---

## 5. 关键取舍

| 取舍 | 选择 | 原因 |
|---|---|---|
| mDNS vs UDP | UDP 广播 | mDNS 在目标路由/系统上不可靠 |
| HTTP/2 vs 1.1（下载） | 1.1 | HTTP/2 每流 16MB 窗口，消费端慢时易 OOM（历史事故） |
| 线程数 | 默认 32，上限 512 | 网盘 CDN 按连接限速，多连接才快；迅雷锁 8 路 |
| HLS 并发度 | 6 | 兼顾速度与 CDN 容忍度 |
| 壁纸实现 | 窗口 flag | `WallpaperManager` 在部分 ROM 返回 null |
| 透明范围 | 只页面底色 | 卡片透明会看不清字 |
| 存储目录名 | 保留「云析简版」 | 兼容已有文件 |

---

## 6. 验证方法（可复现）

| 功能 | 验证方式 | 结果 |
|---|---|---|
| 局域网接收 | PC 模拟对端 POST `/api/upload` | 文件出现在 Download，列表同步 |
| 局域网发送 | PC 起 UDP 广播 + 接收服务 | 手机发现「PC-Test」，收到 166254 字节一致 |
| 仅 Wi-Fi | 下载中 `svc data enable` + `svc wifi disable` | 任务在 30MB 暂停；恢复 Wi-Fi 续传 |
| 通知栏暂停 | 下拉通知点「暂停全部」 | 任务暂停；补发「已暂停全部下载」 |
| 完成提示音 | 下载完成后听/感 | 有声+震动（设置可关） |
| 网页嗅探 | 本地页面含 `<video>` | 抓到 mp4，2.9MB 下载完成 |
| 防盗链 | 本地服务器强制校验 Referer | 带 Referer 200，不带 403 |
| AES HLS | 本地 3 段 AES-128（IV=序号） | 下载后 SHA-256 与明文一致 |
| HLS 并发 | 并发版重跑同一加密样本 | 哈希仍一致 |
| 速度 | 局域网 400MB 直连 | 44.2 MB/s ≈ 350 Mbps |
| 壁纸 | 开/关 + 重启 | 主界面与二级页透壁纸，字可读 |
| 改名/图标 | `aapt2 dump badging` | `application-label: KuaiChuan：快传` |

---

## 7. 常见问题排查

| 现象 | 原因 | 处理 |
|---|---|---|
| `no devices/emulators found` | USB 掉线/描述符枚举失败 | 换口换线、重开 USB 调试、或无线调试配对 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名不一致（debug vs release） | 用同签名包，或卸载重装 |
| 通知没有按钮 | `POST_NOTIFICATIONS` 未授权 | `pm grant` 或系统设置里开 |
| 壁纸不显示 | ROM 屏蔽 `getDrawable` | 已改用 `FLAG_SHOW_WALLPAPER` |
| 构建 PKIX 错误 | MITM CA 不受信 | 配 `JAVA_TOOL_OPTIONS` 信任库 |
| Gradle 写临时目录失败 | 沙箱限制 | `TMP`/`TEMP` 指到 `Y:\tmp\sys-temp` |

---

## 8. 发布与合规

- **AGPL-3.0**：再分发必须提供对应源码；`KuaiChuan-source.zip` 已排除 build/.gradle，保留 LICENSE 与署名；
- GitHub 上传尚未完成：本机无 git/gh，也拿不到浏览器登录态；需要 PAT（`Contents: Read and write`）或用户手工建仓后给地址；
- 改动的源码位置：`yunx-build/YunX`（相对工作区）。

---

## 9. 产物清单

| 文件 | 说明 |
|---|---|
| `KuaiChuan-1.3.1.apk` | 7.2 MB，`com.yunx.app.lite`，versionCode 15，SHA-256 `54555B50…0406C98` |
| `KuaiChuan-source.zip` | 6 MB，完整源码（AGPL-3.0） |
| `KuaiChuan-改动记录.md` | 按批次列改动 |
| `YunX-Lite-README.md` | 用户向功能说明与验证记录 |
| `screenshots/` | 19 张实机截图 |
