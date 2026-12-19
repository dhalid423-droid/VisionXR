package com.visionxr.browser.gecko

import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.GeckoSession

/**
 * Tab/session bookkeeping for the GeckoView browser.
 *
 * A Tab is metadata (URL/title/mode) plus at most one live GeckoSession.
 * States: active (session attached + setActive(true)), background
 * (session open but inactive), discarded (session closed, GeckoSession
 * state + URL kept for restore). Private tabs are never persisted and
 * never recorded to history by the caller.
 *
 * Persistence reuses BrowserStore's tab list (non-private tabs only).
 */
class BrowserTabManager(private val store: BrowserStore) {

    class Tab(
        val id: Int,
        var url: String,
        var title: String,
        val privateMode: Boolean,
        var desktopMode: Boolean = false,
    ) {
        var session: GeckoSession? = null
        var savedState: GeckoSession.SessionState? = null
        /** Owning spatial window id (TS WinRec.id, 0 = main web panel); -1 = standalone tab. */
        var spatialId: Int = -1
        var canGoBack: Boolean = false
        var canGoForward: Boolean = false
        var loading: Boolean = false
    }

    private data class ClosedMeta(val url: String, val title: String, val privateMode: Boolean, val desktopMode: Boolean)

    val tabs: MutableList<Tab> = mutableListOf()
    var activeIndex: Int = 0
        private set

    private var nextId = 1
    private val recentlyClosed = ArrayDeque<ClosedMeta>()

    val activeTab: Tab? get() = tabs.getOrNull(activeIndex)

    fun restore() {
        val (saved, savedActive) = store.loadTabs()
        tabs.clear()
        for (e in saved) {
            tabs.add(Tab(nextId++, e.url, e.title, privateMode = false))
        }
        activeIndex = if (tabs.isEmpty()) 0 else savedActive.coerceIn(0, tabs.lastIndex)
    }

    fun persist() {
        val persisted = tabs.filter { !it.privateMode }
        val activePersisted = persisted.indexOfFirst { it === activeTab }
        store.saveTabs(
            persisted.map { BrowserStore.Entry(it.url, it.title) },
            if (activePersisted >= 0) activePersisted else 0,
        )
    }

    fun addTab(url: String, title: String = "", privateMode: Boolean = false, desktopMode: Boolean = false): Tab {
        val tab = Tab(nextId++, url, title, privateMode, desktopMode)
        tabs.add(tab)
        activeIndex = tabs.lastIndex
        persist()
        return tab
    }

    /** Duplicates a tab's metadata (the new tab lazily restores its session). */
    fun duplicateTab(index: Int): Tab? {
        val src = tabs.getOrNull(index) ?: return null
        val copy = Tab(nextId++, src.url, src.title, src.privateMode, src.desktopMode)
        copy.savedState = src.savedState
        tabs.add(index + 1, copy)
        activeIndex = index + 1
        persist()
        return copy
    }

    /** Removes a tab, remembering its metadata for "reopen closed tab". */
    fun closeTab(index: Int): Tab? {
        val removed = tabs.removeAt(index)
        recentlyClosed.addFirst(ClosedMeta(removed.url, removed.title, removed.privateMode, removed.desktopMode))
        while (recentlyClosed.size > MAX_RECENTLY_CLOSED) recentlyClosed.removeLast()
        if (tabs.isEmpty()) {
            activeIndex = 0
        } else if (activeIndex > index) {
            activeIndex--
        } else if (activeIndex >= tabs.size) {
            activeIndex = tabs.lastIndex
        }
        persist()
        return removed
    }

    fun reopenClosedTab(): Tab? {
        if (recentlyClosed.isEmpty()) return null
        val meta = recentlyClosed.removeFirst()
        return addTab(meta.url, meta.title, meta.privateMode, meta.desktopMode)
    }

    fun hasRecentlyClosed(): Boolean = recentlyClosed.isNotEmpty()

    fun switchTo(index: Int): Tab? {
        if (index !in tabs.indices) return null
        activeIndex = index
        persist()
        return tabs[index]
    }

    fun tabForSession(session: GeckoSession): Tab? = tabs.firstOrNull { it.session === session }

    fun tabById(id: Int): Tab? = tabs.firstOrNull { it.id == id }

    companion object {
        const val MAX_RECENTLY_CLOSED = 10
    }
}
