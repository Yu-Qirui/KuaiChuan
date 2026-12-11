/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunx.app.data.network.video

import android.annotation.SuppressLint
import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 通用网页视频嗅探：给一个任意网页地址，抓出页面里的 mp4 / m3u8 媒体地址。
 *
 * 为什么用 WebView：媒体地址大多由页面脚本在运行时拼出来，纯 HTTP 请求拿到的 HTML 里没有。
 * 这里把 WebView 挂到 Activity 上（1×1、全透明），一边让页面正常跑，一边在
 * [WebViewClient.shouldInterceptRequest] 里记录所有媒体请求；页面加载完再跑一段 JS 扫
 * `<video>/<source>` 与 `performance` 资源，补上被缓存、没走网络的地址。
 *
 * 抓不到的情况（属于预期，不是 bug）：DRM 加密流、需要登录/会员才能出流的页面、
 * 以及纯 `blob:` 的 MSE 播放 —— 这些地址离开页面就无法直接下载。
 */
object WebVideoSniffer {

    /** 一条候选媒体地址；[headers] 是下载时要带上的防盗链头（Referer/UA/Cookie） */
    data class Hit(val url: String, val kind: String, val headers: Map<String, String> = emptyMap())

    private val MEDIA_EXT = Regex(
        """\.(m3u8|mp4|flv|webm|m4v|mov|ts)([?#].*)?$""",
        RegexOption.IGNORE_CASE
    )

    /** 没有扩展名、但明显是视频的地址（Google Video 的 /videoplayback、带 mime=video 的查询） */
    private val MEDIA_HINT = Regex(
        """([?&](mime|format|type)=video)|(/videoplayback)""",
        RegexOption.IGNORE_CASE
    )

    private const val COLLECT_JS = """
        (function(){
          var out = [];
          try {
            document.querySelectorAll('video,source').forEach(function(e){
              if (e.src) out.push(e.src);
              if (e.currentSrc) out.push(e.currentSrc);
            });
            performance.getEntriesByType('resource').forEach(function(r){
              if (/\.(m3u8|mp4|flv|webm|m4v|mov|ts)([?#]|$)/i.test(r.name)) out.push(r.name);
            });
          } catch (e) {}
          return out;
        })()
    """

    /**
     * 打开 [pageUrl] 嗅探媒体地址，最多等 [timeoutMs] 毫秒。
     * 必须在主线程调用（内部已切到 Main）。
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniff(
        activity: Activity,
        pageUrl: String,
        timeoutMs: Long = 12_000L
    ): List<Hit> = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        val found = LinkedHashMap<String, Hit>()
        var finished = false

        fun collect(raw: String?) {
            val url = raw?.trim().orEmpty()
            if (url.length < 12) return
            if (url.startsWith("data:") || url.startsWith("blob:")) return
            val ext = MEDIA_EXT.find(url)?.groupValues?.get(1)?.lowercase()
            if (ext == null && !MEDIA_HINT.containsMatchIn(url)) return
            if (found.containsKey(url)) return
            found[url] = Hit(url, ext ?: "mp4")
        }

        // 页面自己的 Cookie 只发给同站的媒体地址；跨站 CDN 只带 Referer/UA，避免把登录态送给第三方
        val pageHost = runCatching { Uri.parse(pageUrl).host }.getOrNull()
        val cookies = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
        fun headersFor(url: String): Map<String, String> {
            val host = runCatching { Uri.parse(url).host }.getOrNull()
            return buildMap {
                put("Referer", pageUrl)
                put(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                if (!cookies.isNullOrBlank() && host != null && host == pageHost) {
                    put("Cookie", cookies)
                }
            }
        }

        val webView = WebView(activity)
        fun finish() {
            if (finished) return
            finished = true
            runCatching {
                webView.stopLoading()
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
            val hits = found.values.map { it.copy(headers = headersFor(it.url)) }.sortedWith(
                compareBy<Hit>(
                    { when (it.kind) { "m3u8" -> 0; "mp4" -> 1; else -> 2 } },
                    { it.url.length }
                )
            )
            if (cont.isActive) cont.resume(hits)
        }

        try {
            activity.addContentView(webView, ViewGroup.LayoutParams(1, 1))
            webView.alpha = 0f
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    collect(request?.url?.toString())
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    runCatching {
                        view?.evaluateJavascript(COLLECT_JS) { result ->
                            // evaluateJavascript 返回 JSON 数组字符串
                            Regex(""""(.*?)"""").findAll(result).forEach { m ->
                                collect(m.groupValues[1].replace("\\/", "/"))
                            }
                        }
                    }
                }
            }
            webView.loadUrl(pageUrl)
            main.postDelayed({ finish() }, timeoutMs)
        } catch (t: Throwable) {
            finish()
        }
    }
}
