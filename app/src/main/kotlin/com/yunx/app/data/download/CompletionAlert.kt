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
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import com.yunx.app.data.prefs.SettingsRepository

/**
 * 下载完成提示：短提示音 + 震动，设置里可以单独关掉。
 *
 * 用 ToneGenerator 而不是 Ringtone/MediaPlayer：不依赖任何音频文件、不抢媒体通道，
 * 通知通道本身是 LOW（静音），这里补一声「叮」让用户知道下完了。
 */
object CompletionAlert {

    fun notify(context: Context) {
        if (!SettingsRepository(context).completionAlert) return
        playTone()
        vibrate(context)
    }

    private fun playTone() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 200)
            // 立刻 release 会把声音掐掉，等它放完再回收
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { tone.release() } }, 400)
        }
    }

    private fun vibrate(context: Context) {
        runCatching {
            val vibrator = context.getSystemService(Vibrator::class.java) ?: return@runCatching
            if (!vibrator.hasVibrator()) return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(150)
            }
        }
    }
}
