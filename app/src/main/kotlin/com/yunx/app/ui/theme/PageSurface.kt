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

package com.yunx.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.yunx.app.data.prefs.SettingsRepository

/**
 * 页面底色：开启「使用系统壁纸」时返回透明，让窗口的 `FLAG_SHOW_WALLPAPER` 透出桌面壁纸；
 * 关闭时仍是原来的 surface，行为与改动前完全一致。
 *
 * 只给「页面级」容器用（Scaffold 的 containerColor / OverlayPage 的底色）。
 * 卡片、弹窗、列表项不要用它 —— 那些必须保持实色，否则壁纸一透，文字就看不清了。
 */
@Composable
fun pageSurfaceColor(): Color {
    val context = LocalContext.current
    return if (SettingsRepository(context).systemWallpaper) Color.Transparent
    else MaterialTheme.colorScheme.surface
}
