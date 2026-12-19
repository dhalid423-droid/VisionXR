package com.visionxr.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.widget.EditText
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * GeckoView-backed BrowserEngine: one GeckoSession per tab, single
 * GeckoView in the host container (setSession on tab switch), delegates
 * wired per session. Scheme policy mirrors the WebView fallback browser:
 * http/https/about load in-page; tel/mailto/sms/geo/market go external;
 * javascript:/data:/file:/content:/blob: and anything else is denied.
 * Popups (onNewSession) become real child tabs. Downloads arrive via
 * onExternalResponse and are streamed to disk by BrowserDownloadManager.
 */
class GeckoBrowserEngine(
    private val activity: Activity,
    private val runtime: GeckoRuntime,
    private val tabManager: BrowserTabManager,
    private val profileManager: BrowserProfileManager,
    private val permissionManager: BrowserPermissionManager,
    private val downloadManager: BrowserDownloadManager,
) : BrowserEngine {

    override var listener: BrowserEngine.Listener? = null

    private val geckoView = GeckoView(activity)
    private val tabViews = HashMap<Int, GeckoView>()
    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    private val externalSchemes = setOf("tel", "mailto", "sms", "geo", "market")

    // ------------------------------------------------------------- engine
    override fun attachTo(container: ViewGroup) {
        if (geckoView.parent !== container) {
            (geckoView.parent as? ViewGroup)?.removeView(geckoView)
            container.addView(geckoView, 0)
        }
    }

    override fun activateTab(tab: BrowserTabManager.Tab) {
        val session = openSessionForTab(tab)
        for (t in tabManager.tabs) {
            if (t !== tab) t.session?.setActive(false)
        }
        session.setActive(true)
        session.setFocused(true)
        geckoView.setSession(session)
    }

    override fun viewForTab(tab: BrowserTabManager.Tab, container: ViewGroup): GeckoView {
        val view = tabViews.getOrPut(tab.id) { GeckoView(activity) }
        if (view.parent !== container) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(view)
        }
        val session = openSessionForTab(tab)
        session.setActive(true)
        session.setFocused(true)
        view.setSession(session)
        view.tag = session
        return view
    }

    override fun openSessionForTab(tab: BrowserTabManager.Tab, loadInitial: Boolean): GeckoSession {
        tab.session?.let { existing ->
            if (existing.isOpen()) return existing
        }
        val settings = profileManager.sessionSettings(tab.privateMode, tab.desktopMode)
        val session = GeckoSession(settings)
        session.setNavigationDelegate(NavDelegate)
        session.setProgressDelegate(ProgressDelegateImpl)
        session.setContentDelegate(ContentDelegateImpl)
        session.setPermissionDelegate(PermissionDelegateImpl)
        session.setPromptDelegate(PromptDelegateImpl)
        session.open(runtime)
        tab.session = session
        val state = tab.savedState
        when {
            state != null -> session.restoreState(state)
            loadInitial && tab.url.isNotBlank() -> session.loadUri(tab.url)
            else -> Unit
        }
        return session
    }

    override fun discardSession(tab: BrowserTabManager.Tab) {
        tab.session?.let { session ->
            session.setActive(false)
            session.close()
        }
        tab.session = null
    }

    override fun closeSession(tab: BrowserTabManager.Tab) {
        tabViews.remove(tab.id)?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        discardSession(tab)
        tab.savedState = null
    }

    override fun load(tab: BrowserTabManager.Tab, url: String) {
        tab.url = url
        openSessionForTab(tab, loadInitial = false).loadUri(url)
    }

    override fun goBack(tab: BrowserTabManager.Tab) {
        tab.session?.goBack()
    }

    override fun goForward(tab: BrowserTabManager.Tab) {
        tab.session?.goForward()
    }

    override fun reload(tab: BrowserTabManager.Tab) {
        tab.session?.reload()
    }

    override fun stop(tab: BrowserTabManager.Tab) {
        tab.session?.stop()
    }

    override fun setDesktopMode(tab: BrowserTabManager.Tab, enabled: Boolean) {
        if (tab.desktopMode == enabled) return
        tab.desktopMode = enabled
        val wasActive = tabManager.activeTab === tab
        discardSession(tab)
        if (wasActive) activateTab(tab)
    }

    override fun find(tab: BrowserTabManager.Tab, query: String, forward: Boolean) {
        val finder = tab.session?.finder ?: return
        val flags = if (forward) GeckoSession.FINDER_FIND_FORWARD else GeckoSession.FINDER_FIND_BACKWARDS
        if (query.isEmpty()) finder.clear() else finder.find(query, flags)
    }

    override fun clearFind(tab: BrowserTabManager.Tab) {
        tab.session?.finder?.clear()
    }

    override fun confirmFilePrompt(uris: Array<Uri>) {
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt != null && result != null) {
            result.complete(prompt.confirm(activity.applicationContext, uris))
        }
    }

    override fun cancelFilePrompt() {
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt != null && result != null) {
            result.complete(prompt.dismiss())
        }
    }

    // ---------------------------------------------------------- delegates
    private val NavDelegate = object : GeckoSession.NavigationDelegate {
        override fun onLocationChange(
            session: GeckoSession,
            url: String?,
            perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
            hasUserGesture: Boolean,
        ) {
            val tab = tabManager.tabForSession(session) ?: return
            val safe = url ?: return
            tab.url = safe
            tab.loading = true
            listener?.onLocation(tab.id, safe)
        }

        override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
            tabManager.tabForSession(session)?.let { it.canGoBack = canGoBack; listener?.onNavState(it.id) }
        }

        override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
            tabManager.tabForSession(session)?.let { it.canGoForward = canGoForward; listener?.onNavState(it.id) }
        }

        override fun onLoadRequest(
            session: GeckoSession,
            request: GeckoSession.NavigationDelegate.LoadRequest,
        ): GeckoResult<AllowOrDeny>? {
            val uri = request.uri ?: return GeckoResult.fromValue(AllowOrDeny.DENY)
            val scheme = try {
                Uri.parse(uri).scheme?.lowercase()
            } catch (t: Throwable) {
                null
            }
            return when {
                scheme == "http" || scheme == "https" || scheme == "about" -> null // ALLOW (unhandled)
                scheme != null && scheme in externalSchemes -> {
                    listener?.onExternalScheme(uri)
                    GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                else -> GeckoResult.fromValue(AllowOrDeny.DENY)
            }
        }

        override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
            val parent = tabManager.tabForSession(session) ?: return null
            val child = tabManager.addTab(
                url = uri.ifBlank { "about:blank" },
                privateMode = parent.privateMode,
                desktopMode = parent.desktopMode,
            )
            val childSession = openSessionForTab(child, loadInitial = false)
            listener?.onPopup(child.id)
            return GeckoResult.fromValue(childSession)
        }

        override fun onLoadError(
            session: GeckoSession,
            uri: String?,
            error: org.mozilla.geckoview.WebRequestError,
        ): GeckoResult<String>? {
            val tab = tabManager.tabForSession(session) ?: return null
            tab.loading = false
            listener?.onLoadError(tab.id, uri ?: "")
            return null
        }
    }

    private val ProgressDelegateImpl = object : GeckoSession.ProgressDelegate {
        override fun onPageStart(session: GeckoSession, url: String) {
            val tab = tabManager.tabForSession(session) ?: return
            tab.loading = true
            listener?.onPageStarted(tab.id, url)
        }

        override fun onPageStop(session: GeckoSession, success: Boolean) {
            val tab = tabManager.tabForSession(session) ?: return
            tab.loading = false
            listener?.onPageFinished(tab.id, success)
        }

        override fun onProgressChange(session: GeckoSession, progress: Int) {
            val tab = tabManager.tabForSession(session) ?: return
            listener?.onProgress(tab.id, progress)
        }

        override fun onSessionStateChange(session: GeckoSession, sessionState: GeckoSession.SessionState) {
            tabManager.tabForSession(session)?.savedState = sessionState
        }
    }

    private val ContentDelegateImpl = object : GeckoSession.ContentDelegate {
        override fun onTitleChange(session: GeckoSession, title: String?) {
            val tab = tabManager.tabForSession(session) ?: return
            tab.title = title ?: ""
            listener?.onTitle(tab.id, tab.title)
        }

        override fun onFullScreen(session: GeckoSession, fullscreen: Boolean) {
            listener?.onFullscreen(fullscreen)
        }

        override fun onContextMenu(
            session: GeckoSession,
            screenX: Int,
            screenY: Int,
            element: GeckoSession.ContentDelegate.ContextElement,
        ) {
            val tab = tabManager.tabForSession(session) ?: return
            listener?.onContextMenu(tab.id, element.linkUri, element.srcUri)
        }

        override fun onExternalResponse(session: GeckoSession, response: org.mozilla.geckoview.WebResponse) {
            downloadManager.handleExternalResponse(response) { name, ok ->
                listener?.onDownload(name, ok)
            }
        }

        override fun onCrash(session: GeckoSession) {
            tabManager.tabForSession(session)?.let { listener?.onCrash(it.id) }
        }

        override fun onKill(session: GeckoSession) {
            tabManager.tabForSession(session)?.let { listener?.onCrash(it.id) }
        }

        override fun onCloseRequest(session: GeckoSession) {
            tabManager.tabForSession(session)?.let { listener?.onCloseRequest(it.id) }
        }
    }

    private val PermissionDelegateImpl = object : GeckoSession.PermissionDelegate {
        override fun onAndroidPermissionsRequest(
            session: GeckoSession,
            permissions: Array<String>?,
            callback: GeckoSession.PermissionDelegate.Callback,
        ) {
            permissionManager.onAndroidPermissionsRequest(permissions ?: emptyArray(), callback)
        }

        override fun onContentPermissionRequest(
            session: GeckoSession,
            perm: GeckoSession.PermissionDelegate.ContentPermission,
        ): GeckoResult<Int>? = permissionManager.onContentPermissionRequest(perm)

        override fun onMediaPermissionRequest(
            session: GeckoSession,
            uri: String,
            video: Array<GeckoSession.PermissionDelegate.MediaSource>?,
            audio: Array<GeckoSession.PermissionDelegate.MediaSource>?,
            callback: GeckoSession.PermissionDelegate.MediaCallback,
        ) {
            permissionManager.onMediaPermissionRequest(uri, video, audio, callback)
        }
    }

    private val PromptDelegateImpl = object : GeckoSession.PromptDelegate {
        override fun onFilePrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.FilePrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            pendingFilePrompt = prompt
            pendingFileResult = result
            val multiple = prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
            listener?.onFilePrompt(prompt.mimeTypes, multiple)
            return result
        }

        override fun onAlertPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.AlertPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
            // BasePrompt.confirm() is protected in the pinned 145 API; an
            // alert has no return value, so dismiss() on OK is equivalent.
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            AlertDialog.Builder(activity)
                .setTitle(prompt.title ?: "Alert")
                .setMessage(prompt.message ?: "")
                .setPositiveButton("OK") { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) }
                .setCancelable(false)
                .show()
            return result
        }

        override fun onButtonPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.ButtonPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
            // Show the dialog and answer synchronously is impossible; use a
            // deferred result completed by the button handlers.
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            AlertDialog.Builder(activity)
                .setTitle(prompt.title ?: "")
                .setMessage(prompt.message ?: "")
                .setPositiveButton("OK") { _, _ ->
                    result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                }
                .setNegativeButton("Cancel") { _, _ ->
                    result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                }
                .setOnCancelListener {
                    result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                }
                .show()
            return result
        }

        override fun onTextPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.TextPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            val input = EditText(activity).apply { setText(prompt.defaultValue ?: "") }
            AlertDialog.Builder(activity)
                .setTitle(prompt.title ?: "Input")
                .setMessage(prompt.message ?: "")
                .setView(input)
                .setPositiveButton("OK") { _, _ ->
                    result.complete(prompt.confirm(input.text.toString()))
                }
                .setNegativeButton("Cancel") { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) }
                .show()
            return result
        }

        override fun onAuthPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.AuthPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            val user = EditText(activity).apply { hint = "Username" }
            val pass = EditText(activity).apply {
                hint = "Password"
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(user)
                addView(pass)
            }
            AlertDialog.Builder(activity)
                .setTitle(prompt.title ?: "Sign in")
                .setMessage(prompt.message ?: "")
                .setView(box)
                .setPositiveButton("Sign in") { _, _ ->
                    result.complete(prompt.confirm(user.text.toString(), pass.text.toString()))
                }
                .setNegativeButton("Cancel") { _, _ -> result.complete(prompt.dismiss()) }
                .setOnCancelListener { result.complete(prompt.dismiss()) }
                .show()
            return result
        }

        override fun onChoicePrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.ChoicePrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            val leaves = mutableListOf<GeckoSession.PromptDelegate.ChoicePrompt.Choice>()
            fun collect(choices: Array<GeckoSession.PromptDelegate.ChoicePrompt.Choice>) {
                for (c in choices) {
                    val kids = c.items
                    if (kids.isNullOrEmpty()) leaves.add(c) else collect(kids)
                }
            }
            collect(prompt.choices)
            val labels = leaves.map { it.label ?: it.id }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle(prompt.title ?: prompt.message ?: "Select")
                .setItems(labels) { _, which ->
                    result.complete(prompt.confirm(leaves[which].id))
                }
                .setOnCancelListener { result.complete(prompt.dismiss()) }
                .show()
            return result
        }

        // onBeforeUnloadPrompt is intentionally not overridden: in the
        // pinned 145 API BasePrompt.confirm() is protected, and returning
        // null (Gecko's default) safely stays on the page.
    }

    private fun usable(): Boolean = !activity.isFinishing && !activity.isDestroyed

    // External scheme helper (kept for the activity's intent handling).
    fun externalIntent(uri: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
}
