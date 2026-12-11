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

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.yunx.app.data.db.AppDatabase
import com.yunx.app.data.prefs.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 「仅 Wi-Fi 下载」的守门人：监听系统默认网络，蜂窝时把在跑的任务暂停，回到 Wi-Fi 再接着下。
 *
 * 只暂停、不删除，进度靠分片断点续传接上；用户手动暂停的任务不在 [autoPaused] 里，不会被误恢复。
 * 设置项在「设置 → 仅 Wi-Fi 下载」，默认关闭。
 */
object WifiOnlyGuard {

    private const val TAG = "WifiOnlyGuard"

    private var started = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 被这个守卫自动暂停的任务 id：只有它们会在 Wi-Fi 回来后自动恢复 */
    private val autoPaused = LinkedHashSet<Long>()

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val settings = SettingsRepository(app)
        val dao = AppDatabase.get(app).downloadTaskDao()
        val manager = DownloadManagerHolder.get(app)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                scope.launch {
                    if (settings.wifiOnlyDownload && metered) {
                        dao.activeTaskIds().forEach { id ->
                            if (autoPaused.add(id)) {
                                Log.i(TAG, "metered, pause $id")
                                manager.pause(id)
                            }
                        }
                    } else if (!metered && autoPaused.isNotEmpty()) {
                        val ids = autoPaused.toList()
                        autoPaused.clear()
                        ids.forEach { id ->
                            Log.i(TAG, "wifi back, resume $id")
                            manager.start(id)
                        }
                    }
                }
            }

            override fun onLost(network: Network) = Unit
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "register network callback failed", it) }
    }
}
