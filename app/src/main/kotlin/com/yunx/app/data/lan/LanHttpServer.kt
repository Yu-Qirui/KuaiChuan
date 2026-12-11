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

import android.content.Context
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream

/**
 * 接收端 HTTP 服务，基于 NanoHTTPD（BSD-3-Clause，https://github.com/NanoHttpd/nanohttpd）。
 *
 * 只给装了同一个 App 的设备用，所以只有两个接口：
 *  - `GET  /api/info`    返回设备名，发送方用来确认对面是谁
 *  - `POST /api/upload`  原始字节上传，name/size 走 query
 *
 * 不做浏览器页面：页面那套已经删掉了，传输只发生在 App 与 App 之间。
 */
class LanHttpServer(
    port: Int,
    @Suppress("unused") private val context: Context
) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        return try {
            when (session.uri) {
                "/api/info" -> json("{\"alias\":\"" + escape(alias()) + "\",\"version\":\"1.3.1\"}")
                "/api/upload" -> upload(session)
                else -> plain(Response.Status.NOT_FOUND, "not found")
            }
        } catch (t: Throwable) {
            plain(Response.Status.INTERNAL_ERROR, t.message ?: "error")
        }
    }

    private fun upload(session: IHTTPSession): Response {
        val name = session.parms["name"] ?: return plain(Response.Status.BAD_REQUEST, "missing name")
        val length = session.headers["content-length"]?.toLongOrNull() ?: -1L
        // NanoHTTPD 的 inputStream 是原始 socket 流，不按 Content-Length 截断会一直读到连接关闭（等于超时）
        val body: InputStream = if (length > 0) LimitedInput(session.inputStream, length) else session.inputStream
        val ok = LanShare.receive(name, body, length)
        return if (ok) {
            json("{\"ok\":true}")
        } else {
            plain(Response.Status.INTERNAL_ERROR, "save failed")
        }
    }

    private fun alias(): String = (Build.MODEL ?: "").trim().ifBlank { "Android" }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun json(text: String): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", text)

    private fun plain(status: Response.Status, text: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", text)

    /** 只允许读 [limit] 字节，交给落盘逻辑按需消费 */
    private class LimitedInput(private val src: InputStream, private val limit: Long) : InputStream() {
        private var consumed = 0L

        override fun read(): Int {
            if (consumed >= limit) return -1
            val b = src.read()
            if (b >= 0) consumed++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (consumed >= limit) return -1
            val want = minOf(len.toLong(), limit - consumed).toInt()
            val n = src.read(b, off, want)
            if (n > 0) consumed += n
            return n
        }

        override fun available(): Int = minOf((limit - consumed).toInt(), src.available())
    }
}
