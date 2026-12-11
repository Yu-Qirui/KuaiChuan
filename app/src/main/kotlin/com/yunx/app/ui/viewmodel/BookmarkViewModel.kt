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

package com.yunx.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yunx.app.R
import com.yunx.app.data.db.BookmarkDao
import com.yunx.app.data.db.BookmarkEntity
import com.yunx.app.ui.SnackbarController
import com.yunx.app.util.AppStrings
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 网盘链接收藏 ViewModel：收藏列表（Room Flow → StateFlow）+ 分类合并 + CRUD。
 */
class BookmarkViewModel(private val dao: BookmarkDao) : ViewModel() {

    val bookmarks: StateFlow<List<BookmarkEntity>> = dao.observeAll()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 已添加到主页快捷方式的收藏（主页下方网格） */
    val homeBookmarks: StateFlow<List<BookmarkEntity>> = dao.observeHomePinned()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 分类列表：预置分类 + 数据库中已出现的自定义分类（去重，保持预置在前） */
    val categories: StateFlow<List<String>> = dao.observeCategories()
        .map { db -> (BookmarkEntity.PRESET_CATEGORIES + db).distinct() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = BookmarkEntity.PRESET_CATEGORIES
        )

    fun addBookmark(
        link: String,
        title: String,
        platform: String,
        pwd: String,
        category: String
    ) {
        val trimmed = link.trim()
        if (trimmed.isBlank()) {
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_enter_link))
            return
        }
        viewModelScope.launch {
            dao.insert(
                BookmarkEntity(
                    link = trimmed,
                    title = title.trim(),
                    platform = platform,
                    pwd = pwd.trim(),
                    category = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
                )
            )
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_added))
        }
    }

    fun updateCategory(id: Long, category: String) {
        val cat = category.ifBlank { BookmarkEntity.DEFAULT_CATEGORY }
        viewModelScope.launch {
            dao.updateCategory(id, cat)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_moved, cat))
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            dao.delete(id)
            SnackbarController.show(AppStrings.get(R.string.vm_bookmark_deleted))
        }
    }

    /** 添加 / 移除主页快捷方式 */
    fun setHomePinned(id: Long, pinned: Boolean) {
        viewModelScope.launch {
            dao.updateHomePinned(id, pinned)
            SnackbarController.show(
                if (pinned) {
                    AppStrings.get(R.string.vm_bookmark_pinned)
                } else {
                    AppStrings.get(R.string.vm_bookmark_unpinned)
                }
            )
        }
    }

    /** 自定义主页快捷方式色块文字（空串 = 自动取标题前几个字） */
    fun setHomeLabel(id: Long, label: String) {
        viewModelScope.launch {
            dao.updateHomeLabel(id, label.trim())
            SnackbarController.show(
                if (label.isBlank()) {
                    AppStrings.get(R.string.vm_bookmark_label_auto)
                } else {
                    AppStrings.get(R.string.vm_bookmark_label_updated)
                }
            )
        }
    }

    /**
     * 把收藏导出成 JSON，写到「下载/云析简版/云析收藏-日期.json」。
     * 返回写入成功的条数，失败时抛异常（调用方展示原因）。
     */
    suspend fun exportToDownloads(context: Context): Int = withContext(Dispatchers.IO) {
        val items = bookmarks.value
        val arr = JSONArray()
        items.forEach { b ->
            arr.put(
                JSONObject()
                    .put("link", b.link)
                    .put("title", b.title)
                    .put("platform", b.platform)
                    .put("pwd", b.pwd)
                    .put("category", b.category)
                    .put("homePinned", b.homePinned)
                    .put("homeLabel", b.homeLabel)
            )
        }
        val root = JSONObject()
            .put("app", "yunx-lite")
            .put("version", 1)
            .put("exportedAt", System.currentTimeMillis())
            .put("items", arr)
        val name = "快传收藏-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
        saveJson(context, name, root.toString(2))
        items.size
    }

    /**
     * 从 JSON 文件恢复收藏：按 link 去重，已存在的跳过。
     * 支持 {"items":[...]} 和纯数组两种格式。返回新增条数。
     */
    suspend fun importFromJson(context: Context, uri: Uri): Int = withContext(Dispatchers.IO) {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalStateException("读不到文件")
        val trimmed = text.trimStart()
        val arr = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("items") ?: JSONArray()
        }
        val existing = bookmarks.value.map { it.link }.toHashSet()
        var added = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val link = o.optString("link").trim()
            if (link.isEmpty() || !existing.add(link)) continue
            dao.insert(
                BookmarkEntity(
                    link = link,
                    title = o.optString("title"),
                    platform = o.optString("platform"),
                    pwd = o.optString("pwd"),
                    category = o.optString("category").ifBlank { BookmarkEntity.DEFAULT_CATEGORY },
                    homePinned = o.optBoolean("homePinned", false),
                    homeLabel = o.optString("homeLabel")
                )
            )
            added++
        }
        added
    }

    private fun saveJson(context: Context, name: String, json: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/云析简版")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("创建文件失败")
            runCatching {
                resolver.openOutputStream(target)?.use { it.write(json.toByteArray()) }
                resolver.update(
                    target,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null
                )
            }.onFailure {
                resolver.delete(target, null, null)
                throw it
            }
            return
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "云析简版")
        if (!dir.exists()) dir.mkdirs()
        File(dir, name).writeText(json)
    }

    class Factory(private val dao: BookmarkDao) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(BookmarkViewModel::class.java))
            return BookmarkViewModel(dao) as T
        }
    }
}