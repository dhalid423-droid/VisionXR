package com.visionxr.browser.gecko

import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.GeckoSession

/**
 * Tab/session bookkeeping for the GeckoView browser.
 *
 * Supports two isolated persistence modes:
 *  - Standalone mode (`spatialMode = false`): stores tabs in BrowserStore.saveTabs()
 *    for GeckoBrowserActivity.
 *  - Spatial mode (`spatialMode = true`): stores window-mapped tabs separately in
 *    BrowserStore.saveSpatialTabs() so restoring spatial overlays never mixes with
 *    or overwrites standalone browser tabs.
 *
 * Private tabs are never persisted and never recorded to history.
 */
class BrowserTabManager(
    private val store: BrowserStore,
    private val spatialMode: Boolean = false,
) {

    class Tab(
        val id: Int,
        var url: String,
        var title: String,
        val privateMode: Boolean,
        var desktopMode: Boolean = false,
        var group: String = "",
    ) {
        var session: GeckoSession? = null
        var savedState: GeckoSession.SessionState? = null
        /** Owning spatial window id (TS WinRec.id, 0 = main web panel); -1 = standalone tab. */
        var spatialId: Int = -1
        var canGoBack: Boolean = false
        var canGoForward: Boolean = false
        var loading: Boolean = false
        var isSecure: Boolean = false
    }

    private data class ClosedMeta(
        val url: String,
        val title: String,
        val privateMode: Boolean,
        val desktopMode: Boolean,
        val group: String,
    )

    val tabs: MutableList<Tab> = mutableListOf()
    var activeIndex: Int = 0
        private set

    private var nextId = 1
    private val recentlyClosed = ArrayDeque<ClosedMeta>()

    val activeTab: Tab? get() = tabs.getOrNull(activeIndex)

    fun restore() {
        tabs.clear()
        if (spatialMode) {
            val savedSpatial = store.loadSpatialTabs()
            for (e in savedSpatial) {
                val tab = Tab(nextId++, e.url, e.title, privateMode = false)
                tab.spatialId = e.spatialId
                tabs.add(tab)
            }
            activeIndex = 0
            return
        }
        val (saved, savedActive) = store.loadTabs()
        for (e in saved) {
            tabs.add(Tab(nextId++, e.url, e.title, privateMode = false, group = e.group))
        }
        activeIndex = if (tabs.isEmpty()) 0 else savedActive.coerceIn(0, tabs.lastIndex)
    }

    fun persist() {
        if (spatialMode) {
            val persisted = tabs.filter { !it.privateMode && it.spatialId >= 0 }
            store.saveSpatialTabs(
                persisted.map { BrowserStore.SpatialTabEntry(it.spatialId, it.url, it.title) },
            )
            return
        }
        val persisted = tabs.filter { !it.privateMode }
        val activePersisted = persisted.indexOfFirst { it === activeTab }
        store.saveTabs(
            persisted.map { BrowserStore.Entry(it.url, it.title, group = it.group) },
            if (activePersisted >= 0) activePersisted else 0,
        )
    }

    fun addTab(
        url: String,
        title: String = "",
        privateMode: Boolean = false,
        desktopMode: Boolean = false,
        group: String = "",
    ): Tab {
        val tab = Tab(nextId++, url, title, privateMode, desktopMode, group)
        tabs.add(tab)
        activeIndex = tabs.lastIndex
        persist()
        return tab
    }

    /** Duplicates a tab's metadata (the new tab lazily restores its session). */
    fun duplicateTab(index: Int): Tab? {
        val src = tabs.getOrNull(index) ?: return null
        val copy = Tab(nextId++, src.url, src.title, src.privateMode, src.desktopMode, src.group)
        copy.savedState = src.savedState
        tabs.add(index + 1, copy)
        activeIndex = index + 1
        persist()
        return copy
    }

    /** Removes a tab, remembering non-private metadata for "reopen closed tab". */
    fun closeTab(index: Int): Tab? {
        if (index !in tabs.indices) return null
        val removed = tabs.removeAt(index)
        if (!removed.privateMode) {
            recentlyClosed.addFirst(
                ClosedMeta(removed.url, removed.title, false, removed.desktopMode, removed.group),
            )
            while (recentlyClosed.size > MAX_RECENTLY_CLOSED) recentlyClosed.removeLast()
        }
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
        return addTab(meta.url, meta.title, meta.privateMode, meta.desktopMode, meta.group)
    }

    fun hasRecentlyClosed(): Boolean = recentlyClosed.isNotEmpty()

    fun recentlyClosedTitles(): List<String> = recentlyClosed.map { it.title.ifBlank { it.url } }

    fun setGroup(index: Int, group: String) {
        val tab = tabs.getOrNull(index) ?: return
        tab.group = group.trim().take(24)
        persist()
    }

    fun groups(): List<String> = tabs.mapNotNull { it.group.takeIf(String::isNotBlank) }.distinct()

    fun switchTo(index: Int): Tab? {
        if (index !in tabs.indices) return null
        activeIndex = index
        persist()
        return tabs[index]
    }

    fun tabForSession(session: GeckoSession): Tab? = tabs.firstOrNull { it.session === session }

    fun tabById(id: Int): Tab? = tabs.firstOrNull { it.id == id }

    companion object {
        const val MAX_RECENTLY_CLOSED = 15
    }
}
