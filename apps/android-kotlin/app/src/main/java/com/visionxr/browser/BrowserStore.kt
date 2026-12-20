package com.visionxr.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent browser data (SharedPreferences "visionxr-browser"):
 * history (newest first, capped), bookmarks, downloads (with URI/MIME/size),
 * separate standalone vs spatial tab lists, browser settings (search engine,
 * home URL, appearance, accent, tracking protection).
 *
 * Every JSON read guards against malformed/corrupted entries instead of
 * throwing unchecked JSONExceptions during startup or restoration.
 */
class BrowserStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class Entry(
        val url: String,
        val title: String,
        val group: String = "",
        val timestampMs: Long = 0L,
    )

    data class SpatialTabEntry(
        val spatialId: Int,
        val url: String,
        val title: String,
    )

    data class DownloadEntry(
        val id: String,
        val name: String,
        val url: String,
        val mimeType: String = "",
        val sizeBytes: Long = -1L,
        val contentUri: String = "",
        val status: String = STATUS_COMPLETED,
        val timestampMs: Long = 0L,
    )

    // ------------------------------------------------------------ history
    fun addHistory(url: String, title: String) {
        if (!BrowserPureUtils.isSafeNavigationUrl(url) || url == "about:blank") return
        val arr = safeJsonArray(KEY_HISTORY)
        val first = arr.optJSONObject(0)
        if (first != null && first.optString("url") == url) return
        val next = JSONArray()
        next.put(
            JSONObject()
                .put("url", url)
                .put("title", title.ifBlank { url })
                .put("ts", System.currentTimeMillis()),
        )
        var i = 0
        while (i < arr.length() && next.length() < MAX_HISTORY) {
            arr.optJSONObject(i)?.let { next.put(it) }
            i++
        }
        prefs.edit().putString(KEY_HISTORY, next.toString()).apply()
    }

    fun history(): List<Entry> = readEntries(KEY_HISTORY)

    fun removeHistoryEntry(url: String) {
        val next = history().filterNot { it.url == url }
        writeEntries(KEY_HISTORY, next)
    }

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
            list.add(0, Entry(url, title.ifBlank { url }, timestampMs = System.currentTimeMillis()))
            nowBookmarked = true
        }
        writeEntries(KEY_BOOKMARKS, list)
        return nowBookmarked
    }

    fun removeBookmark(url: String) {
        writeEntries(KEY_BOOKMARKS, bookmarks().filterNot { it.url == url })
    }

    // ---------------------------------------------------------- downloads
    fun addDownload(name: String, url: String) {
        recordDownload(
            DownloadEntry(
                id = "${System.currentTimeMillis()}-${name.hashCode()}",
                name = name,
                url = url,
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    fun recordDownload(entry: DownloadEntry) {
        val arr = safeJsonArray(KEY_DOWNLOADS)
        val next = JSONArray()
        next.put(
            JSONObject()
                .put("id", entry.id)
                .put("name", entry.name)
                .put("url", entry.url)
                .put("mime", entry.mimeType)
                .put("size", entry.sizeBytes)
                .put("uri", entry.contentUri)
                .put("status", entry.status)
                .put("ts", entry.timestampMs),
        )
        var i = 0
        while (i < arr.length() && next.length() < MAX_DOWNLOADS) {
            val prev = arr.optJSONObject(i)
            if (prev != null && prev.optString("id") != entry.id) next.put(prev)
            i++
        }
        prefs.edit().putString(KEY_DOWNLOADS, next.toString()).apply()
    }

    fun downloads(): List<DownloadEntry> {
        val arr = safeJsonArray(KEY_DOWNLOADS)
        val out = ArrayList<DownloadEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            if (name.isBlank()) continue
            out.add(
                DownloadEntry(
                    id = o.optString("id").ifBlank { "$i-$name" },
                    name = name,
                    url = o.optString("url"),
                    mimeType = o.optString("mime"),
                    sizeBytes = o.optLong("size", -1L),
                    contentUri = o.optString("uri"),
                    status = o.optString("status", STATUS_COMPLETED),
                    timestampMs = o.optLong("ts", 0L),
                ),
            )
        }
        return out
    }

    fun removeDownload(id: String) {
        val arr = safeJsonArray(KEY_DOWNLOADS)
        val next = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != id) next.put(o)
        }
        prefs.edit().putString(KEY_DOWNLOADS, next.toString()).apply()
    }

    fun clearDownloads() {
        prefs.edit().remove(KEY_DOWNLOADS).apply()
    }

    // --------------------------------------------------------------- tabs
    fun saveTabs(tabs: List<Entry>, activeIndex: Int) {
        val arr = JSONArray()
        for (t in tabs) {
            arr.put(
                JSONObject()
                    .put("url", t.url)
                    .put("title", t.title)
                    .put("group", t.group),
            )
        }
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

    /** Separate store for spatial overlay window mappings so standalone tabs never collide. */
    fun saveSpatialTabs(tabs: List<SpatialTabEntry>) {
        val arr = JSONArray()
        for (t in tabs) {
            if (t.spatialId < 0) continue
            arr.put(
                JSONObject()
                    .put("spatialId", t.spatialId)
                    .put("url", t.url)
                    .put("title", t.title),
            )
        }
        prefs.edit().putString(KEY_SPATIAL_TABS, arr.toString()).apply()
    }

    fun loadSpatialTabs(): List<SpatialTabEntry> {
        val arr = safeJsonArray(KEY_SPATIAL_TABS)
        val out = ArrayList<SpatialTabEntry>(arr.length())
        val seen = HashSet<Int>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sid = o.optInt("spatialId", -1)
            val url = o.optString("url")
            if (sid < 0 || !BrowserPureUtils.isSafeNavigationUrl(url) || !seen.add(sid)) continue
            out.add(SpatialTabEntry(sid, url, o.optString("title", url)))
        }
        return out
    }

    // ----------------------------------------------------------- settings
    var searchEngineId: String
        get() = BrowserPureUtils.engineById(prefs.getString(KEY_ENGINE, "google")).id
        set(value) = prefs.edit().putString(KEY_ENGINE, BrowserPureUtils.engineById(value).id).apply()

    var homeUrl: String
        get() {
            val saved = prefs.getString(KEY_HOME, DEFAULT_HOME_URL)
            return if (BrowserPureUtils.isSafeNavigationUrl(saved)) saved!! else DEFAULT_HOME_URL
        }
        set(value) {
            if (BrowserPureUtils.isSafeNavigationUrl(value)) {
                prefs.edit().putString(KEY_HOME, value).apply()
            }
        }

    /** "auto", "dark", or "light". */
    var appearanceMode: String
        get() = prefs.getString(KEY_APPEARANCE, "auto").let {
            if (it == "dark" || it == "light") it else "auto"
        }
        set(value) {
            val safe = if (value == "dark" || value == "light") value else "auto"
            prefs.edit().putString(KEY_APPEARANCE, safe).apply()
        }

    var trackingProtectionStrict: Boolean
        get() = prefs.getBoolean(KEY_TP_STRICT, false)
        set(value) = prefs.edit().putBoolean(KEY_TP_STRICT, value).apply()

    // ------------------------------------------------------------- helpers
    private fun safeJsonArray(key: String): JSONArray = try {
        JSONArray(prefs.getString(key, "[]") ?: "[]")
    } catch (_: Throwable) {
        JSONArray()
    }

    private fun readEntries(key: String): List<Entry> {
        val arr = safeJsonArray(key)
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isNotBlank() && BrowserPureUtils.isSafeNavigationUrl(url)) {
                out.add(
                    Entry(
                        url = url,
                        title = o.optString("title", url),
                        group = o.optString("group", ""),
                        timestampMs = o.optLong("ts", 0L),
                    ),
                )
            }
        }
        return out
    }

    private fun writeEntries(key: String, list: List<Entry>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject()
                    .put("url", e.url)
                    .put("title", e.title)
                    .put("group", e.group)
                    .put("ts", e.timestampMs),
            )
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    companion object {
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"
        const val DEFAULT_HOME_URL = "https://www.google.com"

        private const val PREFS_NAME = "visionxr-browser"
        private const val KEY_HISTORY = "history"
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_DOWNLOADS = "downloads"
        private const val KEY_TABS = "tabs"
        private const val KEY_SPATIAL_TABS = "spatialTabs"
        private const val KEY_ACTIVE_TAB = "activeTab"
        private const val KEY_ENGINE = "searchEngine"
        private const val KEY_HOME = "homeUrl"
        private const val KEY_APPEARANCE = "appearance"
        private const val KEY_TP_STRICT = "trackingStrict"
        private const val MAX_HISTORY = 300
        private const val MAX_DOWNLOADS = 150
    }
}
