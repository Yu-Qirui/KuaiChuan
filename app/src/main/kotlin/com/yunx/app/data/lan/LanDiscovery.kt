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
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.concurrent.thread

/**
 * 局域网设备发现：UDP 广播（端口 45454），每次广播带设备名和接收端口。
 *
 * 一开始用的是 NsdManager（mDNS），但多数家用路由器不把组播从无线转发到有线、有的还直接丢掉，
 * 同一个 App 内的发现没必要冒这个险；广播在绝大多数 AP 下都能通，代码也就几十行。
 */
internal class LanDiscovery(
    @Suppress("unused") private val context: Context,
    private val alias: String,
    private val port: Int,
    private val onPeers: (List<LanShare.Peer>) -> Unit
) {

    private var socket: DatagramSocket? = null
    private var running = false

    /** key = "ip:port"，value = 设备名 + 最后一次收到广播的时间 */
    private val seen = HashMap<String, Pair<LanShare.Peer, Long>>()
    private val lock = Any()

    fun start() {
        if (running) return
        running = true
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "bind discovery socket failed", t)
            running = false
            return
        }

        thread(name = "lan-announce", isDaemon = true) {
            val payload = JSONObject()
                .put("alias", alias)
                .put("port", port)
                .put("ver", 1)
                .toString()
                .toByteArray()
            while (running) {
                runCatching {
                    val s = socket ?: return@runCatching
                    val targets = ArrayList<InetAddress>(2)
                    targets += InetAddress.getByName("255.255.255.255")
                    broadcastAddress()?.let { targets += it }
                    targets.distinct().forEach { addr ->
                        s.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                    }
                }
                Thread.sleep(ANNOUNCE_INTERVAL_MS)
            }
        }

        thread(name = "lan-listen", isDaemon = true) {
            val buffer = ByteArray(1024)
            while (running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket?.receive(packet)
                } catch (t: Throwable) {
                    if (running) Log.w(TAG, "receive failed", t)
                    continue
                }
                val from = packet.address?.hostAddress ?: continue
                val text = runCatching { String(packet.data, 0, packet.length) }.getOrNull() ?: continue
                val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                if (json.optInt("ver", 0) != 1) continue
                val peerPort = json.optInt("port", 0)
                val peerAlias = json.optString("alias").take(32)
                if (peerPort !in 1..65535 || peerAlias.isBlank()) continue
                // 自己的广播也会被收到，跳过
                if (peerPort == port && from == LanShare.localIpv4Blocking()) continue
                synchronized(lock) {
                    seen["$from:$peerPort"] = LanShare.Peer(
                        id = "$from:$peerPort",
                        name = peerAlias,
                        host = from,
                        port = peerPort
                    ) to System.currentTimeMillis()
                    onPeers(seen.values.map { it.first })
                }
            }
        }

        thread(name = "lan-expire", isDaemon = true) {
            while (running) {
                Thread.sleep(EXPIRE_CHECK_MS)
                var changed = false
                synchronized(lock) {
                    val now = System.currentTimeMillis()
                    val before = seen.size
                    seen.entries.removeAll { now - it.value.second > PEER_TIMEOUT_MS }
                    changed = seen.size != before
                    if (changed) onPeers(seen.values.map { it.first })
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        synchronized(lock) {
            seen.clear()
            onPeers(emptyList())
        }
    }

    /** 由本机 IP + /24 推算广播地址；拿不到就只发 255.255.255.255 */
    private fun broadcastAddress(): InetAddress? {
        val ip = LanShare.localIpv4Blocking() ?: return null
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return null
        return runCatching {
            InetAddress.getByAddress(byteArrayOf(parts[0].toByte(), parts[1].toByte(), parts[2].toByte(), 255.toByte()))
        }.getOrNull()
    }

    private companion object {
        const val TAG = "LanDiscovery"
        const val DISCOVERY_PORT = 45454
        const val ANNOUNCE_INTERVAL_MS = 2000L
        const val EXPIRE_CHECK_MS = 3000L
        const val PEER_TIMEOUT_MS = 9000L
    }
}
