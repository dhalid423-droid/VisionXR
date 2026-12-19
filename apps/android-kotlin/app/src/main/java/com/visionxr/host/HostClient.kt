package com.visionxr.host

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Client for the Rust laptop host (services/host-rust):
 *   GET  /api/status
 *   POST /api/hand   {"landmarks":[[x,y,z] x21]} -> {"gesture":..,"pinch_ratio":..}
 *
 * Uses only java.net (no OkHttp/org.json dependency), so this file also
 * compiles and is tested on the desktop JVM. JSON is built/parsed by hand
 * for the two fixed shapes above — keep it that way unless the protocol
 * (protocol/README.md) grows real structure.
 *
 * Auth parity with the web cast client: when the host runs with
 * `--token`/`VISIONXR_TOKEN`, pass the same token here and every request
 * carries `x-visionxr-token` (never logged, never put in the URL).
 */
class HostClient(
    private val baseUrl: String = "http://192.168.1.10:18765",
    private val timeoutMs: Int = 3000,
    private val authToken: String? = null,
) {
    private fun request(method: String, path: String, body: String?): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                tokenHeaderValue(authToken)?.let { setRequestProperty("x-visionxr-token", it) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchStatusJson(): String? = request("GET", "/api/status", null)

    /** POST one hand (63 floats: 21 x,y,z). Returns the raw JSON reply. */
    fun postHand(flatLandmarks: FloatArray): String? {
        require(flatLandmarks.size >= 63) { "need 63 floats, got ${flatLandmarks.size}" }
        return request("POST", "/api/hand", buildHandJson(flatLandmarks))
    }

    companion object {
        /** Header value for the optional pairing token (null = send none). */
        fun tokenHeaderValue(token: String?): String? = token?.trim()?.takeIf { it.isNotEmpty() }

        fun buildHandJson(flat: FloatArray): String {
            val sb = StringBuilder("{\"landmarks\":[")
            var hands = 0
            var i = 0
            while (i + 2 < flat.size) {
                if (hands > 0) sb.append(',')
                sb.append(String.format(Locale.US, "[%.6f,%.6f,%.6f]", flat[i], flat[i + 1], flat[i + 2]))
                hands++
                i += 3
            }
            sb.append("]}")
            return sb.toString()
        }

        /** Extract a string field like "gesture" from a flat JSON object. */
        fun extractStringField(json: String?, field: String): String? {
            if (json == null) return null
            val key = "\"$field\""
            val k = json.indexOf(key)
            if (k < 0) return null
            val colon = json.indexOf(':', k + key.length)
            if (colon < 0) return null
            var i = colon + 1
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != '"') return null
            val end = json.indexOf('"', i + 1)
            return if (end < 0) null else json.substring(i + 1, end)
        }

        fun extractGesture(json: String?): String? = extractStringField(json, "gesture")

        fun extractPinchRatio(json: String?): Double? {
            if (json == null) return null
            val key = "\"pinch_ratio\""
            val k = json.indexOf(key)
            if (k < 0) return null
            val colon = json.indexOf(':', k + key.length)
            if (colon < 0) return null
            val rest = json.substring(colon + 1).trim()
            val token = rest.takeWhile { it.isDigit() || it == '-' || it == '.' || it == 'e' || it == 'E' || it == '+' }
            return token.toDoubleOrNull()
        }
    }
}
