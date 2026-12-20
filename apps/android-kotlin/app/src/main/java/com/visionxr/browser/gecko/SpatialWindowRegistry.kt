package com.visionxr.browser.gecko

/**
 * Pure JVM registry mapping spatial window IDs (TS WinRec.id, where 0 is
 * reserved for the main web panel and positive integers identify spawned
 * floating windows) to native browser tab IDs.
 *
 * Guarantees:
 *  - Requested non-negative window IDs are preserved verbatim (1 -> 1,
 *    5 -> 5, 20 -> 20). The previous bug in SpatialBrowserHost incremented
 *    nextSpatialId above windowId and then clamped windowId UP to
 *    nextSpatialId++, corrupting every positive mapping.
 *  - Independently generated popup window IDs are always positive (>= 1)
 *    and never collide with any currently registered window ID or any
 *    previously allocated high-water ID.
 *  - Zero Android/Gecko dependencies so PureTests.kt exercises every rule
 *    directly on the desktop JVM.
 */
class SpatialWindowRegistry {

    private val windowToTab = LinkedHashMap<Int, Int>()
    private val tabToWindow = HashMap<Int, Int>()
    private var nextPopupId = 1

    /**
     * Bind a requested spatial [windowId] (>= 0) to [tabId].
     * Returns the exact [windowId] assigned (always == [windowId]).
     * If [windowId] was already bound to another tab, that old reverse link
     * is cleared. If [tabId] was already bound to another window, that old
     * window link is cleared.
     */
    fun bindRequested(windowId: Int, tabId: Int): Int {
        require(windowId >= 0) { "windowId must be >= 0, got $windowId" }
        val previousTab = windowToTab.put(windowId, tabId)
        if (previousTab != null && previousTab != tabId) {
            tabToWindow.remove(previousTab)
        }
        val previousWindow = tabToWindow.put(tabId, windowId)
        if (previousWindow != null && previousWindow != windowId) {
            windowToTab.remove(previousWindow)
        }
        if (windowId >= nextPopupId) {
            nextPopupId = windowId + 1
        }
        return windowId
    }

    /**
     * Allocate a unique positive window ID for a popup/child tab created
     * natively (e.g. window.open / target=_blank) and bind it to [tabId].
     */
    fun allocatePopup(tabId: Int): Int {
        while (windowToTab.containsKey(nextPopupId)) {
            nextPopupId++
        }
        val assigned = nextPopupId++
        val previousWindow = tabToWindow.put(tabId, assigned)
        if (previousWindow != null) {
            windowToTab.remove(previousWindow)
        }
        windowToTab[assigned] = tabId
        return assigned
    }

    fun tabIdForWindow(windowId: Int): Int? = windowToTab[windowId]

    fun windowIdForTab(tabId: Int): Int? = tabToWindow[tabId]

    fun unbindWindow(windowId: Int): Int? {
        val tabId = windowToTab.remove(windowId) ?: return null
        if (tabToWindow[tabId] == windowId) {
            tabToWindow.remove(tabId)
        }
        return tabId
    }

    fun unbindTab(tabId: Int): Int? {
        val windowId = tabToWindow.remove(tabId) ?: return null
        if (windowToTab[windowId] == tabId) {
            windowToTab.remove(windowId)
        }
        return windowId
    }

    fun windowIds(): List<Int> = windowToTab.keys.toList()

    fun size(): Int = windowToTab.size

    fun clear() {
        windowToTab.clear()
        tabToWindow.clear()
        nextPopupId = 1
    }
}
