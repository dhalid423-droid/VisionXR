package com.visionxr.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.visionxr.browser.BrowserActivity
import com.visionxr.browser.BrowserStore
import java.net.URLEncoder

/**
 * Primary VisionXR browser: Mozilla GeckoView inside the spatial shell.
 *
 * GeckoView is an Android View, so (like the WebView fallback) it
 * presents as an immersive activity over the camera shell rather than a
 * Three.js texture — the content stays live, interactive and hardware
 * accelerated. A compact "floating window" mode shrinks the whole
 * browser column into a draggable card over the shell. If Gecko cannot
 * initialise on this device/process, the activity hands off to the
 * WebView BrowserActivity instead of showing a dead screen.
 */
class GeckoBrowserActivity : Activity() {

    private lateinit var store: BrowserStore
    private lateinit var tabManager: BrowserTabManager
    private lateinit var engine: GeckoBrowserEngine
    private lateinit var historyManager: BrowserHistoryManager
    private lateinit var bookmarkManager: BrowserBookmarkManager
    private lateinit var extensionManager: ExtensionManager
    private lateinit var permissionManager: BrowserPermissionManager

    private lateinit var outerFrame: FrameLayout
    private lateinit var browserColumn: LinearLayout
    private lateinit var container: FrameLayout
    private lateinit var toolbar: LinearLayout
    private lateinit var tabStrip: HorizontalScrollView
    private lateinit var tabStripRow: LinearLayout
    private lateinit var addressBar: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var starButton: Button
    private lateinit var reloadButton: Button
    private lateinit var backButton: Button
    private lateinit var fwdButton: Button
    private lateinit var desktopButton: Button

    private var floatMode = false
    private var minimized = false
    private var loadErrorShown = false

    private val engineListener = object : BrowserEngine.Listener {
        override fun onLocation(tabId: Int, url: String) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tabManager.activeTab === tab) {
                if (addressBar.text.toString() != url) {
                    addressBar.setText(url)
                    addressBar.setSelection(url.length)
                }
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
            reloadButton.text = if (tabManager.activeTab?.loading == true) "✕" else "⟳"
        }

        override fun onPageStarted(tabId: Int, url: String) {
            if (tabManager.activeTab?.id == tabId) {
                loadErrorShown = false
                errorOverlay.visibility = View.GONE
                progressBar.visibility = View.VISIBLE
            }
        }

        override fun onPageFinished(tabId: Int, success: Boolean) {
            val tab = tabManager.tabById(tabId) ?: return
            if (tabManager.activeTab === tab) {
                progressBar.visibility = View.GONE
                reloadButton.text = "⟳"
                titleOrHost(tab)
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

        override fun onFullscreen(fullscreen: Boolean) {
            setChromeVisible(!fullscreen)
        }

        override fun onExternalScheme(uri: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            } catch (t: Throwable) {
                toast("No app can open this link")
            }
        }

        override fun onContextMenu(tabId: Int, linkUri: String?, srcUri: String?) {
            val items = mutableListOf<String>()
            val actions = mutableListOf<() -> Unit>()
            if (!linkUri.isNullOrBlank()) {
                items.add("Open link in new tab")
                actions.add { openTab(linkUri) }
                items.add("Share link")
                actions.add { shareText(linkUri) }
            }
            if (!srcUri.isNullOrBlank() && srcUri != linkUri) {
                items.add("Open image in new tab")
                actions.add { openTab(srcUri) }
            }
            if (items.isEmpty()) {
                toast("Nothing to do for this element")
                return
            }
            AlertDialog.Builder(this@GeckoBrowserActivity)
                .setItems(items.toTypedArray()) { _, which -> actions[which]() }
                .show()
        }

        override fun onCrash(tabId: Int) {
            val tab = tabManager.tabById(tabId) ?: return
            toast("Page crashed — restoring tab")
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
            loadErrorShown = true
            errorText.text = "Couldn't load ${uri.ifBlank { "this page" }}.\nCheck the address or your connection."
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
            toast("Download blocked")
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
            } catch (t: Throwable) {
                engine.cancelFilePrompt()
                toast("No file picker available")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = try {
            GeckoRuntimeManager.get(this)
        } catch (t: Throwable) {
            // Gecko unavailable (ABI/process): WebView fallback, no dead end.
            startActivity(Intent(this, BrowserActivity::class.java))
            finish()
            return
        }
        store = BrowserStore(this)
        tabManager = BrowserTabManager(store)
        tabManager.restore()
        if (tabManager.tabs.isEmpty()) {
            tabManager.addTab(HOME_URL, "Home")
        }
        historyManager = BrowserHistoryManager(store)
        bookmarkManager = BrowserBookmarkManager(store)
        val profileManager = BrowserProfileManager()
        permissionManager = BrowserPermissionManager(this)
        val downloadManager = BrowserDownloadManager(this, store)
        extensionManager = ExtensionManager(runtime)
        engine = GeckoBrowserEngine(this, runtime, tabManager, profileManager, permissionManager, downloadManager)
        engine.listener = engineListener

        buildUi()
        engine.attachTo(container)
        val active = tabManager.activeTab ?: return
        engine.activateTab(active)
        if (active.url.isBlank()) engine.load(active, HOME_URL)
        addressBar.setText(active.url)
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    // ------------------------------------------------------------------ UI
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun glassBg(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(Color.argb(242, 18, 20, 30))
        setStroke(dp(1), Color.argb(46, 255, 255, 255))
    }

    private fun buildUi() {
        outerFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(120, 4, 6, 12))
        }
        browserColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg()
            elevation = dp(12).toFloat()
        }
        outerFrame.addView(
            browserColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        tabStripRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabStrip = HorizontalScrollView(this).apply {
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
        backButton = navButton("‹") { tabManager.activeTab?.let { engine.goBack(it) } }
        fwdButton = navButton("›") { tabManager.activeTab?.let { engine.goForward(it) } }
        reloadButton = navButton("⟳") {
            val tab = tabManager.activeTab ?: return@navButton
            if (tab.loading) engine.stop(tab) else engine.reload(tab)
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
        val tabsButton = navButton("Tabs") {
            tabStrip.visibility = if (tabStrip.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val saved = navButton("Saved") { showSavedMenu() }
        val find = navButton("Find") { toggleFind() }
        desktopButton = navButton("🖥") {
            val tab = tabManager.activeTab ?: return@navButton
            engine.setDesktopMode(tab, !tab.desktopMode)
            toast(if (tab.desktopMode) "Desktop site on" else "Mobile site on")
        }
        val floatBtn = navButton("⤡") { toggleFloatMode() }
        val minBtn = navButton("—") {
            minimized = !minimized
            container.visibility = if (minimized) View.GONE else View.VISIBLE
            if (!minimized) tabManager.activeTab?.session?.setActive(true)
            else tabManager.activeTab?.session?.setActive(false)
        }
        listOf(backButton, fwdButton, reloadButton).forEach { toolbar.addView(it) }
        toolbar.addView(addressBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(starButton)
        toolbar.addView(tabsButton)
        toolbar.addView(saved)
        toolbar.addView(find)
        toolbar.addView(desktopButton)
        toolbar.addView(floatBtn)
        toolbar.addView(minBtn)
        browserColumn.addView(toolbar)
        enableToolbarDrag()

        findBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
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
                    applyFind(true)
                    true
                } else {
                    false
                }
            }
        }
        findBar.addView(findInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        findBar.addView(navButton("▲") { applyFind(true) })
        findBar.addView(navButton("▼") { applyFind(false) })
        findBar.addView(navButton("✕") { toggleFind() })
        browserColumn.addView(findBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        browserColumn.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)))

        container = FrameLayout(this)
        browserColumn.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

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
    }

    private fun navButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(7), dp(6), dp(7), dp(6))
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------- float / drag
    private fun toggleFloatMode() {
        floatMode = !floatMode
        applyColumnLayout()
        toast(if (floatMode) "Floating window — toolbar drag kore soran" else "Fullscreen browser")
    }

    private fun applyColumnLayout() {
        val lp = browserColumn.layoutParams as FrameLayout.LayoutParams
        if (floatMode) {
            lp.width = (resources.displayMetrics.widthPixels * 0.9).toInt()
            lp.height = (resources.displayMetrics.heightPixels * 0.66).toInt()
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
        tabStrip.visibility = if (visible && tabStrip.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        findBar.visibility = View.GONE
        progressBar.visibility = if (visible) progressBar.visibility else View.GONE
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (visible) {
            View.SYSTEM_UI_FLAG_VISIBLE
        } else {
            View.SYSTEM_UI_FLAG_IMMERSIVE or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    // ------------------------------------------------------------- find
    private fun toggleFind() {
        if (findBar.visibility == View.VISIBLE) {
            findBar.visibility = View.GONE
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
    private fun openTab(url: String) {
        val tab = tabManager.addTab(url)
        engine.activateTab(tab)
        addressBar.setText(url)
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    private fun switchTab(index: Int) {
        val tab = tabManager.switchTo(index) ?: return
        engine.activateTab(tab)
        addressBar.setText(tab.url)
        addressBar.setSelection(tab.url.length)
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
        refreshTabStrip()
        updateNavButtons()
        refreshStar()
    }

    private fun refreshTabStrip() {
        tabStripRow.removeAllViews()
        tabManager.tabs.forEachIndexed { index, tab ->
            val isActive = index == tabManager.activeIndex
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.argb(if (isActive) 90 else 36, 94, 224, 255))
                }
                setPadding(dp(10), dp(6), dp(4), dp(6))
            }
            val label = TextView(this).apply {
                text = (if (tab.privateMode) "🕶 " else "") + shortHost(tab)
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 1
                setPadding(0, 0, dp(6), 0)
                setOnClickListener { switchTab(index) }
            }
            val close = Button(this).apply {
                text = "✕"
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(4), dp(2), dp(4), dp(2))
                setOnClickListener { closeTab(index) }
            }
            chip.addView(label)
            chip.addView(close)
            chip.setOnLongClickListener {
                showTabMenu(index)
                true
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, dp(6), 0)
            tabStripRow.addView(chip, lp)
        }
        val plus = navButton("+") { openTab(HOME_URL) }
        tabStripRow.addView(plus)
    }

    private fun showTabMenu(index: Int) {
        val tab = tabManager.tabs.getOrNull(index) ?: return
        val labels = arrayListOf("Duplicate tab", if (tab.desktopMode) "Mobile site" else "Desktop site", "Close tab")
        AlertDialog.Builder(this)
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> tabManager.duplicateTab(index)?.let { dup ->
                        engine.activateTab(dup)
                        addressBar.setText(dup.url)
                        refreshTabStrip()
                    }
                    1 -> {
                        engine.setDesktopMode(tab, !tab.desktopMode)
                        toast(if (tab.desktopMode) "Desktop site on" else "Mobile site on")
                    }
                    else -> closeTab(index)
                }
            }
            .show()
    }

    private fun shortHost(tab: BrowserTabManager.Tab): String {
        val t = tab.title.ifBlank { tab.url }
        return if (t.length > 26) t.substring(0, 26) + "…" else t
    }

    private fun titleOrHost(tab: BrowserTabManager.Tab) {
        if (tab.title.isBlank()) tab.title = try {
            Uri.parse(tab.url).host ?: tab.url
        } catch (t: Throwable) {
            tab.url
        }
    }

    // --------------------------------------------------------- address bar
    private fun currentUrl(): String = tabManager.activeTab?.url ?: HOME_URL

    private fun submitAddress(raw: String) {
        val url = normalizeAddress(raw) ?: return
        val tab = tabManager.activeTab ?: return
        engine.load(tab, url)
        addressBar.setText(url)
        errorOverlay.visibility = View.GONE
    }

    private fun normalizeAddress(raw: String): String? {
        val u = raw.trim()
        if (u.isEmpty()) return null
        val lower = u.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("data:") ||
            lower.startsWith("file:") || lower.startsWith("content:") ||
            lower.startsWith("blob:") || lower.startsWith("vbscript:")
        ) {
            toast("Blocked address type")
            return null
        }
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower == "about:blank") return u
        val hostPart = u.substringBefore('/').substringBefore('?')
        if (u.contains(' ') || !hostPart.contains('.')) {
            return "https://www.google.com/search?q=" + URLEncoder.encode(u, "UTF-8")
        }
        return "https://$u"
    }

    private fun updateNavButtons() {
        val tab = tabManager.activeTab
        backButton.isEnabled = tab?.canGoBack == true
        fwdButton.isEnabled = tab?.canGoForward == true
        backButton.alpha = if (backButton.isEnabled) 1f else 0.35f
        fwdButton.alpha = if (fwdButton.isEnabled) 1f else 0.35f
        reloadButton.text = if (tab?.loading == true) "✕" else "⟳"
    }

    // ------------------------------------------------------------ saved
    private fun toggleBookmarkCurrent() {
        val tab = tabManager.activeTab ?: return
        if (tab.url.isBlank()) return
        val added = bookmarkManager.toggle(tab.url, tab.title.ifBlank { tab.url })
        refreshStar()
        toast(if (added) "★ Bookmark save hoyeche" else "Bookmark sorano hoyeche")
    }

    private fun refreshStar() {
        val tab = tabManager.activeTab ?: return
        starButton.text = if (bookmarkManager.isBookmarked(tab.url)) "★" else "☆"
    }

    private fun showSavedMenu() {
        val items = mutableListOf("Bookmarks", "History", "Downloads")
        if (tabManager.hasRecentlyClosed()) items.add("Reopen closed tab")
        items.add("New private tab")
        items.add("Extensions")
        items.add("Clear browsing data")
        AlertDialog.Builder(this)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Bookmarks" -> showEntryList("Bookmarks", bookmarkManager.list().map { it.title to it.url })
                    "History" -> showEntryList("History", historyManager.list().map { it.title to it.url })
                    "Downloads" -> showEntryList("Downloads", store.downloads().map { it.name to it.url })
                    "Reopen closed tab" -> tabManager.reopenClosedTab()?.let { tab ->
                        engine.activateTab(tab)
                        addressBar.setText(tab.url)
                        refreshTabStrip()
                    }
                    "New private tab" -> {
                        val tab = tabManager.addTab(HOME_URL, "Private", privateMode = true)
                        engine.activateTab(tab)
                        addressBar.setText(tab.url)
                        refreshTabStrip()
                        toast("🕶 Private tab — history/talader save hobe na")
                    }
                    "Extensions" -> showExtensions()
                    "Clear browsing data" -> confirmClearData()
                }
            }
            .show()
    }

    private fun showEntryList(title: String, entries: List<Pair<String, String>>) {
        if (entries.isEmpty()) {
            toast("$title khali")
            return
        }
        val labels = entries.map { it.first.ifBlank { it.second } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                val url = entries[which].second
                val tab = tabManager.activeTab ?: return@setItems
                engine.load(tab, url)
                addressBar.setText(url)
            }
            .show()
    }

    private fun confirmClearData() {
        AlertDialog.Builder(this)
            .setTitle("Clear browsing data?")
            .setMessage("History clear hobe. (Cookies/storage clear pinned GeckoView 145 API-te available na — README limitation dekhen.) Bookmarks thakbe.")
            .setPositiveButton("Clear") { _, _ ->
                historyManager.clear()
                try {
                    GeckoRuntimeManager.peek()?.let {
                        BrowserProfileManager().clearBrowsingData(it)
                    }
                } catch (t: Throwable) {
                    // storage clear unavailable — history already cleared
                }
                toast("Browsing data clear hoyeche")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------- extensions
    private fun showExtensions() {
        extensionManager.list { exts ->
            val items = mutableListOf("Install extension from URL (.xpi https)")
            items.addAll(exts.map { it.id })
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
        val input = EditText(this).apply { hint = "https://…/extension.xpi" }
        AlertDialog.Builder(this)
            .setTitle("Install extension")
            .setMessage("Mozilla-signed .xpi URL din. Unsigned package Gecko reject korbe.")
            .setView(input)
            .setPositiveButton("Install") { _, _ ->
                val uri = input.text.toString().trim()
                if (!uri.startsWith("https://")) {
                    toast("Sudhu https .xpi URL cholbe")
                    return@setPositiveButton
                }
                extensionManager.install(uri) { toast(it) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExtensionActions(ext: org.mozilla.geckoview.WebExtension) {
        AlertDialog.Builder(this)
            .setTitle(ext.id)
            .setItems(arrayOf("Enable", "Disable", "Remove")) { _, which ->
                when (which) {
                    0 -> extensionManager.setEnabled(ext, true) { toast(it) }
                    1 -> extensionManager.setEnabled(ext, false) { toast(it) }
                    else -> extensionManager.uninstall(ext) { toast(it) }
                }
            }
            .show()
    }

    // ------------------------------------------------------------ misc
    private fun openExternally(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            toast("No external browser found")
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
        tabManager.activeTab?.session?.setActive(true)
    }

    override fun onDestroy() {
        for (tab in tabManager.tabs) {
            try {
                engine.closeSession(tab)
            } catch (t: Throwable) {
                // runtime may already be shutting down with the process
            }
        }
        minimized = false
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            findBar.visibility == View.VISIBLE -> toggleFind()
            floatMode && minimized -> {
                minimized = false
                container.visibility = View.VISIBLE
            }
            tabManager.activeTab?.canGoBack == true -> tabManager.activeTab?.let { engine.goBack(it) }
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private companion object {
        const val HOME_URL = "https://www.google.com"
        const val REQUEST_FILE = 0xB33
    }
}
