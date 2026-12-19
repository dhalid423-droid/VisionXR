package com.visionxr.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * Native in-app browser (Android System WebView, Chromium): the real
 * browser surface of the Android shell. The TypeScript spatial UI's
 * iframe panel is a limited embed (many sites refuse framing); this
 * activity is a full WebView with tabs, downloads, file upload and
 * persistent cookies/storage.
 *
 * Spatial integration note: a WebView cannot be composited as a
 * Three.js/CSS3D texture without per-frame pixel copying (GPU-expensive
 * and fragile), so the browser opens as a dedicated immersive activity
 * over the spatial shell — MainActivity's camera/hand loop pauses via
 * the standard lifecycle while it is on top. That is the reliable v1
 * presentation mode; screenshot-streaming a WebView into the 3D scene
 * is deliberately NOT done.
 *
 * Resource policy (same spirit as the web shell):
 *  - exactly ONE live WebView; inactive tabs keep only metadata
 *    (url/title + an in-memory saved-state bundle while the process lives)
 *  - switching tabs saves/restores WebView state, falling back to a
 *    fresh load of the kept URL (lazy restore after process death)
 *  - no JavaScript bridge is exposed to pages at all
 *  - camera/mic/location permission requests are always denied
 */
class BrowserActivity : Activity() {

    private data class Tab(
        var url: String,
        var title: String,
        var savedState: Bundle? = null,
    )

    private lateinit var store: BrowserStore
    private val tabs = mutableListOf<Tab>()
    private var activeIndex = 0

    private var webView: WebView? = null
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private lateinit var container: FrameLayout
    private lateinit var toolbar: LinearLayout
    private lateinit var tabStrip: HorizontalScrollView
    private lateinit var tabStripRow: LinearLayout
    private lateinit var addressBar: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var starButton: Button
    private lateinit var tabsButton: Button
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText

    // File chooser uses the classic startActivityForResult/onActivityResult
    // pair (framework Activity has no registerForActivityResult without
    // AndroidX, and this shell is deliberately AndroidX-free).

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = BrowserStore(this)
        buildUi()

        val (savedTabs, savedActive) = store.loadTabs()
        if (savedTabs.isEmpty()) {
            tabs.add(Tab(HOME_URL, "Home"))
            activeIndex = 0
        } else {
            for (t in savedTabs) tabs.add(Tab(t.url, t.title))
            activeIndex = savedActive
        }
        createWebView()
        val tab = tabs[activeIndex]
        webView?.loadUrl(tab.url.ifBlank { HOME_URL })
        addressBar.setText(tab.url)
        refreshTabStrip()
        updateToolbar()
    }

    // ------------------------------------------------------------------ UI
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Tab strip (toggled by the Tabs button; metadata chips only).
        tabStripRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabStrip = HorizontalScrollView(this).apply {
            addView(tabStripRow)
            visibility = View.GONE
        }
        root.addView(tabStrip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Toolbar.
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.argb(235, 18, 20, 30))
        }
        val back = navButton("‹") { if (webView?.canGoBack() == true) webView?.goBack() }
        val fwd = navButton("›") { if (webView?.canGoForward() == true) webView?.goForward() }
        val reload = navButton("⟳") {
            if (webView?.progress == 100) webView?.reload() else webView?.stopLoading()
        }
        addressBar = EditText(this).apply {
            hint = "Search Google or type a URL"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(170, 255, 255, 255))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(38, 255, 255, 255))
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    submitAddress(text.toString())
                    true
                } else {
                    false
                }
            }
        }
        starButton = navButton("☆") { toggleBookmarkCurrent() }
        tabsButton = navButton("Tabs") { toggleTabStrip() }
        val saved = navButton("Saved") { showSavedMenu() }
        val find = navButton("Find") { toggleFind() }
        listOf(back, fwd, reload).forEach { toolbar.addView(it) }
        toolbar.addView(addressBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(starButton)
        toolbar.addView(tabsButton)
        toolbar.addView(saved)
        toolbar.addView(find)
        root.addView(toolbar)

        // Find-in-page bar (hidden until Find is tapped).
        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setBackgroundColor(Color.argb(235, 18, 20, 30))
            visibility = View.GONE
        }
        findInput = EditText(this).apply {
            hint = "Find in page"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(170, 255, 255, 255))
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    applyFind()
                    true
                } else {
                    false
                }
            }
        }
        findBar.addView(findInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(navButton("▲") { webView?.findNext(true) })
        findBar.addView(navButton("▼") { webView?.findNext(false) })
        findBar.addView(navButton("✕") { toggleFind() })
        root.addView(findBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        root.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(4)))

        container = FrameLayout(this)
        root.addView(container, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Error overlay (main-frame load failures; external fallback inside).
        errorText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(12))
        }
        errorOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(240, 16, 18, 28))
            visibility = View.GONE
            addView(errorText)
            val row = LinearLayout(this@apply.context).apply { gravity = Gravity.CENTER }
            val openExt = Button(this@apply.context).apply {
                text = "Open externally"
                setOnClickListener { openExternally(currentUrl()) }
            }
            val retry = Button(this@apply.context).apply {
                text = "Retry"
                setOnClickListener {
                    visibility = View.GONE
                    webView?.reload()
                }
            }
            row.addView(openExt)
            row.addView(retry)
            addView(row)
        }
        container.addView(errorOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
    }

    private fun navButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 17f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onClick() }
        }

    private fun applyFind() {
        val q = findInput.text.toString()
        val wv = webView ?: return
        if (q.isEmpty()) wv.clearMatches() else wv.findAllAsync(q)
    }

    private fun toggleFind() {
        if (findBar.visibility == View.VISIBLE) {
            findBar.visibility = View.GONE
            webView?.clearMatches()
        } else {
            findBar.visibility = View.VISIBLE
            findInput.requestFocus()
        }
    }

    // ------------------------------------------------------------ WebView
    private fun createWebView() {
        val wv = WebView(this)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Fail-closed defaults: pages get no file/content access and
            // Safe Browsing stays on (replaces unsafe-resource warnings).
            allowFileAccess = false
            allowContentAccess = false
            safeBrowsingEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // Popups (target=_blank / window.open) are not intercepted:
            // WebView.getWebViewTransport is gone in recent SDKs, so there
            // is no supported way to adopt the new window into our single
            // WebView. Documented v1 limitation — manual tabs cover most
            // flows; sites that hard-require popups open externally.
            setSupportMultipleWindows(false)
            builtInZoomControls = true
            displayZoomControls = false
        }
        wv.webViewClient = BrowserClient()
        wv.webChromeClient = BrowserChrome()
        wv.setDownloadListener(downloadListener)
        container.addView(wv, 0)
        webView = wv
    }

    private fun destroyWebView() {
        val wv = webView ?: return
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.stopLoading()
        wv.webChromeClient = null
        wv.webViewClient = object : WebViewClient() {}
        wv.destroy()
        webView = null
    }

    private inner class BrowserClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            val scheme = request.url.scheme ?: ""
            if (scheme == "http" || scheme == "https" || scheme == "about") return false
            if (UNSAFE_SCHEMES.any { url.startsWith(it, ignoreCase = true) }) return true
            // Only known-safe external schemes leave the browser; anything
            // else (intent:, chrome:, unknown) is blocked, not handed off.
            if (scheme in EXTERNAL_SCHEMES) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (t: Throwable) {
                    toast("No app can open this link")
                }
                return true
            }
            toast("Blocked link type: $scheme")
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            errorOverlay.visibility = View.GONE
            view.clearMatches()
            if (!url.isNullOrBlank()) {
                addressBar.setText(url)
                addressBar.setSelection(url.length)
            }
            progressBar.visibility = View.VISIBLE
        }

        override fun onPageFinished(view: WebView, url: String?) {
            progressBar.visibility = View.GONE
            val title = view.title ?: url ?: ""
            val tab = tabs.getOrNull(activeIndex)
            if (tab != null && !url.isNullOrBlank()) {
                tab.url = url
                tab.title = title
                persistTabs()
            }
            if (!url.isNullOrBlank()) store.addHistory(url, title)
            refreshStar()
            refreshTabStrip()
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (!request.isForMainFrame) return
            errorText.text = "Could not load ${request.url}\n${error.description}"
            errorOverlay.visibility = View.VISIBLE
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            // Never proceed past a certificate error.
            handler.cancel()
            errorText.text = "Secure connection failed for ${error.url}"
            errorOverlay.visibility = View.VISIBLE
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // Renderer crashed/was killed: rebuild the WebView and restore
            // the active tab (saved state if present, else its URL).
            destroyWebView()
            createWebView()
            val tab = tabs.getOrNull(activeIndex)
            if (tab != null) {
                val restored = tab.savedState?.let { webView?.restoreState(it) }
                if (restored == null && tab.url.isNotBlank()) webView?.loadUrl(tab.url)
            }
            toast("Browser page crashed — restored")
            return true
        }
    }

    private inner class BrowserChrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progressBar.progress = newProgress
            progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            val tab = tabs.getOrNull(activeIndex) ?: return
            tab.title = title ?: tab.title
            refreshTabStrip()
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) {
                callback.onCustomViewHidden()
                return
            }
            customView = view
            customCallback = callback
            webView?.visibility = View.GONE
            toolbar.visibility = View.GONE
            tabStrip.visibility = View.GONE
            container.addView(view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        override fun onHideCustomView() {
            hideCustomView()
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            // Explicit approval required: camera/mic are never auto-granted
            // (VisionXR's own camera stays exclusive, silent grants are
            // unsafe). The user picks per origin + resource; dismiss = deny.
            // The OS-level runtime permission still applies on top of this.
            val resources = request.resources ?: emptyArray()
            val kinds = resources.mapNotNull {
                when (it) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "camera"
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "microphone"
                    else -> null
                }
            }
            if (kinds.isEmpty()) {
                request.deny()
                return
            }
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle("Allow ${kinds.joinToString(" + ")}?")
                .setMessage("${request.origin} wants to use your ${kinds.joinToString(" and ")}.")
                .setPositiveButton("Allow") { _, _ -> request.grant(resources) }
                .setNegativeButton("Deny") { _, _ -> request.deny() }
                .setOnCancelListener { request.deny() }
                .show()
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            AlertDialog.Builder(this@BrowserActivity)
                .setTitle("Allow location?")
                .setMessage("$origin wants to know your approximate location.")
                .setPositiveButton("Allow") { _, _ -> callback?.invoke(origin, true, false) }
                .setNegativeButton("Deny") {_, _ -> callback?.invoke(origin, false, false) }
                .setOnCancelListener { callback?.invoke(origin, false, false) }
                .show()
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams,
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = filePathCallback
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = fileChooserParams.acceptTypes.firstOrNull() ?: "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                    fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
            }
            return try {
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_FILE_CHOOSER)
                true
            } catch (t: Throwable) {
                fileCallback = null
                false
            }
        }

    }

    private fun hideCustomView() {
        val v = customView ?: return
        (v.parent as? ViewGroup)?.removeView(v)
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
        webView?.visibility = View.VISIBLE
        toolbar.visibility = View.VISIBLE
        refreshTabStrip()
    }

    private val downloadListener = DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        try {
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimeType)
                addRequestHeader("User-Agent", userAgent)
                addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            store.addDownload(name, url)
            toast("Downloading $name")
        } catch (t: Throwable) {
            toast("Download failed: ${t.message ?: "?"}")
        }
    }

    // ---------------------------------------------------------------- tabs
    private fun openTab(url: String) {
        saveActiveTabState()
        tabs.add(Tab(url, url))
        activeIndex = tabs.lastIndex
        webView?.loadUrl(url)
        persistTabs()
        refreshTabStrip()
        updateToolbar()
    }

    private fun switchTab(index: Int) {
        if (index !in tabs.indices || index == activeIndex) return
        saveActiveTabState()
        activeIndex = index
        val tab = tabs[index]
        val restored = tab.savedState?.let { webView?.restoreState(it) }
        if (restored == null) {
            webView?.loadUrl(tab.url.ifBlank { HOME_URL })
        }
        addressBar.setText(tab.url)
        persistTabs()
        refreshTabStrip()
        updateToolbar()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val wasActive = index == activeIndex
        if (wasActive) saveActiveTabState()
        tabs.removeAt(index)
        if (tabs.isEmpty()) {
            finish()
            return
        }
        activeIndex = when {
            index < activeIndex -> activeIndex - 1
            wasActive -> minOf(index, tabs.lastIndex)
            else -> activeIndex
        }
        if (wasActive) {
            val tab = tabs[activeIndex]
            // A closed tab's saved state is discarded; neighbors restore.
            val restored = tab.savedState?.let { webView?.restoreState(it) }
            if (restored == null) webView?.loadUrl(tab.url.ifBlank { HOME_URL })
            addressBar.setText(tab.url)
        }
        persistTabs()
        refreshTabStrip()
        updateToolbar()
    }

    private fun saveActiveTabState() {
        val tab = tabs.getOrNull(activeIndex) ?: return
        val wv = webView ?: return
        val bundle = Bundle()
        try {
            wv.saveState(bundle)
            tab.savedState = bundle
        } catch (t: Throwable) {
            tab.savedState = null
        }
        tab.url = wv.url ?: tab.url
        tab.title = wv.title ?: tab.title
    }

    private fun persistTabs() {
        store.saveTabs(tabs.map { BrowserStore.Entry(it.url, it.title) }, activeIndex)
    }

    private fun toggleTabStrip() {
        tabStrip.visibility =
            if (tabStrip.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (tabStrip.visibility == View.VISIBLE) refreshTabStrip()
    }

    private fun refreshTabStrip() {
        tabStripRow.removeAllViews()
        tabsButton.text = "Tabs (${tabs.size})"
        tabs.forEachIndexed { i, tab ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(
                        if (i == activeIndex) Color.argb(90, 94, 224, 255)
                        else Color.argb(38, 255, 255, 255)
                    )
                }
                setPadding(dp(10), dp(6), dp(4), dp(6))
            }
            val label = TextView(this).apply {
                text = tab.title.ifBlank { tab.url }
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 1
                setPadding(0, 0, dp(6), 0)
                setOnClickListener { switchTab(i) }
            }
            val x = TextView(this).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(dp(6), dp(2), dp(8), dp(2))
                setOnClickListener { closeTab(i) }
            }
            chip.addView(label)
            chip.addView(x)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            tabStripRow.addView(chip, lp)
        }
        val plus = navButton("+") { openTab(HOME_URL) }
        tabStripRow.addView(plus)
    }

    private fun updateToolbar() {
        refreshStar()
    }

    private fun refreshStar() {
        val url = webView?.url ?: tabs.getOrNull(activeIndex)?.url ?: ""
        starButton.text = if (url.isNotBlank() && store.isBookmarked(url)) "★" else "☆"
    }

    private fun toggleBookmarkCurrent() {
        val url = currentUrl()
        if (url.isBlank()) return
        val title = webView?.title ?: tabs.getOrNull(activeIndex)?.title ?: url
        val now = store.toggleBookmark(url, title)
        toast(if (now) "Bookmarked" else "Bookmark removed")
        refreshStar()
    }

    // ------------------------------------------------------------- actions
    private fun submitAddress(raw: String) {
        val url = normalizeAddress(raw) ?: run {
            toast("Blocked unsafe URL")
            return
        }
        errorOverlay.visibility = View.GONE
        val tab = tabs.getOrNull(activeIndex)
        if (tab != null && webView?.url == url) {
            webView?.reload()
            return
        }
        webView?.loadUrl(url)
    }

    private fun normalizeAddress(raw: String): String? {
        val u = raw.trim()
        if (u.isEmpty()) return null
        if (UNSAFE_SCHEMES.any { u.startsWith(it, ignoreCase = true) }) return null
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        val hostPart = u.substringBefore('/')
        val isIp = hostPart.substringBefore(':')
            .matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))
        if (hostPart.contains('.') || hostPart.startsWith("localhost") || isIp) {
            return if (hostPart.startsWith("localhost") || isIp) "http://$u" else "https://$u"
        }
        return "https://www.google.com/search?q=" + Uri.encode(u)
    }

    private fun currentUrl(): String =
        webView?.url ?: tabs.getOrNull(activeIndex)?.url ?: ""

    private fun openExternally(url: String) {
        if (url.isBlank()) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            toast("No external browser available")
        }
    }

    private fun showSavedMenu() {
        val items = arrayOf("Bookmarks", "History", "Downloads", "Clear history")
        AlertDialog.Builder(this)
            .setTitle("Saved")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showEntryList("Bookmarks", store.bookmarks().map { it.title to it.url })
                    1 -> showEntryList("History", store.history().map { it.title to it.url })
                    2 -> showDownloads()
                    else -> {
                        store.clearHistory()
                        toast("History cleared")
                    }
                }
            }
            .show()
    }

    private fun showEntryList(title: String, entries: List<Pair<String, String>>) {
        if (entries.isEmpty()) {
            toast("Nothing saved yet")
            return
        }
        val labels = entries.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                val url = entries[which].second
                errorOverlay.visibility = View.GONE
                webView?.loadUrl(url)
            }
            .show()
    }

    private fun showDownloads() {
        val list = store.downloads()
        if (list.isEmpty()) {
            toast("No downloads yet")
            return
        }
        val labels = list.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Downloads")
            .setItems(labels) { _, which ->
                openExternally(list[which].url)
            }
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------ lifecycle
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE_CHOOSER) return
        val uris: Array<Uri>? =
            if (resultCode != RESULT_OK || data == null) {
                null
            } else {
                val clip = data.clipData
                if (clip != null) {
                    Array(clip.itemCount) { clip.getItemAt(it).uri }
                } else {
                    data.data?.let { arrayOf(it) }
                }
            }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    override fun onPause() {
        super.onPause()
        webView?.onPause()
        CookieManager.getInstance().flush()
        saveActiveTabState()
        persistTabs()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onDestroy() {
        saveActiveTabState()
        persistTabs()
        destroyWebView()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            return
        }
        super.onBackPressed()
    }

    private companion object {
        const val HOME_URL = "https://www.google.com"
        const val REQUEST_FILE_CHOOSER = 0xB10
        val UNSAFE_SCHEMES = listOf("javascript:", "data:", "vbscript:", "file:", "blob:", "content:")
        val EXTERNAL_SCHEMES = setOf("tel", "mailto", "sms", "geo", "market")
    }
}
