package com.visionxr.browser.gecko

import com.visionxr.browser.BrowserStore

/** Thin named wrappers over BrowserStore so history/bookmark policy has
 *  one home each (the store itself does the SharedPreferences work). */
class BrowserHistoryManager(private val store: BrowserStore) {
    fun record(url: String, title: String) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            store.addHistory(url, title)
        }
    }

    fun list(): List<BrowserStore.Entry> = store.history()

    fun clear() = store.clearHistory()
}

class BrowserBookmarkManager(private val store: BrowserStore) {
    fun toggle(url: String, title: String): Boolean = store.toggleBookmark(url, title)

    fun isBookmarked(url: String): Boolean = store.isBookmarked(url)

    fun list(): List<BrowserStore.Entry> = store.bookmarks()
}
