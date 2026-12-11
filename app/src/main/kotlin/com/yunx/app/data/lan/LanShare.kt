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

package com.yunx.app.data.lan

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 局域网互传（App 对 App）的进程内状态：开关、附近设备、收到的文件、发送进度。
 *
 * 传输走 HTTP：发送方把文件 POST 到对方 [LanHttpServer] 的 /api/upload，
 * 设备发现交给 [LanDiscovery]（NsdManager），不需要手动填 IP，也不经过浏览器。
 */
object LanShare {

    data class Peer(
        val id: String,
        val name: String,
        val host: String,
        val port: Int
    )

    data class ReceivedFile(
        val name: String,
        val size: Long,
        val uri: Uri?,
        val time: Long = System.currentTimeMillis()
    )

    data class UiState(
        val running: Boolean = false,
        val alias: String = "",
        val peers: List<Peer> = emptyList(),
        val received: List<ReceivedFile> = emptyList(),
        /** 发送中的提示文案，null = 空闲 */
        val sending: String? = null
    )

    const val RECEIVE_DIR = "云析简版"

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var server: LanHttpServer? = null
    private var discovery: LanDiscovery? = null
    private var port = 0

    @Volatile
    var appContext: Context? = null
        private set

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.MINUTES)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun start(context: Context): Boolean {
        if (server != null) return true
        val app = context.applicationContext
        attach(app)
        val ip = localIpv4Blocking() ?: return false
        val alias = deviceAlias()

        for (candidate in 8080..8090) {
            val s = LanHttpServer(candidate, app)
            try {
                s.start(5000, true)
            } catch (t: Throwable) {
                s.stop()
                continue
            }
            server = s
            port = candidate
            break
        }
        val started = server != null
        if (!started) return false

        _state.update { it.copy(running = true, alias = alias) }
        discovery = LanDiscovery(app, alias, port) { peers ->
            _state.update { it.copy(peers = peers) }
        }.also { it.start() }
        ContextCompat.startForegroundService(app, Intent(app, LanShareService::class.java))
        return true
    }

    fun stop(context: Context) {
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        port = 0
        _state.update { it.copy(running = false, peers = emptyList(), sending = null) }
        context.applicationContext.stopService(Intent(context.applicationContext, LanShareService::class.java))
    }

    /** 服务被系统回收时的兜底 */
    fun stopFromService() {
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        port = 0
        _state.update { it.copy(running = false, peers = emptyList(), sending = null) }
    }

    /**
     * 把选中的文件依次发给 [peer]。每传完一个更新一次提示，返回成功个数。
     * 失败不抛异常，由调用方看返回值提示。
     */
    suspend fun send(context: Context, peer: Peer, uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        var ok = 0
        Log.i(TAG, "send start peer=${peer.host}:${peer.port} files=${uris.size}")
        // 总字节数用于百分比；取不到大小的文件按 0 算，进度条退化成文字
        val totalBytes = uris.sumOf { sizeOf(context, it).coerceAtLeast(0L) }
        var sentBytes = 0L
        var lastUpdate = 0L
        uris.forEachIndexed { index, uri ->
            val name = displayName(context, uri)
            if (name == null) {
                Log.w(TAG, "send skip: no display name for $uri")
                return@forEachIndexed
            }
            val size = sizeOf(context, uri)
            Log.i(TAG, "send $name size=$size")
            _state.update { it.copy(sending = "正在发送 ${index + 1}/${uris.size}：$name") }
            val body = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
                override fun contentLength() = size
                override fun writeTo(sink: BufferedSink) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            sink.write(buffer, 0, read)
                            sentBytes += read
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 250) {
                                lastUpdate = now
                                val text = if (totalBytes > 0) {
                                    "正在发送 ${sentBytes * 100 / totalBytes}% · $name"
                                } else {
                                    "正在发送 · $name"
                                }
                                _state.update { it.copy(sending = text) }
                            }
                        }
                    }
                }
            }
            val url = "http://${peer.host}:${peer.port}/api/upload?name=" + Uri.encode(name) + "&size=" + size
            val request = Request.Builder().url(url).post(body).build()
            val success = runCatching {
                http.newCall(request).execute().use { resp ->
                    Log.i(TAG, "send $name -> ${resp.code}")
                    resp.isSuccessful
                }
            }.onFailure { Log.e(TAG, "send $name failed", it) }.getOrDefault(false)
            if (success) ok++
        }
        _state.update { it.copy(sending = null) }
        Log.i(TAG, "send done ok=$ok/${uris.size}")
        ok
    }

    /** 收到对方发来的文件：写进「下载/云析简版」，并刷新列表 */
    fun receive(name: String, input: InputStream, length: Long): Boolean {
        val safeName = sanitize(name)
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(safeName, input)
        } else {
            saveToLegacyDir(safeName, input)
        }
        if (uri == null) {
            Log.e(TAG, "receive failed: $safeName")
            return false
        }
        val item = ReceivedFile(safeName, length.coerceAtLeast(0), uri)
        _state.update { it.copy(received = (listOf(item) + it.received).take(20)) }
        return true
    }

    private fun saveToMediaStore(name: String, input: InputStream): Uri? {
        val resolver = appContext?.contentResolver ?: return null
        val target = mediaTarget(name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, target.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(target.collection, values) ?: return null
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("openOutputStream null")
            out.use { input.copyTo(it, 128 * 1024) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (t: Throwable) {
            Log.e(TAG, "save failed: $name", t)
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * 按扩展名决定落哪儿：图片进相册、视频进图库、音频进音乐、其余进下载。
     * 这样对方发来的照片直接在系统相册里能看到，不用去文件管理器翻。
     */
    private fun mediaTarget(name: String): MediaTarget {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
        val videoExt = setOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v", "ts")
        val audioExt = setOf("mp3", "flac", "m4a", "wav", "ogg", "aac", "opus")
        return when (ext) {
            in imageExt -> MediaTarget(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES + "/" + RECEIVE_DIR,
                if (ext == "png") "image/png" else if (ext == "gif") "image/gif" else if (ext == "webp") "image/webp" else "image/jpeg"
            )
            in videoExt -> MediaTarget(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_MOVIES + "/" + RECEIVE_DIR,
                if (ext == "mkv") "video/x-matroska" else if (ext == "webm") "video/webm" else "video/mp4"
            )
            in audioExt -> MediaTarget(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_MUSIC + "/" + RECEIVE_DIR,
                if (ext == "mp3") "audio/mpeg" else "audio/*"
            )
            else -> MediaTarget(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_DOWNLOADS + "/" + RECEIVE_DIR,
                "application/octet-stream"
            )
        }
    }

    private data class MediaTarget(val collection: Uri, val relativePath: String, val mime: String)

    private fun saveToLegacyDir(name: String, input: InputStream): Uri? {
        val ctx = appContext ?: return null
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), RECEIVE_DIR)
        return try {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            file.outputStream().use { input.copyTo(it, 128 * 1024) }
            Uri.fromFile(file)
        } catch (t: Throwable) {
            val fallback = File(ctx.getExternalFilesDir(null), RECEIVE_DIR)
            if (!fallback.exists()) fallback.mkdirs()
            runCatching {
                val f = File(fallback, name)
                f.outputStream().use { input.copyTo(it, 128 * 1024) }
                Uri.fromFile(f)
            }.getOrNull()
        }
    }

    private fun sanitize(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
        return cleaned.ifBlank { "file_" + SimpleDateFormat("HHmmss", Locale.US).format(Date()) }
    }

    private fun deviceAlias(): String {
        val model = (Build.MODEL ?: "").trim().ifBlank { "Android" }
        return model.take(24)
    }

    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment

    private fun sizeOf(context: Context, uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L }
    }.getOrNull() ?: -1L

    fun localIpv4Blocking(): String? {
        val candidates = ArrayList<Pair<Int, String>>()
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { nif ->
                if (!nif.isUp || nif.isLoopback) return@forEach
                nif.inetAddresses.toList().forEach { addr ->
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: return@forEach
                        val score = when {
                            nif.name.startsWith("wlan") -> 0
                            ip.startsWith("192.168.") -> 1
                            ip.startsWith("10.") -> 2
                            else -> 3
                        }
                        candidates += score to ip
                    }
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private const val TAG = "LanShare"
}
