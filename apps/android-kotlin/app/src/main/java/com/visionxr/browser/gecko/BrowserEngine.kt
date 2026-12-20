package com.visionxr.browser.gecko

import android.net.Uri
import android.view.ViewGroup
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * Engine boundary between browser UI surfaces (GeckoBrowserActivity and
 * SpatialBrowserHost) and GeckoBrowserEngine. All callbacks arrive on the
 * UI thread.
 */
interface BrowserEngine {

    interface Listener {
        fun onLocation(tabId: Int, url: String)
        fun onTitle(tabId: Int, title: String)
        fun onProgress(tabId: Int, progress: Int)
        fun onPageStarted(tabId: Int, url: String)
        fun onPageFinished(tabId: Int, success: Boolean)
        fun onNavState(tabId: Int)
        fun onSecurityChange(tabId: Int, isSecure: Boolean) {}
        fun onFindResult(tabId: Int, current: Int, total: Int, found: Boolean) {}
        fun onFullscreen(fullscreen: Boolean)
        fun onExternalScheme(uri: String)
        fun onContextMenu(tabId: Int, linkUri: String?, srcUri: String?)
        fun onCrash(tabId: Int)
        fun onCloseRequest(tabId: Int)
        fun onLoadError(tabId: Int, uri: String)
        fun onDownload(name: String, ok: Boolean)
        fun onPopup(tabId: Int)
        fun onDownloadBlocked()
        /** File picker needed: mimeTypes may be null (any), multiple = allow multi-select. */
        fun onFilePrompt(mimeTypes: Array<String>?, multiple: Boolean)
    }

    var listener: Listener?

    /** Adds the engine's native view into the host container. */
    fun attachTo(container: ViewGroup)

    /** Makes [tab]'s session the visible one (creating/restoring as needed). */
    fun activateTab(tab: BrowserTabManager.Tab)

    /**
     * Multi-window spatial mode: returns a dedicated GeckoView for [tab]
     * (created once, attached to [container], session set). Used by the
     * spatial overlay host so several windows can be visible at once.
     */
    fun viewForTab(tab: BrowserTabManager.Tab, container: ViewGroup): GeckoView

    /**
     * Creates and opens a session for [tab] without attaching it.
     * When [loadInitial] is false the caller (Gecko) performs the load
     * itself — used for popup tabs (NavigationDelegate.onNewSession).
     */
    fun openSessionForTab(tab: BrowserTabManager.Tab, loadInitial: Boolean = true): GeckoSession

    /** Discards the live session but keeps saved state + URL for restore. */
    fun discardSession(tab: BrowserTabManager.Tab)

    /** Permanently closes the live session (tab is going away). */
    fun closeSession(tab: BrowserTabManager.Tab)

    fun load(tab: BrowserTabManager.Tab, url: String)
    fun goBack(tab: BrowserTabManager.Tab)
    fun goForward(tab: BrowserTabManager.Tab)
    fun reload(tab: BrowserTabManager.Tab)
    fun stop(tab: BrowserTabManager.Tab)

    /** Desktop/mobile UA + viewport mode toggle (preserves tab history). */
    fun setDesktopMode(tab: BrowserTabManager.Tab, enabled: Boolean)

    fun find(tab: BrowserTabManager.Tab, query: String, forward: Boolean)
    fun clearFind(tab: BrowserTabManager.Tab)

    /** Completes a pending file prompt (activity picked files). */
    fun confirmFilePrompt(uris: Array<Uri>)
    fun cancelFilePrompt()
}
