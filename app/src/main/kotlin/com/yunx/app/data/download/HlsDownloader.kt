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

package com.yunx.app.data.download

import android.util.Log
import com.yunx.app.R
import com.yunx.app.data.network.HttpClients
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/** Bounded HLS downloader that never forwards credentials across origins. */
object HlsDownloader {
    private const val TAG = "YunX-HLS"
    private const val MAX_REDIRECTS = 5
    private const val MAX_PLAYLIST_BYTES = 1024 * 1024L
    private const val MAX_SEGMENTS = 20_000
    private const val MAX_SEGMENT_BYTES = 512L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 100L * 1024 * 1024 * 1024
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val MAX_KEY_BYTES = 64L * 1024
    private const val HLS_PARALLEL_SEGMENTS = 6

    // Redirects are handled here so a cross-origin hop cannot inherit Cookie/Authorization.
    private val client get() = HttpClients.apiClient().newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        onBytes: suspend (Long) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val credentialOrigin = HlsRequestPolicy.initialUrl(url) ?: run {
            Log.w(TAG, "拒绝非 HTTPS 或无效的 HLS 地址")
            return@withContext false
        }

        runCatching {
            val master = fetchText(credentialOrigin, credentialOrigin, headers) ?: return@runCatching false
            val mediaUrl = resolveMediaPlaylist(master.finalUrl, master.text) ?: return@runCatching false
            val media = if (mediaUrl == master.finalUrl) master
            else fetchText(mediaUrl, credentialOrigin, headers) ?: return@runCatching false

            if (media.text.contains("#EXT-X-BYTERANGE")) {
                Log.w(TAG, "HLS 含 BYTERANGE，暂不支持")
                return@runCatching false
            }

            val initUri = parseMapUri(media.text)?.let { HlsRequestPolicy.resolve(media.finalUrl, it) }
            val segments = parseSegmentsWithKeys(media.finalUrl, media.text)
            if (segments.isEmpty()) return@runCatching false

            // key 先取好（通常只有一把），避免每个分片各请求一次
            val keyCache = HashMap<String, ByteArray>()
            segments.mapNotNull { it.key?.url?.toString() }.distinct().forEach { keyUrl ->
                val keyHttp = HlsRequestPolicy.initialUrl(keyUrl) ?: return@runCatching false
                keyCache[keyUrl] = fetchBytes(keyHttp, credentialOrigin, headers, MAX_KEY_BYTES)
                    ?: throw IllegalStateException("HLS key 下载失败")
            }

            destFile.parentFile?.mkdirs()
            val partDir = File(destFile.parentFile, "${destFile.name}.parts")
            partDir.deleteRecursively()
            if (!partDir.mkdirs()) throw IllegalStateException("创建 HLS 临时目录失败")
            try {
                coroutineScope {
                    // 分片并发：HLS 是「一串小文件」，串行时速度被单连接的 RTT/限速钉死
                    val semaphore = Semaphore(HLS_PARALLEL_SEGMENTS)
                    val partFiles = segments.mapIndexed { index, segment ->
                        async {
                            semaphore.withPermit {
                                fetchPart(index, segment, credentialOrigin, headers, keyCache, partDir)
                            }
                        }
                    }
                    FileOutputStream(destFile, false).use { out ->
                        var total = 0L
                        if (initUri != null) {
                            val wrote = fetchTo(initUri, credentialOrigin, headers, out, MAX_SEGMENT_BYTES) { bytes ->
                                total = checkedTotal(total, bytes)
                                onBytes(bytes)
                            } ?: throw IllegalStateException("HLS init 分片下载失败")
                            if (wrote <= 0) throw IllegalStateException("HLS init 分片为空")
                        }
                        // 必须按序号写，否则拼出来的是乱序的
                        partFiles.forEachIndexed { index, deferred ->
                            val part = deferred.await()
                            part.inputStream().use { it.copyTo(out, COPY_BUFFER_SIZE) }
                            val length = part.length()
                            total = checkedTotal(total, length)
                            onBytes(length)
                            part.delete()
                            if (index % 10 == 0) Log.d(TAG, "HLS 分片 ${index + 1}/${segments.size}")
                        }
                        Log.d(TAG, "HLS 下载完成 segments=${segments.size} size=$total")
                    }
                }
            } finally {
                partDir.deleteRecursively()
            }
            true
        }.onFailure {
            Log.e(TAG, "HLS 下载失败: ${it.message}")
        }.getOrDefault(false).also { success ->
            if (!success) destFile.delete()
        }
    }

    private data class FetchedText(val finalUrl: HttpUrl, val text: String)

    private suspend fun fetchText(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>
    ): FetchedText? {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (!response.isSuccessful) return@executeCancellable null
                val body = response.body ?: return@executeCancellable null
                null to readBoundedText(body.byteStream(), body.contentLength())
            } ?: return null
            val redirect = result.first
            if (redirect == null) return FetchedText(current, result.second ?: return null)
            if (redirectCount >= MAX_REDIRECTS) return null
            current = redirect
        }
        return null
    }

    private suspend fun fetchTo(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>,
        output: OutputStream,
        maxBytes: Long,
        onBytes: suspend (Long) -> Unit
    ): Long? {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (!response.isSuccessful) return@executeCancellable null
                val body = response.body ?: return@executeCancellable null
                if (body.contentLength() > maxBytes) throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                var written = 0L
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                body.byteStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        written += count
                        if (written > maxBytes) throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                        output.write(buffer, 0, count)
                        onBytes(count.toLong())
                    }
                }
                null to written
            } ?: return null
            val redirect = result.first
            if (redirect == null) return result.second
            if (redirectCount >= MAX_REDIRECTS) return null
            current = redirect
        }
        return null
    }

    private fun requestFor(
        target: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>
    ): Request = Request.Builder()
        .url(target)
        .apply {
            HlsRequestPolicy.headersFor(target, credentialOrigin, headers)
                .forEach { (name, value) -> header(name, value) }
        }
        .get()
        .build()

    private fun redirectTarget(response: Response, current: HttpUrl): HttpUrl? {
        if (response.code !in 300..399) return null
        val location = response.header("Location") ?: return null
        return HlsRequestPolicy.resolve(current, location)
            ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_redirect_insecure))
    }

    private suspend fun <T> executeCancellable(request: Request, block: suspend (Response) -> T): T {
        val call = client.newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        val response = call.execute()
        return try {
            block(response)
        } finally {
            response.close()
            cancelHandle?.dispose()
        }
    }

    private fun readBoundedText(input: java.io.InputStream, declaredLength: Long): String {
        if (declaredLength > MAX_PLAYLIST_BYTES) throw IllegalStateException(AppStrings.get(R.string.ed_hls_playlist_too_large))
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        input.use {
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (output.size().toLong() + count > MAX_PLAYLIST_BYTES) {
                    throw IllegalStateException(AppStrings.get(R.string.ed_hls_playlist_too_large))
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun checkedTotal(current: Long, added: Long): Long {
        val total = Math.addExact(current, added)
        if (total > MAX_TOTAL_BYTES) throw IllegalStateException(AppStrings.get(R.string.ed_hls_total_too_large))
        return total
    }

    private fun resolveMediaPlaylist(playlistUrl: HttpUrl, text: String): HttpUrl? {
        val lines = text.lineSequence().toList()
        var bestUrl: HttpUrl? = null
        var bestBandwidth = -1L
        for (index in lines.indices) {
            if (!lines[index].startsWith("#EXT-X-STREAM-INF")) continue
            val next = lines.getOrNull(index + 1)?.trim() ?: continue
            if (next.isBlank() || next.startsWith("#")) continue
            val bandwidth = Regex("""BANDWIDTH=(\d+)""")
                .find(lines[index])?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val resolved = HlsRequestPolicy.resolve(playlistUrl, next) ?: continue
            // 主播放列表里挑码率最高的一档；原来取第一条，常常是最糊的
            if (bandwidth > bestBandwidth) {
                bestBandwidth = bandwidth
                bestUrl = resolved
            }
        }
        return bestUrl ?: playlistUrl
    }

    private data class SegmentKey(val url: HttpUrl, val iv: ByteArray?)
    private data class Segment(val url: HttpUrl, val key: SegmentKey?, val sequence: Long)

    /**
     * 解析分片列表，并带上每段的 AES-128 key（`#EXT-X-KEY` 对它后面的分片生效）。
     * 只支持 AES-128；SAMPLE-AES 这类 DRM 变体直接失败，不假装能下。
     */
    private fun parseSegmentsWithKeys(mediaUrl: HttpUrl, text: String): List<Segment> {
        var currentKey: SegmentKey? = null
        var sequence = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""")
            .find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val segments = mutableListOf<Segment>()
        for (line in text.lineSequence()) {
            val value = line.trim()
            if (value.startsWith("#EXT-X-KEY:")) {
                val method = Regex("""METHOD=([^,]+)""").find(value)?.groupValues?.get(1)
                when (method) {
                    null, "NONE" -> currentKey = null
                    "AES-128" -> {
                        val uri = Regex("""URI="([^"]+)"""").find(value)?.groupValues?.get(1)
                            ?: throw IllegalStateException("HLS key 缺少 URI")
                        val resolved = HlsRequestPolicy.resolve(mediaUrl, uri)
                            ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_segment_url_invalid))
                        val ivHex = Regex("""IV=0x([0-9A-Fa-f]+)""").find(value)?.groupValues?.get(1)
                        currentKey = SegmentKey(resolved, ivHex?.let(::hexToBytes))
                    }
                    else -> throw IllegalStateException("不支持的 HLS 加密方式：$method")
                }
            } else if (value.isNotBlank() && !value.startsWith("#")) {
                if (segments.size >= MAX_SEGMENTS) {
                    throw IllegalStateException(AppStrings.get(R.string.ed_hls_too_many_segments))
                }
                val resolved = HlsRequestPolicy.resolve(mediaUrl, value)
                    ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_segment_url_invalid))
                segments.add(Segment(resolved, currentKey, sequence))
                sequence++
            }
        }
        return segments
    }

    /** 无显式 IV 时，按 HLS 规范用「媒体序号」的 16 字节大端作为 IV */
    private fun ivFromSequence(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        var value = sequence
        for (i in 15 downTo 8) {
            iv[i] = (value and 0xFF).toByte()
            value = value shr 8
        }
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    /** AES-128-CBC 解密；分片带 PKCS5 padding 解不开时退回 NoPadding */
    private fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val keySpec = SecretKeySpec(key, "AES")
        val ivSpec = IvParameterSpec(iv)
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            cipher.doFinal(data)
        }.getOrElse {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            cipher.doFinal(data)
        }
    }


    /** 下载（并按需解密）单个分片到临时文件；并发跑的单元 */
    private suspend fun fetchPart(
        index: Int,
        segment: Segment,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>,
        keyCache: Map<String, ByteArray>,
        partDir: File
    ): File {
        val file = File(partDir, "p$index")
        if (segment.key == null) {
            FileOutputStream(file, false).use { out ->
                val wrote = fetchTo(segment.url, credentialOrigin, headers, out, MAX_SEGMENT_BYTES) {}
                    ?: throw IllegalStateException("HLS 分片下载失败")
                if (wrote <= 0) throw IllegalStateException("HLS 分片为空")
            }
        } else {
            val keyBytes = keyCache[segment.key.url.toString()]
                ?: throw IllegalStateException("HLS key 缺失")
            val encrypted = fetchBytes(segment.url, credentialOrigin, headers, MAX_SEGMENT_BYTES)
                ?: throw IllegalStateException("HLS 分片下载失败")
            val iv = segment.key.iv ?: ivFromSequence(segment.sequence)
            file.writeBytes(decryptAes128(encrypted, keyBytes, iv))
        }
        return file
    }
    /** 整段读取（AES 分片需要先解密再落盘） */
    private suspend fun fetchBytes(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>,
        maxBytes: Long
    ): ByteArray? {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (!response.isSuccessful) return@executeCancellable null
                val body = response.body ?: return@executeCancellable null
                if (body.contentLength() > maxBytes) {
                    throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                }
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                body.byteStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        if (output.size().toLong() + count > maxBytes) {
                            throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                        }
                        output.write(buffer, 0, count)
                    }
                }
                null to output.toByteArray()
            } ?: return null
            val redirect = result.first
            if (redirect == null) return result.second
            if (redirectCount >= MAX_REDIRECTS) return null
            current = redirect
        }
        return null
    }

    private fun parseMapUri(text: String): String? {
        val line = text.lineSequence().firstOrNull { it.startsWith("#EXT-X-MAP") } ?: return null
        return Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
    }
}
