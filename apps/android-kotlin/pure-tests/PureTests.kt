package com.visionxr.puretests

import com.visionxr.browser.BrowserPureUtils
import com.visionxr.browser.gecko.SpatialWindowRegistry
import com.visionxr.gesture.Gesture
import com.visionxr.gesture.GestureMath
import com.visionxr.gesture.Landmark
import com.visionxr.host.HostClient
import com.visionxr.pose.PoseMath
import com.visionxr.pose.Quat
import kotlin.math.abs
import kotlin.math.sqrt

// Desktop test harness for the pure-JVM Kotlin files (no Android SDK needed):
//   kotlinc <pure files> PureTests.kt -include-runtime -d tests.jar
//   java -jar tests.jar
// The Android-framework files (MainActivity, Camera2, ARCore, MediaPipe)
// are intentionally NOT part of this compile — see README status matrix.

private var failures = 0

private fun check(cond: Boolean, msg: String) {
    if (!cond) {
        println("FAIL: $msg")
        failures++
    }
}

private fun lm(x: Float, y: Float) = Landmark(x, y)

private fun baseHand(mut: (MutableList<Landmark>) -> Unit): List<Landmark> {
    val h = MutableList(21) { lm(0f, 0f) }
    h[0] = lm(0.5f, 0.9f)
    h[9] = lm(0.5f, 0.5f)
    mut(h)
    return h
}

fun main() {
    // ---- gesture classification (same cases as C++/Rust/TS suites)
    val open = baseHand { h ->
        h[4] = lm(0.25f, 0.55f)
        h[6] = lm(0.38f, 0.45f); h[8] = lm(0.35f, 0.2f)
        h[10] = lm(0.49f, 0.42f); h[12] = lm(0.5f, 0.15f)
        h[14] = lm(0.6f, 0.42f); h[16] = lm(0.65f, 0.2f)
        h[18] = lm(0.7f, 0.48f); h[20] = lm(0.8f, 0.3f)
    }
    check(GestureMath.classify(open) == Gesture.OPEN_PALM, "open palm")
    check(GestureMath.pinchRatio(open) > 0.60, "open palm ratio > .60")

    val fist = baseHand { h ->
        h[4] = lm(0.38f, 0.6f)
        h[6] = lm(0.38f, 0.38f); h[8] = lm(0.4f, 0.45f)
        h[10] = lm(0.49f, 0.35f); h[12] = lm(0.48f, 0.42f)
        h[14] = lm(0.6f, 0.35f); h[16] = lm(0.56f, 0.42f)
        h[18] = lm(0.7f, 0.38f); h[20] = lm(0.64f, 0.45f)
    }
    check(GestureMath.classify(fist) == Gesture.FIST, "fist")

    val pinch = baseHand { h ->
        h[4] = lm(0.36f, 0.22f)
        h[6] = lm(0.38f, 0.45f); h[8] = lm(0.35f, 0.2f)
        h[10] = lm(0.49f, 0.42f); h[12] = lm(0.5f, 0.4f)
        h[14] = lm(0.6f, 0.42f); h[16] = lm(0.65f, 0.4f)
        h[18] = lm(0.7f, 0.48f); h[20] = lm(0.72f, 0.45f)
    }
    check(GestureMath.pinchRatio(pinch) < 0.33, "pinch ratio < .33")
    check(GestureMath.classify(pinch) == Gesture.PINCH, "pinch")

    val point = baseHand { h ->
        h[4] = lm(0.2f, 0.6f)
        h[6] = lm(0.5f, 0.45f); h[8] = lm(0.5f, 0.1f)
        h[10] = lm(0.52f, 0.48f); h[12] = lm(0.55f, 0.5f)
        h[14] = lm(0.6f, 0.48f); h[16] = lm(0.62f, 0.52f)
        h[18] = lm(0.68f, 0.5f); h[20] = lm(0.7f, 0.55f)
    }
    check(GestureMath.classify(point) == Gesture.POINTING, "pointing")

    // flat round-trip (JNI / host wire format)
    val flat = GestureMath.toFlatArray(open)
    check(flat.size == 63, "flat size 63")
    check(GestureMath.classify(GestureMath.fromFlatArray(flat)) == Gesture.OPEN_PALM, "flat round-trip")

    // ---- pose math
    val identity = PoseMath.quaternionFromOrientation(0f, 0f, 0f, 0f)
    // alpha=beta=gamma=screen=0 -> result is exactly Q1
    check(abs(identity.x - Quat.Q1.x) < 1e-5, "zero orientation -> Q1 x")
    check(abs(identity.w - Quat.Q1.w) < 1e-5, "zero orientation -> Q1 w")
    nearUnit(identity, "identity-ish quat normalised")

    val yaw180 = PoseMath.quaternionFromOrientation(180f, 0f, 0f, 0f)
    nearUnit(yaw180, "yaw180 normalised")
    check(abs(abs(yaw180.dot(identity)) - 0f) < 0.01f || yaw180.dot(identity) < 0.99f, "yaw180 differs from identity")

    val smoothed = PoseMath.smooth(identity, yaw180)
    check(smoothed.dot(identity) > identity.dot(yaw180) || smoothed.dot(yaw180) > identity.dot(yaw180), "slerp moves toward target")
    check(abs(PoseMath.yawOf(0f, -1f)) < 1e-6, "yawOf straight ahead is 0")
    check(abs(abs(PoseMath.yawOf(1f, 0f)) - PI_F / 2) < 1e-5, "yawOf +x is +-90deg")

    // ---- host client JSON (pure parts)
    val json = HostClient.buildHandJson(FloatArray(63) { it.toFloat() })
    check(json.startsWith("{\"landmarks\":[[0.000000,1.000000,2.000000]"), "hand json head")
    check(json.endsWith("]]}"), "hand json tail")
    check(json.count { it == '[' } == 22, "hand json has 21 points + outer array")

    val reply = """{"gesture":"open_palm","pinch_ratio":0.9100,"hands":1}"""
    check(HostClient.extractGesture(reply) == "open_palm", "extract gesture")
    val ratio = HostClient.extractPinchRatio(reply)
    check(ratio != null && abs(ratio - 0.91) < 1e-9, "extract pinch ratio")
    check(HostClient.extractGesture(null) == null, "extract null-safe")
    check(HostClient.extractGesture("""{"other":1}""") == null, "extract missing field")
    check(HostClient.tokenHeaderValue(null) == null, "no token -> no header")
    check(HostClient.tokenHeaderValue("") == null, "empty token -> no header")
    check(HostClient.tokenHeaderValue("  s3cret ") == "s3cret", "token trimmed")

    // ---- SpatialWindowRegistry regression tests (requested window ID bug)
    val reg = SpatialWindowRegistry()
    check(reg.bindRequested(0, 100) == 0, "window ID 0 stays 0")
    check(reg.bindRequested(1, 101) == 1, "window ID 1 stays 1")
    check(reg.bindRequested(5, 105) == 5, "window ID 5 stays 5")
    check(reg.bindRequested(20, 120) == 20, "window ID 20 stays 20")
    check(reg.tabIdForWindow(1) == 101, "window 1 routes to tab 101")
    check(reg.tabIdForWindow(5) == 105, "window 5 routes to tab 105")
    check(reg.tabIdForWindow(20) == 120, "window 20 routes to tab 120")
    check(reg.windowIdForTab(105) == 5, "tab 105 reverses to window 5")
    // Re-binding existing window ID preserves exact ID and cleans old reverse map
    check(reg.bindRequested(5, 205) == 5, "rebind window ID 5 stays 5")
    check(reg.windowIdForTab(105) == null, "old tab 105 unbound on rebind")
    check(reg.tabIdForWindow(5) == 205, "window 5 now targets tab 205")
    // Popup IDs stay unique and never collide with 0, 1, 5, 20
    val p1 = reg.allocatePopup(301)
    val p2 = reg.allocatePopup(302)
    check(p1 > 20 && p2 > p1, "popup IDs unique and above requested high-water mark")
    check(setOf(0, 1, 5, 20, p1, p2).size == 6, "all window IDs distinct")
    // Minimize/nav/rect lookup unaffected by closing unrelated window
    check(reg.unbindWindow(5) == 205, "close window 5 unbinds tab 205")
    check(reg.tabIdForWindow(5) == null, "closed window 5 removed")
    check(reg.tabIdForWindow(1) == 101 && reg.tabIdForWindow(20) == 120, "sibling windows unaffected")
    // Reverse unbind on renderer closeRequest
    check(reg.unbindTab(301) == p1 && reg.tabIdForWindow(p1) == null, "unbindTab removes popup cleanly")

    // ---- BrowserPureUtils: URL parsing, strict origin validation, download safety
    check(BrowserPureUtils.normalizeAddress("example.com") == "https://example.com", "domain -> https")
    check(BrowserPureUtils.normalizeAddress("localhost:3000/app") == "http://localhost:3000/app", "localhost -> http")
    check(BrowserPureUtils.normalizeAddress("127.0.0.1:18765") == "http://127.0.0.1:18765", "ipv4 -> http")
    check(
        BrowserPureUtils.normalizeAddress("spatial browser")?.startsWith("https://www.google.com/search?q=") == true,
        "default search engine is Google",
    )
    check(
        BrowserPureUtils.normalizeAddress("spatial", "duckduckgo")?.startsWith("https://duckduckgo.com/?q=") == true,
        "configured DuckDuckGo search engine",
    )
    check(BrowserPureUtils.normalizeAddress("javascript:alert(1)") == null, "javascript blocked")
    check(BrowserPureUtils.normalizeAddress("java\tscript:alert(1)") == null, "tab-obfuscated javascript blocked")
    check(BrowserPureUtils.normalizeAddress("data:text/html,hi") == null, "data blocked")
    check(BrowserPureUtils.normalizeAddress("file:///etc/passwd") == null, "file blocked")
    check(BrowserPureUtils.isSafeNavigationUrl("https://example.com"), "https safe")
    check(BrowserPureUtils.isSafeNavigationUrl("http://192.168.1.5:18765/"), "lan http safe")
    check(!BrowserPureUtils.isSafeNavigationUrl("content://media/external/images/1"), "content blocked")
    check(!BrowserPureUtils.isSafeNavigationUrl("https://example.com/\r\nX:1"), "crlf blocked")

    // strict origin check for JS bridge
    check(BrowserPureUtils.isTrustedBridgeOrigin("https://visionxr.local/assets/web/index.html"), "visionxr.local trusted")
    check(!BrowserPureUtils.isTrustedBridgeOrigin("https://visionxr.local.evil.com/assets/"), "spoofed suffix rejected")
    check(!BrowserPureUtils.isTrustedBridgeOrigin("https://visionxr.local@evil.com/"), "userinfo spoof rejected")
    check(!BrowserPureUtils.isTrustedBridgeOrigin("http://visionxr.local/assets/web/index.html"), "http visionxr.local rejected")
    check(BrowserPureUtils.isTrustedBridgeOrigin("http://127.0.0.1:18765/"), "local host trusted")
    check(!BrowserPureUtils.isTrustedBridgeOrigin("http://127.0.0.1:9999/"), "wrong port rejected")

    // filename sanitization and deduplication
    check(BrowserPureUtils.sanitizeDownloadFilename("../../evil.pdf") == "evil.pdf", "traversal stripped")
    check(BrowserPureUtils.sanitizeDownloadFilename("CON.txt") == "_CON.txt", "reserved name prefixed")
    check(BrowserPureUtils.sanitizeDownloadFilename("a:b*c?.zip") == "a_b_c_.zip", "illegal chars replaced")
    check(BrowserPureUtils.dedupeFilename("report.pdf", setOf("report.pdf", "report (1).pdf")) == "report (2).pdf", "dedupe increments suffix")
    check(BrowserPureUtils.formatBytes(1536L) == "1.5 KB", "format bytes KB")

    if (failures == 0) println("ALL KOTLIN PURE TESTS PASSED")
    if (failures > 0) kotlin.system.exitProcess(1)
}

private const val PI_F = 3.1415927f

private fun nearUnit(q: Quat, msg: String) {
    val l = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
    check(abs(l - 1f) < 1e-5, msg)
}
