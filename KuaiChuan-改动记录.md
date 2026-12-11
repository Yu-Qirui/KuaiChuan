# KuaiChuan：快传 — 改动记录

> 基于 [CYQawa/YunX](https://github.com/CYQawa/YunX)（AGPL-3.0）改造的独立安装包。
> 包名 `com.yunx.app.lite`，可与官方版 `com.yunx.app` 共存。
> 记录截止：2026-12-12 05:35（Asia/Shanghai）。

---

## 一、基础改造（第一批）

| 项 | 改动 |
|---|---|
| 应用身份 | 新建独立包名 `com.yunx.app.lite`，签名独立（自签名 `CN=YunX Lite`），应用名最初为「云析简版」 |
| 底部导航 | 从 4 个 Tab 精简为 2 个：解析 / 下载 |
| 顶栏 | 「账号 / 设置」收进右上角图标；后加入「局域网」「收藏」入口，进入二级页后变返回箭头 |
| 启动弹窗 | 移除顶栏公告入口与未读红点；启动公告弹窗置空；移除首次启动的「安全提示」弹窗 |
| 构建 | AGP 8.13 / Gradle 9.0.0 / Kotlin 2.1.0 / compileSdk 36 / minSdk 24 / targetSdk 34；显式 `buildToolsVersion = "36.0.0"` |

## 二、局域网互传（App 到 App，不走浏览器）

- **设备发现**：先试系统 NsdManager（mDNS）失败（系统解析器 EOF、路由器不转发），改为 **UDP 广播 45454**，JSON `{"alias","port","ver":1}`，每 2 秒广播、9 秒过期。
- **接收端**：内置 [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) 2.3.1（BSD-3-Clause），只暴露 `GET /api/info` 与 `POST /api/upload`；上传按 `Content-Length` 限流读取（早期读到 EOF 会卡死）。
- **发送端**：OkHttp POST 到对方 `http://IP:端口/api/upload`，带字节级进度（250ms 节流，通知栏显示「正在发送 N%」）。
- **落盘**：按媒体类型进 `Pictures/Movies/Music`，其余进 `Download/云析简版`；Android Q+ 走 MediaStore，低版本回退文件路径。
- **保活**：`LanShareService` 前台服务（`dataSync`），端口从 8080 起自动避开占用。
- **明文**：`network_security_config.xml` 放开 `base-config` 明文（对端 IP 运行时才知道），其余请求仍 https。

## 三、下载管理

- **仅 Wi-Fi 下载**：监听默认网络，蜂窝时暂停在跑任务、回 Wi-Fi 自动续传；只恢复它自己暂停的，手动暂停的不动。设置 → 通用。
- **任务搜索 / 状态筛选**：下载页批量栏放大镜，按文件名搜 + 「全部 / 进行中 / 已完成 / 失败」筛选。
- **通知栏快捷操作**：下载通知带「暂停全部 / 继续全部」；暂停后补一条「已暂停全部下载」通知，点「继续全部」接着下。
- **完成提示音 + 震动**：`ToneGenerator` + `Vibrator`，设置可关（默认开）。

## 四、任意网页视频嗅探

- 解析页输入任意网址后出现「网页嗅探（任意网页找视频）」：1×1 隐藏 WebView 加载页面，`shouldInterceptRequest` 记媒体请求 + 页面加载后扫 `<video>/<source>/performance`。
- 识别 `mp4 / m3u8 / flv / webm / m4v / mov / ts`，另外认无扩展名的 `?mime=video…`、`?format=…`、`/videoplayback`。
- **防盗链修复**：嗅探时带 `Referer`（页面地址）+ 统一 UA；页面 Cookie 只发给同站媒体，跨站 CDN 不带。下载时把这组头一并入队，解决 403。
- **AES-128 HLS 支持**：解析 `#EXT-X-KEY:METHOD=AES-128`，取 key、按规范用媒体序号或显式 IV 做 AES-CBC 解密；SAMPLE-AES 等 DRM 变体明确失败。
- 主播放列表改挑 `BANDWIDTH` 最高一档（原来取第一条，常是最糊的）。
- HLS 允许 http（小站/局域网常见），凭据仍只在同源携带。

## 五、速度优化

- **HLS 分片并发**：原来逐条串行（被单连接 RTT/限速钉死），改为 **6 路并发**、按序号落盘，AES 解密在各分片完成后进行。
- 下载连接池空闲连接 8 → 32，减少反复建连。
- 实测：局域网直连 PC 下 400 MB 文件 **44.2 MB/s ≈ 350 Mbps**，跑满手机 Wi-Fi；加密 HLS 并发下载后 SHA-256 与明文一致。
- 迅雷仍锁 8 路 Range（其 CDN 特性），其余平台按设置线程数（默认 32，最高 512）。

## 六、文案 / 关于页 / 开源信息

- 启动引导首屏重写：标签「10 大网盘 / 7 大视频平台 / 分片下载 / 局域网互传」；底部 QQ 群胶囊删除。
- 关于页简介重写为「解析、下载、局域网互传」三件事（后改为平铺直叙，不再说“三件事”）；功能特性补「局域网互传」「下载管理」。
- 技术栈标签补 `NanoHTTPD`、`Kotlin Coroutines`、`MediaStore`、`Gopeed 引擎`、`Markwon`。
- **开源仓库列表**重做为 10 条、带许可证：YunX / YunX-Desktop / Gopeed / NanoHTTPD / OkHttp / Compose+Room / Media3 / Coil / Kotlin / Markwon。
- 设置与引导页的 **QQ 交流群入口全部删除**。
- 赞赏码换成「缘渗」单张（不再左右滑动两张），免费说明改为「此软件完全免费开源」。

## 七、主题与外观

- 新增「**使用系统壁纸**」：开启后窗口透出桌面壁纸，上盖 82% 主题蒙版保证可读。
- 实现踩坑：`WallpaperManager.getDrawable()` 在 MIUI/Android 16 对第三方应用返回 `null`（logcat `YunX-WP: wallpaper=null`），改用窗口级 `FLAG_SHOW_WALLPAPER` + 透明窗口背景，由系统合成，不依赖读壁纸权限。
- 壁纸从主界面铺到二级页：设置、主题、关于、支持、收藏、局域网、下载引擎、下载设置、语言、链接唤起、网络与更新、多账号下载；统一走 `ui/theme/PageSurface.kt` 的 `pageSurfaceColor()`。
- 卡片、弹窗、登录页、底部面板**刻意保持实色**（透明会看不清字）。

## 八、品牌收尾

- 应用名 → **KuaiChuan：快传**（`aapt2 dump badging` 确认 `application-label`）。
- 图标替换为新图：自适应图标前景（108dp 画布、72dp 安全区）、五档 mipmap、圆形图标，应用内关于/引导页图标同步。
- 设置页「关于云析」→「关于快传」；关于页大标题「云析」→「快传」，副标题 `YunX · v…` → `KuaiChuan · v…`。
- 全部中文字符串「云析」→「快传」（24 处）；崩溃报告、调试日志、收藏导出文件名同步。
- 设置页「GitHub 仓库」入口整行删除；关于页的开源仓库列表保留（署名与协议要求）。
- 存储目录名 `云析简版` 保持不变（避免已有文件“消失”）。

---

## 关键踩坑记录

| 问题 | 结论 |
|---|---|
| mDNS 发现不到对端 | 系统 mdns 解析 EOF，改 UDP 广播 |
| NanoHTTPD 上传挂起 | 必须按 `Content-Length` 读，不能读到 EOF |
| 局域网明文被拦 | `cleartextTrafficPermitted="true"` |
| HLS 播不了 | 含 `#EXT-X-KEY` 直接判失败 → 已实现 AES-128 |
| 网页视频 403 | 缺 Referer/Cookie → 已随嗅探带上 |
| 下载慢 | HLS 串行 → 改 6 路并发 |
| 壁纸取不到 | MIUI 返回 null → 改窗口 `FLAG_SHOW_WALLPAPER` |
| OkHttp HTTP/2 OOM | 下载客户端固定 HTTP/1.1（历史修复，保留） |

## 已知限制

- DRM（Widevine / SAMPLE-AES）、必须登录且服务端校验签名的站点、纯 `blob:` MSE 播放，这三类无法直接下载。
- 迅雷网盘单文件并发锁 8 路。
- AGPL-3.0：再分发需保留源码与协议（源码在 `KuaiChuan-source.zip`）。

## 构建与产物

- 签名：`keytool` 自签 keystore，alias `yunx`；`zipalign -p 4` 后 `apksigner sign`。
- 产物：`KuaiChuan-1.3.1.apk`（7.2 MB，`com.yunx.app.lite`，versionCode 15）。
- 源码：`KuaiChuan-source.zip`（6 MB，排除 build/.gradle）。
- 当前 APK SHA-256：`54555B502932E2C1BEC3BA030B8EE8638FC39E6EFFBEC1C31884ED3F00406C98`。
