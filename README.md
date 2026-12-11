# KuaiChuan：快传

一个简洁的 Android 下载工具：**解析网盘/视频分享链接 → 高速下载 → 同一 Wi-Fi 下直接传给另一台设备**。

基于开源项目 [CYQawa/YunX](https://github.com/CYQawa/YunX)（AGPL-3.0）改造，包名 `com.yunx.app.lite`，可与官方版共存。

![主界面](docs/screenshots/01-resolve.png)

## 功能

- **网盘解析**：夸克 / UC / 迅雷 / 百度 / 139 / 123 / 115 / 光鸭 / 蓝奏云（含优享版），支持浏览、转存、直链下载
- **视频解析**：抖音、快手、微博、AcFun、小红书、哔哩哔哩、Pixiv
- **网页嗅探**：任意网址，自动找出页面里的 `mp4` / `m3u8` 并下载（支持 AES-128 加密 HLS）
- **高速下载**：多线程分片、断点续传、限速、仅 Wi-Fi 下载、任务搜索筛选、完成提示音、通知栏暂停/继续
- **局域网互传**：同一 Wi-Fi 自动发现装了本应用的设备，点一下直接传，不经过云端
- **在线预览**：图片 / 视频 / 音频，B 站高清自动合轨
- **收藏与备份**：收藏链接导出/导入 JSON，认证信息加密备份

## 界面

| 解析 | 下载 | 局域网 |
|---|---|---|
| ![](docs/screenshots/01-resolve.png) | ![](docs/screenshots/02-download.png) | ![](docs/screenshots/05-lan.png) |

| 网页嗅探 | 系统壁纸 | 关于 |
|---|---|---|
| ![](docs/screenshots/13-web-sniff.png) | ![](docs/screenshots/15-wallpaper.png) | ![](docs/screenshots/19-about-kuaichuan.png) |

更多截图见 [`docs/screenshots/`](docs/screenshots/)。

## 安装

到 [Releases](https://github.com/Yu-Qirui/KuaiChuan/releases) 下载 `KuaiChuan-1.3.1.apk`，允许「安装未知来源应用」后安装。要求 Android 7.0+（API 24）。

## 文档

- [项目介绍](KuaiChuan-介绍.md)
- [改动记录](KuaiChuan-改动记录.md) — 相对上游改了什么
- [构建与设计](KuaiChuan-构建与设计.md) — 架构、实现思路、踩坑（含 Mermaid 图）
- [Build & Design (English)](KuaiChuan-Design-EN.md)

## 构建

```bash
# JDK 17 + Android SDK 36
./gradlew assembleRelease
zipalign -p 4 app-release-unsigned.apk aligned.apk
apksigner sign --ks your.jks --out KuaiChuan-1.3.1.apk aligned.apk
```

细节见 [构建与设计](KuaiChuan-构建与设计.md)。

## 协议与致谢

本项目基于 **GNU AGPL-3.0** 开源，再分发请保留源码与协议。

感谢 [CYQawa/YunX](https://github.com/CYQawa/YunX) 的作者与贡献者，以及
[Gopeed](https://github.com/GopeedLab/gopeed) · [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) ·
[OkHttp](https://github.com/square/okhttp) · [Jetpack Compose](https://github.com/androidx/androidx) ·
[Room](https://github.com/androidx/androidx) · [Media3](https://github.com/androidx/media) ·
[Coil](https://github.com/coil-kt/coil) · [Kotlin](https://github.com/JetBrains/kotlin) ·
[Markwon](https://github.com/noties/Markwon)

> 本应用仅供个人学习与技术交流使用；下载内容的版权归原作者所有。