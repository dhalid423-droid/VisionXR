package com.visionxr.browser

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Pure JVM browser utilities (no Android framework imports) shared by
 * GeckoBrowserActivity, BrowserActivity, SpatialBrowserHost,
 * BrowserDownloadManager and MainActivity — unit-tested in PureTests.kt.
 */
object BrowserPureUtils {

    data class SearchEngine(val id: String, val name: String, val template: String)

    val SEARCH_ENGINES: List<SearchEngine> = listOf(
        SearchEngine("google", "Google", "https://www.google.com/search?q={q}"),
        SearchEngine("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q={q}"),
        SearchEngine("bing", "Bing", "https://www.bing.com/search?q={q}"),
        SearchEngine("wikipedia", "Wikipedia", "https://en.m.wikipedia.org/w/index.php?search={q}"),
    )

    private val BLOCKED_SCHEMES = listOf(
        "javascript:", "data:", "vbscript:", "file:", "content:", "blob:",
    )

    private val IPV4_RE = Regex("""^\d{1,3}(\.\d{1,3}){3}(:\d+)?$""")
    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun engineById(id: String?): SearchEngine =
        SEARCH_ENGINES.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: SEARCH_ENGINES[0]

    /**
     * Strip whitespace control tricks before scheme inspection so inputs like
     * "java\tscript:alert(1)" are caught identically to "javascript:alert(1)".
     */
    private fun schemeProbe(raw: String): String =
        raw.replace("\t", "").replace("\r", "").replace("\n", "").trim().lowercase(Locale.ROOT)

    /** True only for http:, https:, or about:blank / about: URIs without control chars. */
    fun isSafeNavigationUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (url.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
        val probe = schemeProbe(url)
        if (BLOCKED_SCHEMES.any { probe.startsWith(it) }) return false
        return probe.startsWith("http://") || probe.startsWith("https://") || probe.startsWith("about:")
    }

    /**
     * Normalize address-bar input into a safe URL using [engineId] for search
     * queries (Google by default). Returns null when input is empty or uses a
     * blocked scheme.
     */
    fun normalizeAddress(raw: String?, engineId: String? = "google"): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val probe = schemeProbe(trimmed)
        if (BLOCKED_SCHEMES.any { probe.startsWith(it) }) return null
        if (probe.startsWith("http://") || probe.startsWith("https://") || probe == "about:blank") {
            return trimmed
        }
        val hostPart = trimmed.substringBefore('/').substringBefore('?')
        val isLocal = hostPart.equals("localhost", ignoreCase = true) ||
            hostPart.startsWith("localhost:", ignoreCase = true) ||
            IPV4_RE.matches(hostPart)
        if (isLocal) {
            return "http://$trimmed"
        }
        if (!trimmed.contains(' ') && hostPart.contains('.')) {
            return "https://$trimmed"
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return engineById(engineId).template.replace("{q}", encoded)
    }

    /**
     * Strictly validate a WebView URL before trusting JS bridge calls.
     * Rejects userinfo tricks (https://visionxr.local@evil.com), suffix
     * domains (https://visionxr.local.evil.com), and unexpected schemes/ports.
     */
    fun isTrustedBridgeOrigin(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = URI(url)
            if (uri.userInfo != null) return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            val port = uri.port
            when {
                scheme == "https" && host == "visionxr.local" && (port == -1 || port == 443) -> true
                scheme == "https" && host == "dhalid423-droid.github.io" && (port == -1 || port == 443) -> {
                    (uri.path ?: "").startsWith("/VisionXR")
                }
                scheme == "http" && (host == "127.0.0.1" || host == "localhost") && port == 18765 -> true
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sanitize an untrusted server-provided download filename:
     * removes directory separators, traversal tokens, control characters,
     * illegal filesystem symbols, reserved device names, and enforces a
     * safe length limit while preserving the extension.
     */
    fun sanitizeDownloadFilename(raw: String?, fallback: String = "download"): String {
        val base = raw
            ?.replace('\\', '/')
            ?.substringAfterLast('/')
            ?.replace(Regex("""[\u0000-\u001F\u007F<>:"/\\|?*]"""), "_")
            ?.replace("..", "_")
            ?.trim(' ', '.', '_')
            .orEmpty()
        var candidate = if (base.isEmpty()) fallback else base
        val dot = candidate.lastIndexOf('.')
        val stem = if (dot > 0) candidate.substring(0, dot) else candidate
        val ext = if (dot > 0 && candidate.length - dot <= 16) candidate.substring(dot) else ""
        val safeStem = if (stem.uppercase(Locale.ROOT) in RESERVED_NAMES) "_$stem" else stem
        candidate = safeStem + ext
        val maxLen = 180
        if (candidate.length > maxLen) {
            val allowedStem = (maxLen - ext.length).coerceAtLeast(1)
            candidate = safeStem.take(allowedStem) + ext
        }
        return candidate.ifBlank { fallback }
    }

    /** Append " (1)", " (2)", ... when [name] collides with [existingNames] (case-insensitive). */
    fun dedupeFilename(name: String, existingNames: Set<String>): String {
        val lower = existingNames.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        if (name.lowercase(Locale.ROOT) !in lower) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (n < 10_000) {
            val cand = "$stem ($n)$ext"
            if (cand.lowercase(Locale.ROOT) !in lower) return cand
            n++
        }
        return "$stem-${System.currentTimeMillis()}$ext"
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return ""
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}
