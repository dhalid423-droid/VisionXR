package com.visionxr.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import com.visionxr.browser.BrowserPureUtils
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse

/**
 * GeckoView-backed BrowserEngine: one GeckoSession per tab. Supports both
 * single-view standalone mode (attachTo / activateTab) and multi-view
 * spatial overlay mode (viewForTab).
 *
 * Security invariants:
 *  - Only http/https/about load in-page; tel/mailto/sms/geo/market open
 *    external intents; javascript:/data:/file:/content:/blob: and unknown
 *    schemes are denied.
 *  - No JavaScript bridge is ever registered on GeckoView sessions.
 *  - SSL errors fail closed (GeckoView error pages — never bypassed).
 *  - Popups (onNewSession) become real child tabs.
 *  - Downloads arrive via onExternalResponse and stream via the bounded
 *    BrowserDownloadManager.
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

    private val geckoView = GeckoView(activity).apply {
        coverUntilFirstPaint(Color.rgb(18, 20, 26))
    }
    private val tabViews = HashMap<Int, GeckoView>()

    private data class PendingFilePrompt(
        val prompt: GeckoSession.PromptDelegate.FilePrompt,
        val result: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>,
    )

    private val filePromptQueue = ArrayDeque<PendingFilePrompt>()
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
        if (geckoView.session !== session) {
            geckoView.setSession(session)
        }
    }

    override fun viewForTab(tab: BrowserTabManager.Tab, container: ViewGroup): GeckoView {
        val view = tabViews.getOrPut(tab.id) {
            GeckoView(activity).apply {
                coverUntilFirstPaint(Color.rgb(18, 20, 26))
            }
        }
        if (view.parent !== container) {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(view)
        }
        val session = openSessionForTab(tab)
        session.setActive(true)
        session.setFocused(true)
        if (view.session !== session) {
            view.setSession(session)
        }
        view.tag = session
        return view
    }

    override fun openSessionForTab(tab: BrowserTabManager.Tab, loadInitial: Boolean): GeckoSession {
        tab.session?.let { existing ->
            if (existing.isOpen) return existing
        }
        val settings = profileManager.sessionSettings(tab.privateMode, tab.desktopMode)
        val session = GeckoSession(settings)
        session.navigationDelegate = navDelegate
        session.progressDelegate = progressDelegate
        session.contentDelegate = contentDelegate
        session.permissionDelegate = permissionDelegate
        session.promptDelegate = promptDelegate
        session.finder.displayFlags = GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL
        session.open(runtime)
        tab.session = session
        val state = tab.savedState
        when {
            state != null -> session.restoreState(state)
            loadInitial && tab.url.isNotBlank() -> session.loadUri(tab.url)
        }
        return session
    }

    override fun discardSession(tab: BrowserTabManager.Tab) {
        val session = tab.session ?: return
        try {
            if (geckoView.session === session) geckoView.releaseSession()
            tabViews[tab.id]?.let { view ->
                if (view.session === session) view.releaseSession()
            }
            session.setActive(false)
            session.close()
        } catch (_: Throwable) {
            // closing an already-dead session must not abort teardown
        }
        tab.session = null
    }

    override fun closeSession(tab: BrowserTabManager.Tab) {
        tabViews.remove(tab.id)?.let { view ->
            try {
                if (view.session != null) view.releaseSession()
            } catch (_: Throwable) {
                // ignore
            }
            (view.parent as? ViewGroup)?.removeView(view)
        }
        discardSession(tab)
        tab.savedState = null
    }

    override fun load(tab: BrowserTabManager.Tab, url: String) {
        if (!BrowserPureUtils.isSafeNavigationUrl(url)) return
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
        val session = tab.session
        if (session != null && session.isOpen) {
            // Live switch keeps back/forward history intact.
            session.settings.setUserAgentMode(
                if (enabled) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE,
            )
            session.settings.setViewportMode(
                if (enabled) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE,
            )
            session.reload()
        } else {
            tabManager.persist()
        }
    }

    override fun find(tab: BrowserTabManager.Tab, query: String, forward: Boolean) {
        val finder = tab.session?.finder ?: return
        if (query.isEmpty()) {
            finder.clear()
            listener?.onFindResult(tab.id, 0, 0, false)
            return
        }
        val flags = if (forward) GeckoSession.FINDER_FIND_FORWARD else GeckoSession.FINDER_FIND_BACKWARDS
        finder.find(query, flags).accept(
            { res ->
                if (res != null) {
                    listener?.onFindResult(tab.id, res.current, res.total, res.found)
                }
            },
            { _ -> listener?.onFindResult(tab.id, 0, 0, false) },
        )
    }

    override fun clearFind(tab: BrowserTabManager.Tab) {
        tab.session?.finder?.clear()
        listener?.onFindResult(tab.id, 0, 0, false)
    }

    override fun confirmFilePrompt(uris: Array<Uri>) {
        val pending = filePromptQueue.removeFirstOrNull() ?: return
        pending.result.complete(pending.prompt.confirm(activity.applicationContext, uris))
        dispatchNextFilePrompt()
    }

    override fun cancelFilePrompt() {
        val pending = filePromptQueue.removeFirstOrNull() ?: return
        pending.result.complete(pending.prompt.dismiss())
        dispatchNextFilePrompt()
    }

    private fun dispatchNextFilePrompt() {
        val next = filePromptQueue.firstOrNull() ?: return
        val multiple = next.prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
        listener?.onFilePrompt(next.prompt.mimeTypes, multiple)
    }

    // ---------------------------------------------------------- delegates
    private val navDelegate = object : GeckoSession.NavigationDelegate {
        override fun onLocationChange(
            session: GeckoSession,
            url: String?,
            perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
            hasUserGesture: Boolean,
        ) {
            val tab = tabManager.tabForSession(session) ?: return
            val safe = url ?: return
            tab.url = safe
            tab.isSecure = safe.startsWith("https://", ignoreCase = true)
            listener?.onLocation(tab.id, safe)
        }

        override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
            tabManager.tabForSession(session)?.let {
                it.canGoBack = canGoBack
                listener?.onNavState(it.id)
            }
        }

        override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
            tabManager.tabForSession(session)?.let {
                it.canGoForward = canGoForward
                listener?.onNavState(it.id)
            }
        }

        override fun onLoadRequest(
            session: GeckoSession,
            request: GeckoSession.NavigationDelegate.LoadRequest,
        ): GeckoResult<AllowOrDeny>? {
            val uri = request.uri
            val scheme = try {
                Uri.parse(uri).scheme?.lowercase()
            } catch (_: Throwable) {
                null
            }
            return when {
                BrowserPureUtils.isSafeNavigationUrl(uri) -> null // allow
                scheme != null && scheme in externalSchemes -> {
                    listener?.onExternalScheme(uri)
                    GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                else -> GeckoResult.fromValue(AllowOrDeny.DENY)
            }
        }

        override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
            val parent = tabManager.tabForSession(session) ?: return null
            val safeUrl = if (BrowserPureUtils.isSafeNavigationUrl(uri)) uri else "about:blank"
            val child = tabManager.addTab(
                url = safeUrl,
                privateMode = parent.privateMode,
                desktopMode = parent.desktopMode,
                group = parent.group,
            )
            val childSession = openSessionForTab(child, loadInitial = false)
            listener?.onPopup(child.id)
            return GeckoResult.fromValue(childSession)
        }

        override fun onLoadError(
            session: GeckoSession,
            uri: String?,
            error: WebRequestError,
        ): GeckoResult<String>? {
            val tab = tabManager.tabForSession(session) ?: return null
            tab.loading = false
            listener?.onLoadError(tab.id, uri ?: "")
            return null
        }
    }

    private val progressDelegate = object : GeckoSession.ProgressDelegate {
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

        override fun onSecurityChange(
            session: GeckoSession,
            securityInfo: GeckoSession.ProgressDelegate.SecurityInformation,
        ) {
            val tab = tabManager.tabForSession(session) ?: return
            tab.isSecure = securityInfo.isSecure
            listener?.onSecurityChange(tab.id, securityInfo.isSecure)
        }

        override fun onSessionStateChange(session: GeckoSession, sessionState: GeckoSession.SessionState) {
            tabManager.tabForSession(session)?.savedState = sessionState
        }
    }

    private val contentDelegate = object : GeckoSession.ContentDelegate {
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

        override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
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

    private val permissionDelegate = object : GeckoSession.PermissionDelegate {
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

    private val promptDelegate = object : GeckoSession.PromptDelegate {
        override fun onFilePrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.FilePrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
            filePromptQueue.addLast(PendingFilePrompt(prompt, result))
            if (filePromptQueue.size == 1) {
                dispatchNextFilePrompt()
            }
            return result
        }

        override fun onAlertPrompt(
            session: GeckoSession,
            prompt: GeckoSession.PromptDelegate.AlertPrompt,
        ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
            if (!usable()) return GeckoResult.fromValue(prompt.dismiss())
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
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * activity.resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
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
    }

    private fun usable(): Boolean = !activity.isFinishing && !activity.isDestroyed

    fun externalIntent(uri: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
}
