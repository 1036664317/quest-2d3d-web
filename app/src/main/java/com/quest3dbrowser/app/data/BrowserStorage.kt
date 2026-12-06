package com.quest3dbrowser.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object BrowserStorage {
  private const val PREF_NAME = "quest_3d_browser_storage"
  private const val KEY_BOOKMARKS = "bookmarks_json"
  private const val KEY_HISTORY = "history_json"
  private const val KEY_DESKTOP_MODE = "desktop_mode"
  private const val KEY_AUTO_PUSH_3D = "auto_push_3d"
  private const val MAX_HISTORY = 100

  private val defaultBookmarks = listOf(
    BookmarkItem("https://www.bilibili.com", "Bilibili 哔哩哔哩"),
    BookmarkItem("https://www.youtube.com", "YouTube"),
    BookmarkItem("https://vimeo.com/watch", "Vimeo"),
    BookmarkItem("https://www.dailymotion.com", "Dailymotion"),
    BookmarkItem("https://www.bing.com/videos", "Bing 视频搜索"),
  )

  @Synchronized
  fun loadBookmarks(context: Context): List<BookmarkItem> {
    val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return defaultBookmarks.also {
      saveBookmarks(context, it)
    }
    return try {
      val arr = JSONArray(raw)
      buildList(arr.length()) {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val url = obj.optString("url", "").trim()
          if (url.isNotEmpty()) {
            add(
              BookmarkItem(
                url = url,
                title = obj.optString("title", url),
                addedAtMs = obj.optLong("addedAtMs", System.currentTimeMillis()),
              )
            )
          }
        }
      }
    } catch (_: Exception) {
      defaultBookmarks
    }
  }

  @Synchronized
  fun saveBookmarks(context: Context, items: List<BookmarkItem>) {
    val arr = JSONArray()
    items.distinctBy { it.url }.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("url", item.url)
          put("title", item.title)
          put("addedAtMs", item.addedAtMs)
        }
      )
    }
    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_BOOKMARKS, arr.toString())
      .apply()
  }

  @Synchronized
  fun toggleBookmark(context: Context, url: String, title: String): List<BookmarkItem> {
    val cleanUrl = url.trim()
    if (cleanUrl.isEmpty()) return loadBookmarks(context)
    val current = loadBookmarks(context).toMutableList()
    val existingIdx = current.indexOfFirst { it.url == cleanUrl }
    if (existingIdx >= 0) {
      current.removeAt(existingIdx)
    } else {
      current.add(0, BookmarkItem(url = cleanUrl, title = title.ifBlank { cleanUrl }))
    }
    saveBookmarks(context, current)
    return current
  }

  @Synchronized
  fun removeBookmark(context: Context, url: String): List<BookmarkItem> {
    val updated = loadBookmarks(context).filterNot { it.url == url }
    saveBookmarks(context, updated)
    return updated
  }

  @Synchronized
  fun loadHistory(context: Context): List<HistoryItem> {
    val raw = context.applicationContext
      .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .getString(KEY_HISTORY, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      buildList(arr.length()) {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val url = obj.optString("url", "").trim()
          if (url.isNotEmpty()) {
            add(
              HistoryItem(
                url = url,
                title = obj.optString("title", url),
                visitedAtMs = obj.optLong("visitedAtMs", System.currentTimeMillis()),
              )
            )
          }
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  @Synchronized
  fun recordHistory(context: Context, url: String, title: String): List<HistoryItem> {
    val cleanUrl = url.trim()
    if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
      return loadHistory(context)
    }
    val current = loadHistory(context).filterNot { it.url == cleanUrl }.toMutableList()
    current.add(0, HistoryItem(url = cleanUrl, title = title.ifBlank { cleanUrl }))
    val trimmed = current.take(MAX_HISTORY)
    saveHistory(context, trimmed)
    return trimmed
  }

  @Synchronized
  fun clearHistory(context: Context) {
    saveHistory(context, emptyList())
  }

  private fun saveHistory(context: Context, items: List<HistoryItem>) {
    val arr = JSONArray()
    items.forEach { item ->
      arr.put(
        JSONObject().apply {
          put("url", item.url)
          put("title", item.title)
          put("visitedAtMs", item.visitedAtMs)
        }
      )
    }
    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_HISTORY, arr.toString())
      .apply()
  }

  fun isDesktopMode(context: Context): Boolean {
    return context.applicationContext
      .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_DESKTOP_MODE, true)
  }

  fun setDesktopMode(context: Context, enabled: Boolean) {
    context.applicationContext
      .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_DESKTOP_MODE, enabled)
      .apply()
  }

  fun isAutoPushTo3d(context: Context): Boolean {
    return context.applicationContext
      .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .getBoolean(KEY_AUTO_PUSH_3D, false)
  }

  fun setAutoPushTo3d(context: Context, enabled: Boolean) {
    context.applicationContext
      .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(KEY_AUTO_PUSH_3D, enabled)
      .apply()
  }
}
