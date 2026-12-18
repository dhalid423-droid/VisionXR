package com.visionxr.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent browser data (SharedPreferences "visionxr-browser"):
 * history (newest first, capped), bookmarks, downloads, tab metadata.
 *
 * Cookies/localStorage/IndexedDB live in the WebView's own profile —
 * this store only keeps the lists above plus tab URLs/titles so tabs can
 * be restored lazily after process death (WebView saved-state bundles
 * stay in memory only, see BrowserActivity).
 */
class BrowserStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class Entry(val url: String, val title: String)
    data class DownloadEntry(val name: String, val url: String)

    // ------------------------------------------------------------ history
    fun addHistory(url: String, title: String) {
        if (url.isBlank() || url == "about:blank") return
        val arr = JSONArray(prefs.getString(KEY_HISTORY, "[]"))
        val first = arr.optJSONObject(0)
        if (first != null && first.optString("url") == url) return // consecutive dup
        val next = JSONArray()
        next.put(JSONObject().put("url", url).put("title", title.ifBlank { url }))
        var i = 0
        while (i < arr.length() && next.length() < MAX_HISTORY) {
            next.put(arr.optJSONObject(i))
            i++
        }
        prefs.edit().putString(KEY_HISTORY, next.toString()).apply()
    }

    fun history(): List<Entry> = readEntries(KEY_HISTORY)

    fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    // ---------------------------------------------------------- bookmarks
    fun bookmarks(): List<Entry> = readEntries(KEY_BOOKMARKS)

    fun isBookmarked(url: String): Boolean =
        bookmarks().any { it.url == url }

    /** Returns true when the URL is bookmarked after the toggle. */
    fun toggleBookmark(url: String, title: String): Boolean {
        val list = bookmarks().toMutableList()
        val idx = list.indexOfFirst { it.url == url }
        val nowBookmarked: Boolean
        if (idx >= 0) {
            list.removeAt(idx)
            nowBookmarked = false
        } else {
            list.add(0, Entry(url, title.ifBlank { url }))
            nowBookmarked = true
        }
        writeEntries(KEY_BOOKMARKS, list)
        return nowBookmarked
    }

    // ---------------------------------------------------------- downloads
    fun addDownload(name: String, url: String) {
        val arr = JSONArray(prefs.getString(KEY_DOWNLOADS, "[]"))
        val next = JSONArray()
        next.put(JSONObject().put("name", name).put("url", url))
        var i = 0
        while (i < arr.length() && next.length() < MAX_DOWNLOADS) {
            next.put(arr.optJSONObject(i))
            i++
        }
        prefs.edit().putString(KEY_DOWNLOADS, next.toString()).apply()
    }

    fun downloads(): List<DownloadEntry> {
        val arr = JSONArray(prefs.getString(KEY_DOWNLOADS, "[]"))
        val out = ArrayList<DownloadEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(DownloadEntry(o.optString("name"), o.optString("url")))
        }
        return out
    }

    // --------------------------------------------------------------- tabs
    fun saveTabs(tabs: List<Entry>, activeIndex: Int) {
        val arr = JSONArray()
        for (t in tabs) arr.put(JSONObject().put("url", t.url).put("title", t.title))
        prefs.edit()
            .putString(KEY_TABS, arr.toString())
            .putInt(KEY_ACTIVE_TAB, activeIndex)
            .apply()
    }

    fun loadTabs(): Pair<List<Entry>, Int> {
        val tabs = readEntries(KEY_TABS)
        val active = prefs.getInt(KEY_ACTIVE_TAB, 0)
        return tabs to if (tabs.isEmpty()) 0 else active.coerceIn(0, tabs.lastIndex)
    }

    // ------------------------------------------------------------- helpers
    private fun readEntries(key: String): List<Entry> {
        val arr = JSONArray(prefs.getString(key, "[]"))
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isNotBlank()) out.add(Entry(url, o.optString("title", url)))
        }
        return out
    }

    private fun writeEntries(key: String, list: List<Entry>) {
        val arr = JSONArray()
        for (e in list) arr.put(JSONObject().put("url", e.url).put("title", e.title))
        prefs.edit().putString(key, arr.toString()).apply()
    }

    private companion object {
        const val PREFS_NAME = "visionxr-browser"
        const val KEY_HISTORY = "history"
        const val KEY_BOOKMARKS = "bookmarks"
        const val KEY_DOWNLOADS = "downloads"
        const val KEY_TABS = "tabs"
        const val KEY_ACTIVE_TAB = "activeTab"
        const val MAX_HISTORY = 200
        const val MAX_DOWNLOADS = 100
    }
}
