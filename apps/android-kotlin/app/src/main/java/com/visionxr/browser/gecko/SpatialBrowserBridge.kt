package com.visionxr.browser.gecko

import android.app.Activity
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * Trusted-app bridge between the TS spatial UI (running in MainActivity's
 * embedded WebView on https://visionxr.local) and the native GeckoView host.
 *
 * Security:
 *  - Registered ONLY on the trusted shell WebView — never on GeckoView
 *    website sessions.
 *  - Checks [isTrustedOrigin] backed by a @Volatile URL updated on the UI
 *    thread (never calls WebView.getUrl() from the JavaBridge thread).
 *  - Validates protocol version (v == 2), finite IDs, action allowlist,
 *    and delegates URL scheme checks to SpatialBrowserHost / BrowserPureUtils.
 */
class SpatialBrowserBridge(
    private val activity: Activity,
    private val hostProvider: () -> SpatialBrowserHost?,
    private val isTrustedOrigin: () -> Boolean,
) {
    /** Read by JS feature detection: window.VisionXRNative.version === 2. */
    @JavascriptInterface
    fun getVersion(): Int = 2

    @JavascriptInterface
    fun postMessage(json: String) {
        if (!isTrustedOrigin()) return
        if (json.length > MAX_MESSAGE_BYTES) return
        val msg = try {
            JSONObject(json)
        } catch (_: Throwable) {
            return
        }
        if (msg.optInt("v", 0) != 2) return
        val type = msg.optString("type", "")
        val windowId = msg.optInt("windowId", -1)
        if (windowId < 0) return
        val requestId = if (msg.has("id") && !msg.isNull("id")) {
            val raw = msg.opt("id")
            if (raw is Number) raw.toInt() else null
        } else {
            null
        }
        activity.runOnUiThread {
            if (!isTrustedOrigin()) {
                result(requestId, false, "Untrusted origin")
                return@runOnUiThread
            }
            val host = hostProvider() ?: run {
                result(requestId, false, "Native browser unavailable")
                return@runOnUiThread
            }
            when (type) {
                "open" -> host.openWindow(
                    requestId,
                    windowId,
                    msg.optString("url", "about:blank"),
                    msg.optBoolean("privateMode", false),
                )
                "navigate" -> host.navigate(requestId, windowId, msg.optString("url", ""))
                "goBack" -> host.goBack(requestId, windowId)
                "goForward" -> host.goForward(requestId, windowId)
                "reload" -> host.reload(requestId, windowId)
                "stopLoading" -> host.stopLoading(requestId, windowId)
                "close" -> host.closeWindow(requestId, windowId)
                "minimize" -> host.minimize(requestId, windowId)
                "restore" -> host.restore(requestId, windowId)
                "setActive" -> host.setActive(requestId, windowId)
                "setDesktopMode" -> host.setDesktopMode(requestId, windowId, msg.optBoolean("enabled", false))
                "setFullscreen" -> host.setFullscreen(requestId, windowId, msg.optBoolean("enabled", false))
                "find" -> host.findInWindow(
                    requestId,
                    windowId,
                    msg.optString("query", ""),
                    msg.optBoolean("forward", true),
                )
                "clearFind" -> host.clearFindInWindow(requestId, windowId)
                "setAppearance" -> host.setAppearance(requestId, msg.optString("mode", "auto"))
                "clearData" -> host.clearBrowsingData(requestId)
                "listDownloads" -> host.emitDownloadsList(requestId)
                "openStandalone" -> host.openStandaloneBrowser(requestId)
                "rect" -> {
                    val rect = msg.optJSONObject("rect") ?: return@runOnUiThread
                    host.setRect(
                        requestId,
                        windowId,
                        rect.optInt("left", 0),
                        rect.optInt("top", 0),
                        rect.optInt("width", 0),
                        rect.optInt("height", 0),
                        rect.optBoolean("visible", true),
                    )
                }
                else -> result(requestId, false, "Unknown type: $type")
            }
        }
    }

    private fun result(requestId: Int?, ok: Boolean, error: String?) {
        if (requestId == null) return
        val o = JSONObject()
            .put("type", "result")
            .put("id", requestId)
            .put("ok", ok)
        if (error != null) o.put("error", error)
        emit(o.toString())
    }

    private fun emit(json: String) {
        activity.runOnUiThread {
            webViewRef?.evaluateJavascript(
                "window.__visionxrNativeEvent && window.__visionxrNativeEvent(${JSONObject.quote(json)})",
                null,
            )
        }
    }

    companion object {
        private const val MAX_MESSAGE_BYTES = 16_384

        @Volatile
        var webViewRef: android.webkit.WebView? = null

        fun emitToWebView(json: String) {
            val wv = webViewRef ?: return
            wv.post {
                wv.evaluateJavascript(
                    "window.__visionxrNativeEvent && window.__visionxrNativeEvent(${JSONObject.quote(json)})",
                    null,
                )
            }
        }
    }
}
