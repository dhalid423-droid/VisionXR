package com.visionxr.browser.gecko

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.visionxr.browser.BrowserPureUtils
import com.visionxr.browser.BrowserStore
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoView

/**
 * Hosts live native GeckoView overlays synchronized with the TypeScript
 * spatial window manager.
 *
 * Architecture:
 *  - Each spatial window ID (TS WinRec.id; 0 = main web panel) maps 1:1
 *    to a BrowserTabManager.Tab via [SpatialWindowRegistry]. Requested
 *    positive IDs are preserved verbatim (1 -> 1, 5 -> 5, 20 -> 20) and
 *    popup IDs are guaranteed unique.
 *  - Spatial tabs persist separately (BrowserTabManager(store, spatialMode=true))
 *    so standalone GeckoBrowserActivity tabs never collide with spatial windows.
 *  - Overlays remain real hardware-accelerated GeckoView instances (never
 *    screenshots or bitmaps). They are axis-aligned 2D views synced to
 *    projected screen rects; TS hides them when edge-on.
 *
 * All public methods are main-thread only (enforced by SpatialBrowserBridge).
 */
class SpatialBrowserHost(
    private val activity: Activity,
    private val overlayContainer: FrameLayout,
    private val store: BrowserStore,
    private val emit: (json: String) -> Unit,
) {
    val tabManager = BrowserTabManager(store, spatialMode = true)
    val permissionManager = BrowserPermissionManager(activity)
    private val historyManager = BrowserHistoryManager(store)
    private val profileManager = BrowserProfileManager()
    private val downloadManager = BrowserDownloadManager(activity, store)
    private val windowRegistry = SpatialWindowRegistry()

    private val engine: GeckoBrowserEngine
    private val viewByTab = HashMap<Int, GeckoView>()
    private val lastProgress = HashMap<Int, Int>()

    init {
        val runtime = GeckoRuntimeManager.get(activity)
        engine = GeckoBrowserEngine(activity, runtime, tabManager, profileManager, permissionManager, downloadManager)
        tabManager.restore()
        for (tab in tabManager.tabs) {
            if (tab.spatialId >= 0) {
                windowRegistry.bindRequested(tab.spatialId, tab.id)
            }
        }
        downloadManager.listener = object : BrowserDownloadManager.Listener {
            override fun onProgress(download: BrowserDownloadManager.ActiveDownload) {
                val o = JSONObject()
                    .put("type", "download")
                    .put("id", download.id)
                    .put("name", download.name)
                    .put("bytesRead", download.bytesRead)
                    .put("totalBytes", download.totalBytes)
                    .put("status", "progress")
                emit(o.toString())
            }

            override fun onComplete(entry: BrowserStore.DownloadEntry, ok: Boolean) {
                val o = JSONObject()
                    .put("type", "download")
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("ok", ok)
                    .put("mimeType", entry.mimeType)
                    .put("sizeBytes", entry.sizeBytes)
                    .put("status", entry.status)
                emit(o.toString())
            }
        }
    }

    private fun tabForWindow(windowId: Int): BrowserTabManager.Tab? {
        val tabId = windowRegistry.tabIdForWindow(windowId) ?: return null
        return tabManager.tabById(tabId)
    }

    private fun stateJson(tab: BrowserTabManager.Tab, extra: JSONObject = JSONObject()): String {
        val o = JSONObject()
            .put("type", "state")
            .put("windowId", tab.spatialId)
            .put("url", tab.url)
            .put("title", tab.title)
            .put("loading", tab.loading)
            .put("progress", lastProgress[tab.id] ?: 0)
            .put("canGoBack", tab.canGoBack)
            .put("canGoForward", tab.canGoForward)
            .put("isSecure", tab.isSecure)
            .put("desktopMode", tab.desktopMode)
        for (k in extra.keys()) o.put(k, extra.get(k))
        return o.toString()
    }

    private fun emitState(tab: BrowserTabManager.Tab) {
        if (tab.spatialId >= 0) emit(stateJson(tab))
    }

    private fun result(id: Int?, ok: Boolean, error: String? = null) {
        if (id == null) return
        val o = JSONObject()
            .put("type", "result")
            .put("id", id)
            .put("ok", ok)
        if (error != null) o.put("error", error)
        emit(o.toString())
    }

    // ------------------------------------------------------------ commands
    fun openWindow(requestId: Int?, windowId: Int, url: String, privateMode: Boolean = false) {
        if (windowId < 0) {
            result(requestId, false, "Invalid window ID")
            return
        }
        if (!BrowserPureUtils.isSafeNavigationUrl(url)) {
            result(requestId, false, "Blocked URL scheme")
            return
        }
        val existing = tabForWindow(windowId)
        val tab = existing ?: tabManager.addTab(url, privateMode = privateMode).also { created ->
            created.spatialId = windowRegistry.bindRequested(windowId, created.id)
        }
        val view = engine.viewForTab(tab, overlayContainer)
        viewByTab[tab.id] = view
        view.visibility = View.VISIBLE
        if (existing == null || existing.url != url) {
            engine.load(tab, url)
        }
        tabManager.persist()
        result(requestId, true)
        emitState(tab)
    }

    fun navigate(requestId: Int?, windowId: Int, url: String) {
        if (!BrowserPureUtils.isSafeNavigationUrl(url)) {
            result(requestId, false, "Blocked URL scheme")
            return
        }
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.load(tab, url)
        result(requestId, true)
    }

    fun goBack(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.goBack(tab)
        result(requestId, true)
    }

    fun goForward(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.goForward(tab)
        result(requestId, true)
    }

    fun reload(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.reload(tab)
        result(requestId, true)
    }

    fun stopLoading(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.stop(tab)
        result(requestId, true)
    }

    fun setActive(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        tab.session?.setActive(true)
        tab.session?.setFocused(true)
        viewByTab[tab.id]?.bringToFront()
        result(requestId, true)
    }

    fun setDesktopMode(requestId: Int?, windowId: Int, enabled: Boolean) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.setDesktopMode(tab, enabled)
        result(requestId, true)
        emitState(tab)
    }

    fun closeWindow(requestId: Int?, windowId: Int) {
        val tabId = windowRegistry.unbindWindow(windowId)
        if (tabId != null) {
            val index = tabManager.tabs.indexOfFirst { it.id == tabId }
            if (index >= 0) {
                val closed = tabManager.closeTab(index)
                if (closed != null) {
                    viewByTab.remove(closed.id)
                    lastProgress.remove(closed.id)
                    engine.closeSession(closed)
                }
            }
        }
        result(requestId, true)
    }

    fun minimize(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        viewByTab[tab.id]?.visibility = View.GONE
        tab.session?.setActive(false)
        result(requestId, true)
    }

    fun restore(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        val view = viewByTab[tab.id] ?: engine.viewForTab(tab, overlayContainer).also { viewByTab[tab.id] = it }
        view.visibility = View.VISIBLE
        view.bringToFront()
        tab.session?.setActive(true)
        result(requestId, true)
        emitState(tab)
    }

    fun setRect(requestId: Int?, windowId: Int, left: Int, top: Int, width: Int, height: Int, visible: Boolean) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        val view = viewByTab[tab.id] ?: run {
            result(requestId, false, "No native view")
            return
        }
        val safeW = width.coerceIn(0, MAX_RECT)
        val safeH = height.coerceIn(0, MAX_RECT)
        val density = activity.resources.displayMetrics.density
        val lp = (view.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(safeW, safeH)
        lp.width = (safeW * density).toInt().coerceIn(0, MAX_RECT_PX)
        lp.height = (safeH * density).toInt().coerceIn(0, MAX_RECT_PX)
        lp.leftMargin = (left.coerceIn(-MAX_RECT, MAX_RECT) * density).toInt()
        lp.topMargin = (top.coerceIn(-MAX_RECT, MAX_RECT) * density).toInt()
        lp.gravity = Gravity.TOP or Gravity.START
        view.layoutParams = lp
        view.visibility = if (visible && safeW > 0 && safeH > 0) View.VISIBLE else View.GONE
        result(requestId, true)
    }

    fun setFullscreen(requestId: Int?, windowId: Int, enabled: Boolean) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        val view = viewByTab[tab.id] ?: run {
            result(requestId, false, "No native view yet")
            return
        }
        val lp = (view.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (enabled) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.FILL
            lp.leftMargin = 0
            lp.topMargin = 0
            view.bringToFront()
        } else {
            lp.gravity = Gravity.TOP or Gravity.START
        }
        view.layoutParams = lp
        view.visibility = View.VISIBLE
        result(requestId, true)
    }

    fun findInWindow(requestId: Int?, windowId: Int, query: String, forward: Boolean) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.find(tab, query, forward)
        result(requestId, true)
    }

    fun clearFindInWindow(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        engine.clearFind(tab)
        result(requestId, true)
    }

    fun setAppearance(requestId: Int?, mode: String) {
        store.appearanceMode = mode
        GeckoRuntimeManager.applyAppearance(mode)
        result(requestId, true)
    }

    fun clearBrowsingData(requestId: Int?) {
        historyManager.clear()
        val rt = GeckoRuntimeManager.peek()
        if (rt == null) {
            result(requestId, true)
            return
        }
        profileManager.clearBrowsingData(rt) { ok, err ->
            result(requestId, ok, err)
        }
    }

    fun emitDownloadsList(requestId: Int?) {
        val arr = JSONArray()
        for (d in store.downloads().take(50)) {
            arr.put(
                JSONObject()
                    .put("id", d.id)
                    .put("name", d.name)
                    .put("url", d.url)
                    .put("mimeType", d.mimeType)
                    .put("sizeBytes", d.sizeBytes)
                    .put("status", d.status)
                    .put("timestampMs", d.timestampMs),
            )
        }
        val o = JSONObject()
            .put("type", "downloads")
            .put("items", arr)
        emit(o.toString())
        result(requestId, true)
    }

    fun openStandaloneBrowser(requestId: Int?) {
        try {
            activity.startActivity(Intent(activity, GeckoBrowserActivity::class.java))
            result(requestId, true)
        } catch (t: Throwable) {
            result(requestId, false, t.message ?: "Unable to launch browser")
        }
    }

    // ------------------------------------------------------------- lifecycle
    fun onPause() {
        for (tab in tabManager.tabs) {
            tab.session?.setActive(false)
            tab.session?.flushSessionState()
        }
        tabManager.persist()
    }

    fun onResume() {
        for (tab in tabManager.tabs) {
            if (viewByTab[tab.id]?.visibility == View.VISIBLE) {
                tab.session?.setActive(true)
            }
        }
    }

    fun onDestroy() {
        permissionManager.cancelPending()
        for (tab in tabManager.tabs.toList()) {
            try {
                engine.closeSession(tab)
            } catch (_: Throwable) {
                // runtime teardown races process death
            }
        }
        viewByTab.clear()
        lastProgress.clear()
        windowRegistry.clear()
    }

    fun onFileResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST_FILE) return
        if (resultCode != Activity.RESULT_OK || data == null) {
            engine.cancelFilePrompt()
            return
        }
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) engine.cancelFilePrompt() else engine.confirmFilePrompt(uris.toTypedArray())
    }

    private val hostListener = object : BrowserEngine.Listener {
        override fun onLocation(tabId: Int, url: String) {
            tabManager.tabById(tabId)?.let { emitState(it) }
        }

        override fun onTitle(tabId: Int, title: String) {
            tabManager.tabById(tabId)?.let { emitState(it) }
        }

        override fun onProgress(tabId: Int, progress: Int) {
            val prev = lastProgress[tabId] ?: 0
            if (progress == prev) return
            lastProgress[tabId] = progress
            if (progress == 100 || progress == 0 || kotlin.math.abs(progress - prev) >= 10) {
                tabManager.tabById(tabId)?.let { emitState(it) }
            }
        }

        override fun onPageStarted(tabId: Int, url: String) {
            tabManager.tabById(tabId)?.let { emitState(it) }
        }

        override fun onPageFinished(tabId: Int, success: Boolean) {
            val tab = tabManager.tabById(tabId) ?: return
            if (success && !tab.privateMode) historyManager.record(tab.url, tab.title.ifBlank { tab.url })
            emitState(tab)
        }

        override fun onNavState(tabId: Int) {
            tabManager.tabById(tabId)?.let { emitState(it) }
        }

        override fun onSecurityChange(tabId: Int, isSecure: Boolean) {
            tabManager.tabById(tabId)?.let { emitState(it) }
        }

        override fun onFindResult(tabId: Int, current: Int, total: Int, found: Boolean) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tab.spatialId < 0) return
            emit(
                JSONObject()
                    .put("type", "find")
                    .put("windowId", tab.spatialId)
                    .put("current", current)
                    .put("total", total)
                    .put("found", found)
                    .toString(),
            )
        }

        override fun onFullscreen(fullscreen: Boolean) {
            // TS spatial UI owns fullscreen presentation.
        }

        override fun onExternalScheme(uri: String) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            } catch (_: Throwable) {
                // no handler app available
            }
        }

        override fun onContextMenu(tabId: Int, linkUri: String?, srcUri: String?) {
            // Native context menu handled in standalone GeckoBrowserActivity;
            // long-press text selection remains active in spatial overlays.
        }

        override fun onCrash(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            engine.discardSession(tab)
            emit(
                JSONObject()
                    .put("type", "state")
                    .put("windowId", tab.spatialId)
                    .put("error", "Page crashed — tap reload to restore")
                    .toString(),
            )
        }

        override fun onCloseRequest(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            val wid = windowRegistry.unbindTab(tabId) ?: tab.spatialId
            val idx = tabManager.tabs.indexOf(tab)
            if (idx >= 0) {
                tabManager.closeTab(idx)
                viewByTab.remove(tab.id)
                lastProgress.remove(tab.id)
                engine.closeSession(tab)
            }
            if (wid >= 0) {
                emit(
                    JSONObject()
                        .put("type", "closed")
                        .put("windowId", wid)
                        .toString(),
                )
            }
        }

        override fun onLoadError(tabId: Int, uri: String) {
            val tab = tabManager.tabById(tabId) ?: return
            emit(
                JSONObject()
                    .put("type", "state")
                    .put("windowId", tab.spatialId)
                    .put("url", uri)
                    .put("title", tab.title)
                    .put("loading", false)
                    .put("error", "Load failed: $uri")
                    .toString(),
            )
        }

        override fun onDownload(name: String, ok: Boolean) {
            // Detailed download events are emitted via downloadManager.listener.
        }

        override fun onPopup(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            val assigned = windowRegistry.allocatePopup(tab.id)
            tab.spatialId = assigned
            val view = engine.viewForTab(tab, overlayContainer)
            viewByTab[tab.id] = view
            view.visibility = View.GONE // TS positions and reveals it via rect sync
            tabManager.persist()
            emit(
                JSONObject()
                    .put("type", "popup")
                    .put("windowId", assigned)
                    .put("url", tab.url)
                    .toString(),
            )
        }

        override fun onDownloadBlocked() {}

        override fun onFilePrompt(mimeTypes: Array<String>?, multiple: Boolean) {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimeTypes?.firstOrNull() ?: "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
            }
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, REQUEST_FILE)
            } catch (_: Throwable) {
                engine.cancelFilePrompt()
            }
        }
    }

    init {
        engine.listener = hostListener
    }

    companion object {
        const val REQUEST_FILE = 0xB44
        const val MAX_RECT = 10000
        const val MAX_RECT_PX = 20000
    }
}
