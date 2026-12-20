package com.visionxr.browser.gecko

import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.visionxr.browser.BrowserActivity
import com.visionxr.browser.BrowserPureUtils
import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.StorageController

/**
 * Primary VisionXR browser: Mozilla GeckoView (145.x) styled with the
 * VisionXR Liquid Glass design system (Dark / Light / Auto appearance).
 *
 * Keeps content live, interactive, and hardware accelerated in a native
 * GeckoView. Supports floating draggable window mode, multi-tab browsing
 * with groups, private tabs, live desktop/mobile UA+viewport switching,
 * HTTPS lock indicator, autocomplete suggestions, find-in-page with match
 * counts, bounded sanitized downloads with progress/cancel/open/share,
 * site permissions management, real StorageController clearing, and
 * Mozilla-signed WebExtensions. Automatically falls back to BrowserActivity
 * (Android System WebView) if GeckoRuntime fails to initialise.
 */
class GeckoBrowserActivity : Activity() {

    private data class Palette(
        val dark: Boolean,
        val backdrop: Int,
        val chrome: Int,
        val field: Int,
        val chip: Int,
        val chipActive: Int,
        val stroke: Int,
        val ink: Int,
        val muted: Int,
        val accent: Int,
        val ok: Int,
        val warn: Int,
    )

    private lateinit var store: BrowserStore
    private lateinit var tabManager: BrowserTabManager
    private lateinit var engine: GeckoBrowserEngine
    private lateinit var historyManager: BrowserHistoryManager
    private lateinit var bookmarkManager: BrowserBookmarkManager
    private lateinit var downloadManager: BrowserDownloadManager
    private lateinit var profileManager: BrowserProfileManager
    private lateinit var extensionManager: ExtensionManager
    private lateinit var permissionManager: BrowserPermissionManager

    private lateinit var palette: Palette
    private lateinit var outerFrame: FrameLayout
    private lateinit var browserColumn: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var toolbar: LinearLayout
    private lateinit var tabStrip: HorizontalScrollView
    private lateinit var tabStripRow: LinearLayout
    private lateinit var securityBadge: TextView
    private lateinit var addressBar: EditText
    private lateinit var suggestBox: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var starButton: Button
    private lateinit var tabsButton: Button
    private lateinit var reloadButton: Button
    private lateinit var backButton: Button
    private lateinit var fwdButton: Button
    private lateinit var desktopButton: Button

    private var floatMode = false
    private var minimized = false
    private var activeGroupFilter = ""

    private val engineListener = object : BrowserEngine.Listener {
        override fun onLocation(tabId: Int, url: String) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tabManager.activeTab === tab) {
                if (addressBar.text.toString() != url) {
                    addressBar.setText(url)
                    addressBar.setSelection(url.length)
                }
                suggestBox.visibility = View.GONE
                updateSecurityBadge(tab)
                refreshStar()
            }
        }

        override fun onTitle(tabId: Int, title: String) {
            refreshTabStrip()
            tabManager.persist()
        }

        override fun onProgress(tabId: Int, progress: Int) {
            if (tabManager.activeTab?.id != tabId) return
            progressBar.progress = progress
            progressBar.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
            reloadButton.text = if (tabManager.activeTab?.loading == true) "×" else "↻"
        }

        override fun onPageStarted(tabId: Int, url: String) {
            if (tabManager.activeTab?.id == tabId) {
                errorOverlay.visibility = View.GONE
                progressBar.visibility = View.VISIBLE
                reloadButton.text = "×"
            }
        }

        override fun onPageFinished(tabId: Int, success: Boolean) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tabManager.activeTab === tab) {
                progressBar.visibility = View.GONE
                reloadButton.text = "↻"
                titleOrHost(tab)
                updateSecurityBadge(tab)
            }
            if (success && !tab.privateMode) {
                historyManager.record(tab.url, tab.title.ifBlank { tab.url })
            }
            refreshTabStrip()
            tabManager.persist()
            refreshStar()
        }

        override fun onNavState(tabId: Int) {
            if (tabManager.activeTab?.id == tabId) updateNavButtons()
            refreshTabStrip()
        }

        override fun onSecurityChange(tabId: Int, isSecure: Boolean) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tabManager.activeTab === tab) updateSecurityBadge(tab)
        }

        override fun onFindResult(tabId: Int, current: Int, total: Int, found: Boolean) {
            if (tabManager.activeTab?.id != tabId) return
            findCount.text = when {
                findInput.text.isNullOrEmpty() -> ""
                !found -> "0/0"
                total >= 0 -> "$current/$total"
                else -> "$current"
            }
        }

        override fun onFullscreen(fullscreen: Boolean) {
            setChromeVisible(!fullscreen)
        }

        override fun onExternalScheme(uri: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            } catch (_: Throwable) {
                toast("No app installed to open this link")
            }
        }

        override fun onContextMenu(tabId: Int, linkUri: String?, srcUri: String?) {
            val items = mutableListOf<String>()
            val actions = mutableListOf<() -> Unit>()
            if (!linkUri.isNullOrBlank() && BrowserPureUtils.isSafeNavigationUrl(linkUri)) {
                items.add("Open link in new tab")
                actions.add { openTab(linkUri) }
                items.add("Open link in private tab")
                actions.add { openTab(linkUri, privateMode = true) }
                items.add("Copy link address")
                actions.add { copyText("Link", linkUri) }
                items.add("Share link")
                actions.add { shareText(linkUri) }
            }
            if (!srcUri.isNullOrBlank() && srcUri != linkUri && BrowserPureUtils.isSafeNavigationUrl(srcUri)) {
                items.add("Open image in new tab")
                actions.add { openTab(srcUri) }
            }
            if (items.isEmpty()) {
                return
            }
            AlertDialog.Builder(this@GeckoBrowserActivity)
                .setItems(items.toTypedArray()) { _, which -> actions[which]() }
                .show()
        }

        override fun onCrash(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            toast("Tab crashed — restoring")
            engine.discardSession(tab)
            if (tabManager.activeTab === tab) engine.activateTab(tab)
            refreshTabStrip()
        }

        override fun onCloseRequest(tabId: Int) {
            val index = tabManager.tabs.indexOfFirst { it.id == tabId }
            if (index >= 0) closeTab(index)
        }

        override fun onLoadError(tabId: Int, uri: String) {
            if (tabManager.activeTab?.id != tabId) return
            errorText.text = "Unable to load ${uri.ifBlank { "this page" }}.\nCheck the address or your network connection."
            errorOverlay.visibility = View.VISIBLE
        }

        override fun onDownload(name: String, ok: Boolean) {
            toast(if (ok) "Downloaded: $name" else "Download failed: $name")
        }

        override fun onPopup(tabId: Int) {
            val index = tabManager.tabs.indexOfFirst { it.id == tabId }
            if (index >= 0) switchTab(index)
        }

        override fun onDownloadBlocked() {
            toast("Download blocked for safety")
        }

        override fun onFilePrompt(mimeTypes: Array<String>?, multiple: Boolean) {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimeTypes?.firstOrNull() ?: "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_FILE)
            } catch (_: Throwable) {
                engine.cancelFilePrompt()
                toast("No file picker available on this device")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = BrowserStore(this)
        palette = computePalette(store.appearanceMode)

        val runtime = try {
            GeckoRuntimeManager.get(this)
        } catch (_: Throwable) {
            // Gecko unavailable on this ABI/device: fall back cleanly to WebView.
            startActivity(Intent(this, BrowserActivity::class.java))
            finish()
            return
        }
        tabManager = BrowserTabManager(store, spatialMode = false)
        tabManager.restore()
        if (tabManager.tabs.isEmpty()) {
            tabManager.addTab(store.homeUrl, "Home")
        }
        historyManager = BrowserHistoryManager(store)
        bookmarkManager = BrowserBookmarkManager(store)
        profileManager = BrowserProfileManager()
        permissionManager = BrowserPermissionManager(this)
        downloadManager = BrowserDownloadManager(this, store)
        extensionManager = ExtensionManager(runtime)
        engine = GeckoBrowserEngine(this, runtime, tabManager, profileManager, permissionManager, downloadManager)
        engine.listener = engineListener

        buildUi()
        engine.attachTo(container)
        val active = tabManager.activeTab ?: return
        engine.activateTab(active)
        if (active.url.isBlank()) engine.load(active, store.homeUrl)
        addressBar.setText(active.url)
        updateSecurityBadge(active)
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    // ------------------------------------------------------------- theming
    private fun computePalette(mode: String): Palette {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = when (mode) {
            "dark" -> true
            "light" -> false
            else -> systemDark
        }
        return if (dark) {
            Palette(
                dark = true,
                backdrop = Color.argb(170, 8, 9, 12),
                chrome = Color.argb(238, 22, 24, 30),
                field = Color.argb(46, 255, 255, 255),
                chip = Color.argb(26, 255, 255, 255),
                chipActive = Color.argb(72, 255, 255, 255),
                stroke = Color.argb(42, 255, 255, 255),
                ink = Color.rgb(245, 246, 248),
                muted = Color.argb(178, 225, 229, 236),
                accent = Color.rgb(74, 158, 255),
                ok = Color.rgb(52, 211, 153),
                warn = Color.rgb(251, 191, 36),
            )
        } else {
            Palette(
                dark = false,
                backdrop = Color.argb(150, 228, 232, 238),
                chrome = Color.argb(242, 248, 249, 252),
                field = Color.argb(24, 15, 23, 42),
                chip = Color.argb(18, 15, 23, 42),
                chipActive = Color.argb(42, 10, 122, 255),
                stroke = Color.argb(38, 15, 23, 42),
                ink = Color.rgb(18, 22, 28),
                muted = Color.argb(175, 45, 52, 64),
                accent = Color.rgb(0, 122, 255),
                ok = Color.rgb(22, 163, 74),
                warn = Color.rgb(217, 119, 6),
            )
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun glassSurface(fill: Int, radiusDp: Int = 18): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        setStroke(dp(1).coerceAtLeast(1), palette.stroke)
    }

    // ------------------------------------------------------------------ UI
    private fun buildUi() {
        outerFrame = FrameLayout(this).apply {
            setBackgroundColor(palette.backdrop)
        }
        browserColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassSurface(palette.chrome, 20)
            elevation = dp(14).toFloat()
            clipToOutline = true
        }
        outerFrame.addView(
            browserColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        tabStripRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(2))
        }
        tabStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabStripRow)
            visibility = View.GONE
        }
        browserColumn.addView(
            tabStrip,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        backButton = navButton("‹", "Back") { tabManager.activeTab?.let { engine.goBack(it) } }
        fwdButton = navButton("›", "Forward") { tabManager.activeTab?.let { engine.goForward(it) } }
        reloadButton = navButton("↻", "Reload or stop") {
            val tab = tabManager.activeTab ?: return@navButton
            if (tab.loading) engine.stop(tab) else engine.reload(tab)
        }

        val addrWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassSurface(palette.field, 16)
            setPadding(dp(10), 0, dp(6), 0)
        }
        securityBadge = TextView(this).apply {
            text = "●"
            textSize = 11f
            setTextColor(palette.muted)
            setPadding(0, 0, dp(6), 0)
            contentDescription = "Connection security"
        }
        addressBar = EditText(this).apply {
            hint = "Search or enter address"
            setSingleLine(true)
            textSize = 14.5f
            setTextColor(palette.ink)
            setHintTextColor(palette.muted)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, dp(8), dp(6), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    submitAddress(text.toString())
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (hasFocus()) updateSuggestions(s?.toString().orEmpty())
                }
            })
            setOnFocusChangeListener { _, focused ->
                if (!focused) suggestBox.visibility = View.GONE
            }
        }
        starButton = navButton("☆", "Toggle bookmark") { toggleBookmarkCurrent() }
        addrWrap.addView(securityBadge)
        addrWrap.addView(addressBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addrWrap.addView(starButton)

        tabsButton = navButton("1", "Show tabs") {
            val show = tabStrip.visibility != View.VISIBLE
            tabStrip.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                tabStrip.alpha = 0f
                tabStrip.animate().alpha(1f).setDuration(180).start()
            }
        }
        desktopButton = navButton("Desk", "Toggle desktop site") {
            val tab = tabManager.activeTab ?: return@navButton
            engine.setDesktopMode(tab, !tab.desktopMode)
            updateDesktopButton()
            toast(if (tab.desktopMode) "Desktop site enabled" else "Mobile site enabled")
        }
        val menuBtn = navButton("⋯", "Browser menu") { showOverflowMenu() }

        toolbar.addView(backButton)
        toolbar.addView(fwdButton)
        toolbar.addView(reloadButton)
        toolbar.addView(addrWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(tabsButton)
        toolbar.addView(menuBtn)
        browserColumn.addView(toolbar)
        enableToolbarDrag()

        suggestBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(6))
            visibility = View.GONE
        }
        browserColumn.addView(
            suggestBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        findInput = EditText(this).apply {
            hint = "Find in page"
            setSingleLine(true)
            textSize = 14.5f
            setTextColor(palette.ink)
            setHintTextColor(palette.muted)
            background = glassSurface(palette.field, 12)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                    applyFind(true)
                    true
                } else {
                    false
                }
            }
        }
        findCount = TextView(this).apply {
            textSize = 12.5f
            setTextColor(palette.muted)
            setPadding(dp(6), 0, dp(6), 0)
        }
        findBar.addView(findInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(findCount)
        findBar.addView(navButton("▲", "Previous match") { applyFind(false) })
        findBar.addView(navButton("▼", "Next match") { applyFind(true) })
        findBar.addView(navButton("×", "Close find bar") { toggleFind() })
        browserColumn.addView(findBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        browserColumn.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)),
        )

        container = FrameLayout(this)
        browserColumn.addView(
            container,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        errorText = TextView(this).apply {
            setTextColor(palette.ink)
            textSize = 15.5f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(14))
        }
        errorOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(palette.chrome)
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
                    tabManager.activeTab?.let { engine.reload(it) }
                }
            }
            row.addView(openExt)
            row.addView(retry)
            addView(row)
        }
        container.addView(
            errorOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        setContentView(outerFrame)
        browserColumn.alpha = 0f
        browserColumn.scaleX = 0.97f
        browserColumn.scaleY = 0.97f
        browserColumn.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240)
            .setInterpolator(OvershootInterpolator(0.8f))
            .start()
    }

    private fun navButton(label: String, description: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            contentDescription = description
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.ink)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.TRANSPARENT)
            }
            minWidth = dp(36)
            minimumWidth = dp(36)
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            setOnClickListener {
                ObjectAnimator.ofFloat(this, View.SCALE_X, 0.92f, 1f).setDuration(120).start()
                ObjectAnimator.ofFloat(this, View.SCALE_Y, 0.92f, 1f).setDuration(120).start()
                onClick()
            }
        }

    // ------------------------------------------------------------- security
    private fun updateSecurityBadge(tab: BrowserTabManager.Tab) {
        val url = tab.url
        when {
            tab.privateMode -> {
                securityBadge.text = "Priv"
                securityBadge.setTextColor(palette.accent)
            }
            url.startsWith("https://", ignoreCase = true) && tab.isSecure -> {
                securityBadge.text = "HTTPS"
                securityBadge.setTextColor(palette.ok)
            }
            url.startsWith("http://", ignoreCase = true) -> {
                securityBadge.text = "HTTP"
                securityBadge.setTextColor(palette.warn)
            }
            else -> {
                securityBadge.text = "●"
                securityBadge.setTextColor(palette.muted)
            }
        }
    }

    private fun updateDesktopButton() {
        val on = tabManager.activeTab?.desktopMode == true
        desktopButton.setTextColor(if (on) palette.accent else palette.ink)
    }

    // ---------------------------------------------------------- suggestions
    private fun updateSuggestions(query: String) {
        val q = query.trim().lowercase()
        suggestBox.removeAllViews()
        if (q.length < 2) {
            suggestBox.visibility = View.GONE
            return
        }
        val pool = (bookmarkManager.list() + historyManager.list())
            .distinctBy { it.url }
            .filter { it.url.lowercase().contains(q) || it.title.lowercase().contains(q) }
            .take(5)
        if (pool.isEmpty()) {
            suggestBox.visibility = View.GONE
            return
        }
        for (entry in pool) {
            val row = TextView(this).apply {
                text = "${entry.title.ifBlank { entry.url }}  ·  ${entry.url}"
                maxLines = 1
                textSize = 13f
                setTextColor(palette.ink)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = glassSurface(palette.chip, 10)
                setOnClickListener {
                    suggestBox.visibility = View.GONE
                    addressBar.clearFocus()
                    submitAddress(entry.url)
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.bottomMargin = dp(4)
            suggestBox.addView(row, lp)
        }
        suggestBox.visibility = View.VISIBLE
    }

    // ------------------------------------------------------- float / drag
    private fun toggleFloatMode() {
        floatMode = !floatMode
        applyColumnLayout()
        toast(if (floatMode) "Floating mode — drag toolbar to reposition" else "Fullscreen browser")
    }

    private fun applyColumnLayout() {
        val lp = browserColumn.layoutParams as FrameLayout.LayoutParams
        if (floatMode) {
            lp.width = (resources.displayMetrics.widthPixels * 0.90).toInt()
            lp.height = (resources.displayMetrics.heightPixels * 0.68).toInt()
            lp.gravity = Gravity.CENTER
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.NO_GRAVITY
            lp.leftMargin = 0
            lp.topMargin = 0
        }
        browserColumn.layoutParams = lp
    }

    private fun enableToolbarDrag() {
        var downX = 0f
        var downY = 0f
        var startLeft = 0
        var startTop = 0
        toolbar.setOnTouchListener { _, ev ->
            if (!floatMode) return@setOnTouchListener false
            val lp = browserColumn.layoutParams as FrameLayout.LayoutParams
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startLeft = lp.leftMargin
                    startTop = lp.topMargin
                    lp.gravity = Gravity.TOP or Gravity.START
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.leftMargin = startLeft + (ev.rawX - downX).toInt()
                    lp.topMargin = startTop + (ev.rawY - downY).toInt()
                    browserColumn.layoutParams = lp
                    true
                }
                else -> false
            }
        }
    }

    private fun setChromeVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        toolbar.visibility = v
        if (!visible) {
            tabStrip.visibility = View.GONE
            findBar.visibility = View.GONE
            suggestBox.visibility = View.GONE
            progressBar.visibility = View.GONE
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (visible) {
            View.SYSTEM_UI_FLAG_VISIBLE
        } else {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    // ------------------------------------------------------------- find
    private fun toggleFind() {
        if (findBar.visibility == View.VISIBLE) {
            findBar.visibility = View.GONE
            findCount.text = ""
            tabManager.activeTab?.let { engine.clearFind(it) }
        } else {
            findBar.visibility = View.VISIBLE
            findInput.requestFocus()
        }
    }

    private fun applyFind(forward: Boolean) {
        val tab = tabManager.activeTab ?: return
        engine.find(tab, findInput.text.toString(), forward)
    }

    // ------------------------------------------------------------ tabs
    private fun openTab(url: String, privateMode: Boolean = false, group: String = "") {
        val safeUrl = BrowserPureUtils.normalizeAddress(url, store.searchEngineId) ?: store.homeUrl
        val tab = tabManager.addTab(safeUrl, if (privateMode) "Private tab" else "", privateMode, group = group)
        engine.activateTab(tab)
        addressBar.setText(safeUrl)
        updateSecurityBadge(tab)
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    private fun switchTab(index: Int) {
        val tab = tabManager.switchTo(index) ?: return
        engine.activateTab(tab)
        addressBar.setText(tab.url)
        addressBar.setSelection(tab.url.length)
        updateSecurityBadge(tab)
        updateDesktopButton()
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
        errorOverlay.visibility = View.GONE
    }

    private fun closeTab(index: Int) {
        val closed = tabManager.closeTab(index) ?: return
        engine.closeSession(closed)
        if (tabManager.tabs.isEmpty()) {
            finish()
            return
        }
        val active = tabManager.activeTab ?: return
        engine.activateTab(active)
        addressBar.setText(active.url)
        updateSecurityBadge(active)
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    private fun refreshTabStrip() {
        tabsButton.text = "${tabManager.tabs.size}"
        tabStripRow.removeAllViews()
        val groups = tabManager.groups()
        if (groups.isNotEmpty()) {
            val allChip = TextView(this).apply {
                text = "All"
                textSize = 12f
                setTextColor(palette.ink)
                background = glassSurface(if (activeGroupFilter.isEmpty()) palette.chipActive else palette.chip, 12)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    activeGroupFilter = ""
                    refreshTabStrip()
                }
            }
            tabStripRow.addView(allChip, chipMargins())
            for (g in groups) {
                val gc = TextView(this).apply {
                    text = g
                    textSize = 12f
                    setTextColor(palette.ink)
                    background = glassSurface(if (activeGroupFilter == g) palette.chipActive else palette.chip, 12)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    setOnClickListener {
                        activeGroupFilter = g
                        refreshTabStrip()
                    }
                }
                tabStripRow.addView(gc, chipMargins())
            }
        }
        tabManager.tabs.forEachIndexed { index, tab ->
            if (activeGroupFilter.isNotEmpty() && tab.group != activeGroupFilter) return@forEachIndexed
            val isActive = index == tabManager.activeIndex
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = glassSurface(if (isActive) palette.chipActive else palette.chip, 14)
                setPadding(dp(10), dp(5), dp(4), dp(5))
            }
            val prefix = when {
                tab.privateMode -> "[P] "
                tab.group.isNotBlank() -> "[${tab.group}] "
                else -> ""
            }
            val label = TextView(this).apply {
                text = prefix + shortHost(tab)
                setTextColor(palette.ink)
                textSize = 13f
                maxLines = 1
                setPadding(0, 0, dp(6), 0)
                setOnClickListener { switchTab(index) }
            }
            val close = Button(this).apply {
                text = "×"
                contentDescription = "Close tab"
                textSize = 13f
                setTextColor(palette.muted)
                setBackgroundColor(Color.TRANSPARENT)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(4), dp(1), dp(6), dp(1))
                setOnClickListener { closeTab(index) }
            }
            chip.addView(label)
            chip.addView(close)
            chip.setOnLongClickListener {
                showTabMenu(index)
                true
            }
            tabStripRow.addView(chip, chipMargins())
        }
        tabStripRow.addView(navButton("+", "New tab") { openTab(store.homeUrl) })
    }

    private fun chipMargins(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, 0, dp(6), 0)
        }

    private fun showTabMenu(index: Int) {
        val tab = tabManager.tabs.getOrNull(index) ?: return
        val labels = arrayOf(
            "Duplicate tab",
            if (tab.desktopMode) "Switch to mobile site" else "Switch to desktop site",
            "Assign group",
            "Close tab",
        )
        AlertDialog.Builder(this)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> tabManager.duplicateTab(index)?.let { dup ->
                        engine.activateTab(dup)
                        addressBar.setText(dup.url)
                        refreshTabStrip()
                    }
                    1 -> {
                        engine.setDesktopMode(tab, !tab.desktopMode)
                        updateDesktopButton()
                        toast(if (tab.desktopMode) "Desktop site enabled" else "Mobile site enabled")
                    }
                    2 -> promptTabGroup(index)
                    else -> closeTab(index)
                }
            }
            .show()
    }

    private fun promptTabGroup(index: Int) {
        val tab = tabManager.tabs.getOrNull(index) ?: return
        val input = EditText(this).apply {
            hint = "Group name (blank to clear)"
            setText(tab.group)
        }
        AlertDialog.Builder(this)
            .setTitle("Tab group")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                tabManager.setGroup(index, input.text.toString())
                refreshTabStrip()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shortHost(tab: BrowserTabManager.Tab): String {
        val t = tab.title.ifBlank { tab.url }
        return if (t.length > 24) t.substring(0, 24) + "…" else t
    }

    private fun titleOrHost(tab: BrowserTabManager.Tab) {
        if (tab.title.isBlank()) {
            tab.title = try {
                Uri.parse(tab.url).host ?: tab.url
            } catch (_: Throwable) {
                tab.url
            }
        }
    }

    // --------------------------------------------------------- address bar
    private fun currentUrl(): String = tabManager.activeTab?.url ?: store.homeUrl

    private fun submitAddress(raw: String) {
        val url = BrowserPureUtils.normalizeAddress(raw, store.searchEngineId) ?: run {
            toast("Blocked unsupported URL scheme")
            return
        }
        val tab = tabManager.activeTab ?: return
        suggestBox.visibility = View.GONE
        engine.load(tab, url)
        addressBar.setText(url)
        errorOverlay.visibility = View.GONE
    }

    private fun updateNavButtons() {
        val tab = tabManager.activeTab
        backButton.isEnabled = tab?.canGoBack == true
        fwdButton.isEnabled = tab?.canGoForward == true
        backButton.alpha = if (backButton.isEnabled) 1f else 0.35f
        fwdButton.alpha = if (fwdButton.isEnabled) 1f else 0.35f
        reloadButton.text = if (tab?.loading == true) "×" else "↻"
        updateDesktopButton()
    }

    // -------------------------------------------------------- overflow menu
    private fun toggleBookmarkCurrent() {
        val tab = tabManager.activeTab ?: return
        if (tab.url.isBlank()) return
        val added = bookmarkManager.toggle(tab.url, tab.title.ifBlank { tab.url })
        refreshStar()
        toast(if (added) "Bookmark saved" else "Bookmark removed")
    }

    private fun refreshStar() {
        val tab = tabManager.activeTab ?: return
        starButton.text = if (bookmarkManager.isBookmarked(tab.url)) "★" else "☆"
        starButton.setTextColor(if (bookmarkManager.isBookmarked(tab.url)) palette.accent else palette.ink)
    }

    private fun showOverflowMenu() {
        val active = tabManager.activeTab
        val items = mutableListOf(
            "New tab",
            "New private tab",
            "Home",
            "Bookmarks",
            "History",
            "Downloads",
            "Find in page",
            if (active?.desktopMode == true) "Mobile site" else "Desktop site",
            "Share page",
            "Copy URL",
            "Open in external browser",
            if (floatMode) "Fullscreen window" else "Floating window",
            if (minimized) "Restore page view" else "Minimize page view",
            "Extensions",
            "Site permissions",
            "Browser settings",
            "Clear browsing data",
        )
        if (tabManager.hasRecentlyClosed()) items.add(2, "Reopen closed tab")
        AlertDialog.Builder(this)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "New tab" -> openTab(store.homeUrl)
                    "New private tab" -> openTab(store.homeUrl, privateMode = true)
                    "Reopen closed tab" -> tabManager.reopenClosedTab()?.let { tab ->
                        engine.activateTab(tab)
                        addressBar.setText(tab.url)
                        updateSecurityBadge(tab)
                        refreshTabStrip()
                    }
                    "Home" -> submitAddress(store.homeUrl)
                    "Bookmarks" -> showBookmarksDialog()
                    "History" -> showHistoryDialog()
                    "Downloads" -> showDownloadsDialog()
                    "Find in page" -> toggleFind()
                    "Desktop site", "Mobile site" -> active?.let {
                        engine.setDesktopMode(it, !it.desktopMode)
                        updateDesktopButton()
                        toast(if (it.desktopMode) "Desktop site enabled" else "Mobile site enabled")
                    }
                    "Share page" -> shareText(currentUrl())
                    "Copy URL" -> copyText("URL", currentUrl())
                    "Open in external browser" -> openExternally(currentUrl())
                    "Floating window", "Fullscreen window" -> toggleFloatMode()
                    "Minimize page view", "Restore page view" -> {
                        minimized = !minimized
                        container.visibility = if (minimized) View.GONE else View.VISIBLE
                        tabManager.activeTab?.session?.setActive(!minimized)
                    }
                    "Extensions" -> showExtensions()
                    "Site permissions" -> showSitePermissions()
                    "Browser settings" -> showSettingsDialog()
                    "Clear browsing data" -> confirmClearData()
                }
            }
            .show()
    }

    private fun showBookmarksDialog() {
        val list = bookmarkManager.list()
        if (list.isEmpty()) {
            toast("No bookmarks saved yet")
            return
        }
        val labels = list.map { it.title.ifBlank { it.url } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Bookmarks (${list.size})")
            .setItems(labels) { _, idx ->
                val entry = list[idx]
                AlertDialog.Builder(this)
                    .setTitle(entry.title)
                    .setItems(arrayOf("Open", "Open in new tab", "Remove")) { _, act ->
                        when (act) {
                            0 -> submitAddress(entry.url)
                            1 -> openTab(entry.url)
                            else -> {
                                store.removeBookmark(entry.url)
                                refreshStar()
                                toast("Bookmark removed")
                            }
                        }
                    }
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showHistoryDialog() {
        val list = historyManager.list()
        if (list.isEmpty()) {
            toast("History is empty")
            return
        }
        val labels = list.map { it.title.ifBlank { it.url } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("History (${list.size})")
            .setItems(labels) { _, idx -> submitAddress(list[idx].url) }
            .setNeutralButton("Clear all") { _, _ ->
                historyManager.clear()
                toast("History cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDownloadsDialog() {
        val running = downloadManager.activeDownloads()
        val saved = store.downloads()
        if (running.isEmpty() && saved.isEmpty()) {
            toast("No downloads yet")
            return
        }
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        for (dl in running) {
            val pct = if (dl.totalBytes > 0) " (${(dl.bytesRead * 100 / dl.totalBytes)}%)" else ""
            labels.add("Active: ${dl.name} ${BrowserPureUtils.formatBytes(dl.bytesRead)}$pct")
            actions.add {
                downloadManager.cancel(dl.id)
                toast("Cancelling ${dl.name}")
            }
        }
        for (entry in saved) {
            val size = BrowserPureUtils.formatBytes(entry.sizeBytes)
            val meta = listOf(entry.status, size).filter(String::isNotBlank).joinToString(" · ")
            labels.add("${entry.name} ($meta)")
            actions.add {
                AlertDialog.Builder(this)
                    .setTitle(entry.name)
                    .setItems(arrayOf("Open", "Share", "Remove from list")) { _, act ->
                        when (act) {
                            0 -> if (!BrowserDownloadManager.openDownload(this, entry)) {
                                toast("Cannot open file on this device")
                            }
                            1 -> BrowserDownloadManager.shareDownload(this, entry)
                            else -> {
                                store.removeDownload(entry.id)
                                toast("Removed from download history")
                            }
                        }
                    }
                    .show()
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Downloads")
            .setItems(labels.toTypedArray()) { _, idx -> actions[idx]() }
            .setNeutralButton("Clear list") { _, _ ->
                store.clearDownloads()
                toast("Download history cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSitePermissions() {
        val rt = GeckoRuntimeManager.peek() ?: return
        permissionManager.listStoredPermissions(rt) { perms ->
            if (perms.isEmpty()) {
                toast("No saved site permissions")
                return@listStoredPermissions
            }
            val labels = perms.map { p ->
                val kind = BrowserPermissionManager.permissionLabel(p.permission) ?: "perm#${p.permission}"
                "${p.uri} — $kind: ${BrowserPermissionManager.valueLabel(p.value)}"
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Site permissions")
                .setItems(labels) { _, idx ->
                    val perm = perms[idx]
                    AlertDialog.Builder(this)
                        .setTitle(perm.uri)
                        .setItems(arrayOf("Allow", "Block", "Ask")) { _, v ->
                            val value = when (v) {
                                0 -> GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                                1 -> GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                                else -> GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT
                            }
                            permissionManager.setStoredPermission(rt, perm, value)
                            toast("Permission updated")
                        }
                        .show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showSettingsDialog() {
        val options = arrayOf(
            "Appearance: ${store.appearanceMode.replaceFirstChar(Char::uppercase)}",
            "Search engine: ${BrowserPureUtils.engineById(store.searchEngineId).name}",
            "Tracking protection: ${if (store.trackingProtectionStrict) "Strict" else "Standard"}",
            "Home page: ${store.homeUrl}",
        )
        AlertDialog.Builder(this)
            .setTitle("Browser settings")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val modes = arrayOf("auto", "dark", "light")
                        AlertDialog.Builder(this)
                            .setTitle("Appearance")
                            .setItems(arrayOf("Automatic (System)", "Dark", "Light")) { _, i ->
                                store.appearanceMode = modes[i]
                                GeckoRuntimeManager.applyAppearance(modes[i])
                                recreate()
                            }
                            .show()
                    }
                    1 -> {
                        val engines = BrowserPureUtils.SEARCH_ENGINES
                        AlertDialog.Builder(this)
                            .setTitle("Default search engine")
                            .setItems(engines.map { it.name }.toTypedArray()) { _, i ->
                                store.searchEngineId = engines[i].id
                                toast("Search engine: ${engines[i].name}")
                            }
                            .show()
                    }
                    2 -> {
                        val next = !store.trackingProtectionStrict
                        store.trackingProtectionStrict = next
                        GeckoRuntimeManager.applyTrackingStrict(next)
                        toast("Tracking protection: ${if (next) "Strict" else "Standard"}")
                    }
                    3 -> {
                        val input = EditText(this).apply { setText(store.homeUrl) }
                        AlertDialog.Builder(this)
                            .setTitle("Home page URL")
                            .setView(input)
                            .setPositiveButton("Save") { _, _ ->
                                val url = BrowserPureUtils.normalizeAddress(input.text.toString(), store.searchEngineId)
                                if (url != null) {
                                    store.homeUrl = url
                                    toast("Home page saved")
                                } else {
                                    toast("Invalid URL")
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmClearData() {
        val labels = arrayOf("Browsing history", "Cookies & site storage", "Cache", "Site permissions")
        val checked = booleanArrayOf(true, true, true, false)
        AlertDialog.Builder(this)
            .setTitle("Clear browsing data")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Clear") { _, _ ->
                if (checked[0]) historyManager.clear()
                var flags = 0L
                if (checked[1]) flags = flags or BrowserProfileManager.CLEAR_COOKIES_AND_STORAGE
                if (checked[2]) flags = flags or BrowserProfileManager.CLEAR_CACHE
                if (checked[3]) flags = flags or BrowserProfileManager.CLEAR_PERMISSIONS
                if (flags == 0L) {
                    toast("Selected data cleared")
                    return@setPositiveButton
                }
                val rt = GeckoRuntimeManager.peek()
                if (rt == null) {
                    toast("History cleared")
                    return@setPositiveButton
                }
                profileManager.clearBrowsingData(rt, flags) { ok, err ->
                    runOnUiThread {
                        toast(if (ok) "Browsing data cleared" else "Clear failed: ${err ?: "error"}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------- extensions
    private fun showExtensions() {
        extensionManager.list { exts ->
            val items = mutableListOf("Install extension (.xpi HTTPS URL)")
            items.addAll(
                exts.map { info ->
                    "${info.name} v${info.version} (${if (info.enabled) "On" else "Off"})"
                },
            )
            AlertDialog.Builder(this)
                .setTitle("Extensions (${exts.size})")
                .setItems(items.toTypedArray()) { _, which ->
                    if (which == 0) promptInstallExtension()
                    else showExtensionActions(exts[which - 1])
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun promptInstallExtension() {
        val input = EditText(this).apply { hint = "https://addons.mozilla.org/…/addon.xpi" }
        AlertDialog.Builder(this)
            .setTitle("Install extension")
            .setMessage("Provide a Mozilla-signed HTTPS .xpi URL. Unsigned or incompatible desktop extensions will be rejected by GeckoView.")
            .setView(input)
            .setPositiveButton("Install") { _, _ ->
                val uri = input.text.toString().trim()
                extensionManager.install(uri) { _, msg ->
                    runOnUiThread { toast(msg) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExtensionActions(info: ExtensionManager.ExtensionInfo) {
        val perms = if (info.permissions.isEmpty()) "None declared" else info.permissions.joinToString(", ")
        val detail = ScrollView(this).apply {
            addView(TextView(this@GeckoBrowserActivity).apply {
                text = "${info.description}\n\nVersion: ${info.version}\nPermissions: $perms"
                val pad = dp(20)
                setPadding(pad, pad / 2, pad, pad / 2)
            })
        }
        AlertDialog.Builder(this)
            .setTitle(info.name)
            .setView(detail)
            .setPositiveButton(if (info.enabled) "Disable" else "Enable") { _, _ ->
                extensionManager.setEnabled(info.raw, !info.enabled) { msg ->
                    runOnUiThread { toast(msg) }
                }
            }
            .setNeutralButton("Remove") { _, _ ->
                extensionManager.uninstall(info.raw) { msg ->
                    runOnUiThread { toast(msg) }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ------------------------------------------------------------ misc
    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label copied")
    }

    private fun openExternally(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            toast("No external browser available")
        }
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Share link"))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE) return
        if (resultCode != RESULT_OK || data == null) {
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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permissionManager.onRequestPermissionsResult(requestCode, grantResults)
    }

    override fun onPause() {
        super.onPause()
        tabManager.activeTab?.session?.setActive(false)
        tabManager.activeTab?.session?.flushSessionState()
        tabManager.persist()
    }

    override fun onResume() {
        super.onResume()
        if (!minimized) tabManager.activeTab?.session?.setActive(true)
    }

    override fun onDestroy() {
        permissionManager.cancelPending()
        for (tab in tabManager.tabs.toList()) {
            try {
                engine.closeSession(tab)
            } catch (_: Throwable) {
                // runtime may already be shutting down
            }
        }
        minimized = false
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            suggestBox.visibility == View.VISIBLE -> suggestBox.visibility = View.GONE
            findBar.visibility == View.VISIBLE -> toggleFind()
            floatMode && minimized -> {
                minimized = false
                container.visibility = View.VISIBLE
                tabManager.activeTab?.session?.setActive(true)
            }
            tabManager.activeTab?.canGoBack == true -> tabManager.activeTab?.let { engine.goBack(it) }
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private companion object {
        const val REQUEST_FILE = 0xB33
    }
}
