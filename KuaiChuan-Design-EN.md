# KuaiChuan: Fast Transfer — Build & Design Notes (English)

> A standalone Android APK built on top of the open-source [CYQawa/YunX](https://github.com/CYQawa/YunX) project (AGPL-3.0).
> App id `com.yunx.app.lite`, display name **KuaiChuan：快传**.
> Companion docs: `KuaiChuan-构建与设计.md` (Chinese, full), `KuaiChuan-改动记录.md` (changelog).

---

## 1. Goals & Constraints

1. **Coexist with the official app** — different application id and signing key; never install over `com.yunx.app`.
2. **Keep the UI minimal** — only two bottom tabs (Resolve / Download); everything else lives behind top-bar icons.
3. **Verify on a real device** — every feature ships with a reproducible test, not a guess.
4. **AGPL-3.0 compliance** — source and attribution stay available when redistributed.
5. **Reproducible builds** — toolchain, signing and paths captured in scripts.

## 2. Architecture

```mermaid
flowchart TB
    subgraph UI["Compose UI"]
        RES["ResolveScreen"]
        DLS["DownloadScreen"]
        SET["Settings / Theme / About"]
        LANP["LanScreen"]
    end
    subgraph VM["ViewModels"]
        RVM["ResolveViewModel"]
        DVM["DownloadViewModel"]
        BVM["BookmarkViewModel"]
    end
    subgraph DATA["data layer"]
        NET["network: platform parsers / HttpClients"]
        SNIFF["WebVideoSniffer (hidden WebView)"]
        DL["DownloadManager"]
        CH["ChunkDownloader (Range)"]
        HLS["HlsDownloader (m3u8 + AES-128)"]
        LANS["LanShare"]
        DISC["LanDiscovery (UDP 45454)"]
        HTTP["LanHttpServer (NanoHTTPD)"]
        ROOM[("Room: tasks / bookmarks")]
        PREFS[("SharedPreferences")]
    end
    SVC["DownloadService (foreground)"]
    LSV["LanShareService (foreground)"]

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

The shell (`MainScreen`) is a `SharedTransitionLayout`: the main tabs stay mounted, secondary pages are rendered through `OverlayPage` with `sharedBounds`, so tapping a settings row morphs it into the full page (Material 3 Expressive motion) instead of a hard navigation switch.

## 3. Build Environment

| Item | Value |
|---|---|
| JDK | Microsoft OpenJDK 17.0.21.1 |
| SDK | `C:\asdk` — platform-tools, platforms;android-36, build-tools;36.0.0 |
| Gradle / AGP / Kotlin | 9.0.0 / 8.13.0 / 2.1.0 |
| Signing | self-signed keystore `keys/yunx-lite.jks`, alias `yunx` |

Project lives on a `subst Y:` drive mapped to the workspace (short path, avoids spaces/Chinese chars), with `TMP`/`TEMP` redirected to `Y:\tmp\sys-temp` and Gradle user home inside the workspace — the build sandbox forbids writes outside it.

A MITM proxy on the build machine required exporting its CA to a truststore and passing `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=...`.

```powershell
# compile check (~1.5 min)
tmp\build-yunx4.ps1 -Task compileReleaseKotlin -Log Y:\build.log
# release build (~4 min)
tmp\build-yunx4.ps1 -Task assembleRelease -Log Y:\build-r.log

zipalign -f -p 4 app-release-unsigned.apk aligned.apk
apksigner sign --ks keys\yunx-lite.jks --ks-key-alias yunx `
  --ks-pass pass:yunx2026 --key-pass pass:yunx2026 `
  --out KuaiChuan-1.3.1.apk aligned.apk
adb install -r KuaiChuan-1.3.1.apk
```

Note: debug and release use different keys, so a debug APK cannot be installed over a release one.

## 4. Feature Implementation

### 4.1 Minimal UI

Bottom navigation reduced to two tabs; Account / Settings / LAN / Bookmarks moved to top-bar actions (they become a back arrow on secondary pages). Announcement banner, unread badge, cold-start announcement dialog and the safety-notice dialog were removed outright.

### 4.2 LAN transfer (app → app)

- **Discovery**: NsdManager/mDNS did not work on the target router (system parser EOF), so devices broadcast JSON `{"alias","port","ver":1}` over **UDP 45454** every 2 s; entries expire after 9 s.
- **Receiver**: NanoHTTPD with only `GET /api/info` and `POST /api/upload`. Uploads must be read **by `Content-Length`** — reading to EOF hangs on keep-alive connections (that was a real bug).
- **Sender**: OkHttp POST with byte-level progress, throttled to 250 ms for notifications.
- **Storage**: media-aware destinations (Pictures / Movies / Music / Download), MediaStore on Android Q+, file path otherwise.
- **Keep-alive**: `LanShareService` foreground service (`dataSync`), port starting at 8080 and auto-incrementing.
- **Cleartext**: `network_security_config.xml` allows cleartext in `base-config` because peer IPs are only known at runtime.

```mermaid
sequenceDiagram
    participant A as Phone A (sender)
    participant D as UDP 45454
    participant B as Phone B (receiver)
    participant S as LanHttpServer

    B->>D: broadcast {alias, port, ver} every 2s
    A->>D: listen
    D-->>A: peer discovered (valid 9s)
    A->>S: POST /api/upload?name=&size=
    S-->>A: 200 {"ok":true}
    S->>B: save to Pictures/Movies/Download via MediaStore
```

### 4.3 Download management

- **Wi-Fi only**: `WifiOnlyGuard` registers a default-network callback; on a metered network it pauses active tasks, and on unmetered it resumes only the tasks it paused itself.
- **Search & filter**: magnifier in the batch bar; filename search plus All / Active / Done / Failed chips, persisted across tab switches.
- **Notification actions**: the foreground notification exposes Pause-all / Resume-all. Because the foreground notification disappears when the service stops, a follow-up “All downloads paused” notification keeps a Resume action available.
- **Completion alert**: `ToneGenerator` + `Vibrator`, toggle in Settings, hooked on both the built-in downloader and the Gopeed engine completion paths.

### 4.4 Generic web-video sniffer

`WebVideoSniffer` attaches a 1×1 transparent `WebView`, records media requests in `shouldInterceptRequest`, then runs a JS pass over `<video>/<source>` and `performance.getEntriesByType('resource')`. It recognises `mp4 / m3u8 / flv / webm / m4v / mov / ts` plus extension-less patterns such as `?mime=video…` and `/videoplayback`.

**Anti-hotlink fix**: the page URL is sent as `Referer` with a desktop UA; page cookies are forwarded **only to same-host** media URLs. Those headers are passed into `enqueue`, which removes most 403s.

### 4.5 HLS + AES-128

- Master playlists now pick the highest `BANDWIDTH` variant (previously the first, often the worst).
- `#EXT-X-KEY:METHOD=AES-128` is supported: fetch the key, use the explicit `IV` or the media-sequence big-endian IV, decrypt with AES-CBC.
- Segments download with **6-way concurrency** and are concatenated strictly in order.
- SAMPLE-AES / DRM variants fail explicitly rather than producing garbage.

```mermaid
flowchart LR
    P["master.m3u8"] --> SEL["pick highest BANDWIDTH"]
    SEL --> MED["media playlist"]
    MED --> KEY{"#EXT-X-KEY?"}
    KEY -- "AES-128" --> K["fetch key / IV"]
    KEY -- "none" --> SEG
    K --> SEG["6 concurrent segment fetches"]
    SEG --> DEC["AES-CBC decrypt"]
    DEC --> ORDER["ordered concat"]
    SEG --> ORDER
    ORDER --> OUT["output file"]
```

### 4.6 System wallpaper

`WallpaperManager.getDrawable()` returns `null` to third-party apps on MIUI/Android 16 (logcat `YunX-WP: wallpaper=null`). The working approach is window-level:

- `FLAG_SHOW_WALLPAPER` plus a transparent window background in `MainActivity.onCreate`;
- Compose root and Scaffold containers become transparent when enabled;
- all page-level containers use `pageSurfaceColor()` (`ui/theme/PageSurface.kt`);
- a 82% surface scrim keeps text readable;
- toggling recreates the activity so the window flag applies immediately.

Cards, dialogs, login screens and bottom sheets deliberately stay opaque.

### 4.7 Open-source credits, branding, icon

- About page lists ten repositories with licenses; tech tags include Gopeed and Markwon.
- App renamed to KuaiChuan：快传; all Chinese UI strings switched from 云析 to 快传; the storage folder name was intentionally left unchanged so existing downloads stay put.
- Icons generated with Pillow: five mipmap sizes, round variants, and an adaptive foreground on a 432 px canvas with the artwork inside the 72 dp safe zone; background switched to solid `#2B2B2B`.

## 5. Trade-offs

| Decision | Choice | Why |
|---|---|---|
| mDNS vs UDP | UDP broadcast | mDNS unreliable on target routers |
| HTTP/2 vs 1.1 for downloads | HTTP/1.1 | HTTP/2 per-stream window caused OOM in the past |
| Threads | 32 default, 512 max | CDN throttles per connection; Xunlei capped at 8 |
| HLS concurrency | 6 | Speed vs CDN tolerance |
| Wallpaper | window flag | `WallpaperManager` returns null on some ROMs |
| Transparency scope | page background only | transparent cards hurt readability |
| Storage folder | keep 云析简版 | existing files would “disappear” |

## 6. Verification Highlights

- LAN receive/send tested with a PC peer (166,254-byte file, size match).
- Wi-Fi-only: task paused at 30 MB on mobile data, resumed on Wi-Fi (`metered, pause 3` / `wifi back, resume 3`).
- AES-128 HLS fixture: downloaded file SHA-256 equals the plaintext fixture `f937af4b…8f58da`.
- LAN speed: 400 MB over Wi-Fi at **44.2 MB/s ≈ 350 Mbps**.
- Label verified with `aapt2 dump badging` → `application-label: KuaiChuan：快传`.

## 7. Known Limits

DRM (Widevine / SAMPLE-AES), login-and-signature-protected sites, and pure `blob:` MSE playback cannot be downloaded. Xunlei keeps an 8-connection cap.

## 8. Artifacts

| File | Notes |
|---|---|
| `KuaiChuan-1.3.1.apk` | 7.2 MB, versionCode 15, SHA-256 `54555B50…0406C98` |
| `KuaiChuan-source.zip` | full source, AGPL-3.0 |
| `KuaiChuan-改动记录.md` | changelog |
| `KuaiChuan-构建与设计.md` | full Chinese design doc |
| `screenshots/` | 19 on-device screenshots |
