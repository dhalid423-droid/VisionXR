package com.visionxr.browser.gecko

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.visionxr.browser.BrowserStore
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession

/**
 * Hosts GeckoView as live native overlays inside the TS spatial UI.
 *
 * The TS spatial window manager owns positioning/drag/resize/minimize
 * in 3D; this host mirrors the *projected screen rect* of each spatial
 * browser window with a real GeckoView (one per window, created by
 * GeckoBrowserEngine.viewForTab). The overlay is axis-aligned 2D — it
 * cannot follow CSS3D perspective skew — so the TS side hides it when
 * a panel turns edge-on (see README "Spatial rendering" limitation).
 * Content is live GeckoView rendering, never screenshots.
 *
 * Mapping: TS WinRec.id (0 = main web panel) -> BrowserTabManager.Tab
 * (Tab.spatialId). All public methods are main-thread only; the bridge
 * posts onto the UI thread before calling in.
 */
class SpatialBrowserHost(
    private val activity: Activity,
    private val overlayContainer: FrameLayout,
    private val store: BrowserStore,
    private val emit: (json: String) -> Unit,
) {
    val tabManager = BrowserTabManager(store)
    val permissionManager = BrowserPermissionManager(activity)
    private val historyManager = BrowserHistoryManager(store)

    private val engine: GeckoBrowserEngine
    private var nextSpatialId = 1
    private val lastProgress = HashMap<Int, Int>()

    init {
        val runtime = GeckoRuntimeManager.get(activity)
        val profileManager = BrowserProfileManager()
        val downloadManager = BrowserDownloadManager(activity, store)
        engine = GeckoBrowserEngine(activity, runtime, tabManager, profileManager, permissionManager, downloadManager)
        tabManager.restore()
    }

    private fun tabForWindow(windowId: Int): BrowserTabManager.Tab? =
        tabManager.tabs.firstOrNull { it.spatialId == windowId }

    private fun stateJson(tab: BrowserTabManager.Tab, extra: JSONObject = JSONObject()): String {
        val o = JSONObject()
        o.put("type", "state")
        o.put("windowId", tab.spatialId)
        o.put("url", tab.url)
        o.put("title", tab.title)
        o.put("loading", tab.loading)
        o.put("progress", lastProgress[tab.id] ?: 0)
        o.put("canGoBack", tab.canGoBack)
        o.put("canGoForward", tab.canGoForward)
        for (k in extra.keys()) o.put(k, extra.get(k))
        return o.toString()
    }

    private fun emitState(tab: BrowserTabManager.Tab) {
        emit(stateJson(tab))
    }

    private fun result(id: Int?, ok: Boolean, error: String? = null) {
        if (id == null) return
        val o = JSONObject()
        o.put("type", "result")
        o.put("id", id)
        o.put("ok", ok)
        if (error != null) o.put("error", error)
        emit(o.toString())
    }

    // ------------------------------------------------------------ commands
    fun openWindow(requestId: Int?, windowId: Int, url: String, privateMode: Boolean = false) {
        if (!isSafeUrl(url)) {
            result(requestId, false, "Blocked URL scheme")
            return
        }
        val existing = tabForWindow(windowId)
        if (windowId > 0) nextSpatialId = maxOf(nextSpatialId, windowId + 1)
        val tab = existing ?: tabManager.addTab(url, privateMode = privateMode).also {
            if (windowId == 0) it.spatialId = 0 else it.spatialId = windowId.coerceAtLeast(nextSpatialId++)
        }
        val view = engine.viewForTab(tab, overlayContainer)
        view.visibility = View.VISIBLE
        if (existing == null || existing.url != url) {
            engine.load(tab, url)
        }
        tabManager.persist()
        result(requestId, true)
        emitState(tab)
    }

    fun navigate(requestId: Int?, windowId: Int, url: String) {
        if (!isSafeUrl(url)) {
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
        tabForWindow(windowId)?.let { engine.goBack(it) }
        result(requestId, true)
    }

    fun goForward(requestId: Int?, windowId: Int) {
        tabForWindow(windowId)?.let { engine.goForward(it) }
        result(requestId, true)
    }

    fun reload(requestId: Int?, windowId: Int) {
        tabForWindow(windowId)?.let { engine.reload(it) }
        result(requestId, true)
    }

    fun stopLoading(requestId: Int?, windowId: Int) {
        tabForWindow(windowId)?.let { engine.stop(it) }
        result(requestId, true)
    }

    fun setActive(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        tab.session?.setActive(true)
        tab.session?.setFocused(true)
        result(requestId, true)
    }

    fun closeWindow(requestId: Int?, windowId: Int) {
        val index = tabManager.tabs.indexOfFirst { it.spatialId == windowId }
        if (index >= 0) {
            val closed = tabManager.closeTab(index)
            if (closed != null) engine.closeSession(closed)
        }
        result(requestId, true)
    }

    fun minimize(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        viewOf(tab)?.visibility = View.GONE
        tab.session?.setActive(false)
        result(requestId, true)
    }

    fun restore(requestId: Int?, windowId: Int) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        viewOf(tab)?.visibility = View.VISIBLE
        tab.session?.setActive(true)
        result(requestId, true)
        emitState(tab)
    }

    fun setRect(requestId: Int?, windowId: Int, left: Int, top: Int, width: Int, height: Int, visible: Boolean) {
        val tab = tabForWindow(windowId) ?: return
        val view = viewOf(tab) ?: return
        val lp = view.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(width, height)
        lp.width = width.coerceIn(0, MAX_RECT)
        lp.height = height.coerceIn(0, MAX_RECT)
        lp.leftMargin = left.coerceIn(-MAX_RECT, MAX_RECT)
        lp.topMargin = top.coerceIn(-MAX_RECT, MAX_RECT)
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        view.layoutParams = lp
        view.visibility = if (visible && width > 0 && height > 0) View.VISIBLE else View.GONE
        if (requestId != null) result(requestId, true)
    }

    fun setFullscreen(requestId: Int?, windowId: Int, enabled: Boolean) {
        val tab = tabForWindow(windowId) ?: run {
            result(requestId, false, "Unknown window")
            return
        }
        val view = viewOf(tab) ?: run {
            result(requestId, false, "No native view yet")
            return
        }
        val lp = view.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (enabled) {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = android.view.Gravity.FILL
            lp.leftMargin = 0
            lp.topMargin = 0
        } else {
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        }
        view.layoutParams = lp
        view.visibility = View.VISIBLE
        result(requestId, true)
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
            if ((tab.session?.parentViewVisible() ?: false)) tab.session?.setActive(true)
        }
    }

    fun onDestroy() {
        for (tab in tabManager.tabs.toList()) {
            try {
                engine.closeSession(tab)
            } catch (t: Throwable) {
                // runtime teardown races process death; ignore
            }
        }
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

    private fun viewOf(tab: BrowserTabManager.Tab): View? {
        for (i in 0 until overlayContainer.childCount) {
            val child = overlayContainer.getChildAt(i)
            val session = tab.session ?: return null
            // GeckoView exposes its session via getSession() in newer APIs;
            // fall back to tag matching done at attach time (see below).
            if (child.tag == session) return child
        }
        return null
    }

    private fun GeckoSession.parentViewVisible(): Boolean {
        val v = tabManager.tabs.firstOrNull { it.session === this }?.let { viewOf(it) }
        return v?.visibility == View.VISIBLE
    }

    private fun isSafeUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val scheme = try {
            Uri.parse(url).scheme?.lowercase()
        } catch (t: Throwable) {
            null
        }
        return scheme == "http" || scheme == "https" || scheme == "about"
    }

    private val HostListener = object : BrowserEngine.Listener {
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

        override fun onFullscreen(fullscreen: Boolean) {
            // TS spatial UI owns fullscreen presentation; nothing to do here
            // beyond keeping the native overlay visible/full.
        }

        override fun onExternalScheme(uri: String) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            } catch (t: Throwable) {
                // no handler app — ignore silently
            }
        }

        override fun onContextMenu(tabId: Int, linkUri: String?, srcUri: String?) {
            // Spatial host has no context-menu UI; long-press selection in
            // Gecko still works. Documented limitation.
        }

        override fun onCrash(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            engine.discardSession(tab)
            val o = JSONObject()
            o.put("type", "state")
            o.put("windowId", tab.spatialId)
            o.put("error", "Page crashed — restored")
            emit(o.toString())
            // Recreate lazily on next activate/rect sync from TS.
        }

        override fun onCloseRequest(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            val idx = tabManager.tabs.indexOf(tab)
            if (idx >= 0) {
                tabManager.closeTab(idx)
                engine.closeSession(tab)
            }
        }

        override fun onLoadError(tabId: Int, uri: String) {
            val tab = tabManager.tabById(tabId) ?: return
            val o = JSONObject()
            o.put("type", "state")
            o.put("windowId", tab.spatialId)
            o.put("url", uri)
            o.put("title", tab.title)
            o.put("loading", false)
            o.put("error", "Load failed: $uri")
            emit(o.toString())
        }

        override fun onDownload(name: String, ok: Boolean) {
            val o = JSONObject()
            o.put("type", "download")
            o.put("name", name)
            o.put("ok", ok)
            emit(o.toString())
        }

        override fun onPopup(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            tab.spatialId = nextSpatialId++
            val o = JSONObject()
            o.put("type", "popup")
            o.put("windowId", tab.spatialId)
            o.put("url", tab.url)
            emit(o.toString())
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
            } catch (t: Throwable) {
                engine.cancelFilePrompt()
            }
        }
    }

    // Second init block: runs after HostListener property is initialized
    // (property initializers and init blocks run in textual order).
    init {
        engine.listener = HostListener
    }

    companion object {
        const val REQUEST_FILE = 0xB44
        const val MAX_RECT = 10000
    }
}
