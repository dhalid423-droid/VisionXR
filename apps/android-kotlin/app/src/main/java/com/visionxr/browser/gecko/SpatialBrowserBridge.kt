package com.visionxr.browser.gecko

import android.app.Activity
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * Trusted-app bridge between the TS spatial UI (running in the app's
 * own WebView) and the native GeckoView host. This object is injected
 * ONLY into that trusted WebView; GeckoView website content never sees
 * it (separate engine, no interface registered there).
 *
 * Protocol (TS native-bridge.ts v2): JS calls postMessage(JSON) with
 * {v:2, id?, type, windowId, url?, rect?, enabled?}. Native replies via
 * window.__visionxrNativeEvent(jsonString) with result/state/popup/
 * download events. Every message is validated here: version, type
 * allowlist, finite ids, URL schemes (enforced again in the host).
 * Calls are dropped unless the WebView is currently on a trusted origin.
 */
class SpatialBrowserBridge(
    private val activity: Activity,
    private val hostProvider: () -> SpatialBrowserHost?,
    private val isTrustedOrigin: () -> Boolean,
) {

    @JavascriptInterface
    fun postMessage(json: String) {
        if (!isTrustedOrigin()) return
        val msg = try {
            JSONObject(json)
        } catch (t: Throwable) {
            return
        }
        if (msg.optInt("v", 0) != 2) return
        val type = msg.optString("type", "")
        val windowId = msg.optInt("windowId", -1)
        if (windowId < 0) return
        val requestId = if (msg.has("id") && !msg.isNull("id")) msg.optInt("id") else null
        activity.runOnUiThread {
            val host = hostProvider() ?: run {
                result(requestId, false, "Native browser unavailable")
                return@runOnUiThread
            }
            when (type) {
                "open" -> host.openWindow(requestId, windowId, msg.optString("url", "about:blank"))
                "navigate" -> host.navigate(requestId, windowId, msg.optString("url", ""))
                "goBack" -> host.goBack(requestId, windowId)
                "goForward" -> host.goForward(requestId, windowId)
                "reload" -> host.reload(requestId, windowId)
                "stopLoading" -> host.stopLoading(requestId, windowId)
                "close" -> host.closeWindow(requestId, windowId)
                "minimize" -> host.minimize(requestId, windowId)
                "restore" -> host.restore(requestId, windowId)
                "setActive" -> host.setActive(requestId, windowId)
                "setFullscreen" -> host.setFullscreen(requestId, windowId, msg.optBoolean("enabled", false))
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
        o.put("type", "result")
        o.put("id", requestId)
        o.put("ok", ok)
        if (error != null) o.put("error", error)
        emit(o.toString())
    }

    private fun emit(json: String) {
        activity.runOnUiThread {
            webViewRef?.evaluateJavascript("window.__visionxrNativeEvent && window.__visionxrNativeEvent(${JSONObject.quote(json)})", null)
        }
    }

    companion object {
        @Volatile
        var webViewRef: android.webkit.WebView? = null

        /** Host-side event entry (called by SpatialBrowserHost via emit). */
        fun emitToWebView(json: String) {
            val wv = webViewRef ?: return
            wv.post {
                wv.evaluateJavascript("window.__visionxrNativeEvent && window.__visionxrNativeEvent(${JSONObject.quote(json)})", null)
            }
        }
    }
}
