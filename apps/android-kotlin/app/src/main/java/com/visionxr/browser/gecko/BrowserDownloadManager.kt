package com.visionxr.browser.gecko

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.URLUtil
import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.OutputStream

/**
 * Downloads arriving through GeckoView's ContentDelegate.onExternalResponse:
 * the response body stream is copied to the public Downloads collection
 * (MediaStore on API 29+, app-external files below) on a worker thread.
 * The filename comes from Content-Disposition when present, else from
 * URLUtil.guessFileName. Successful downloads are recorded in
 * BrowserStore so the Saved → Downloads list stays truthful.
 */
class BrowserDownloadManager(
    private val context: Context,
    private val store: BrowserStore,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun handleExternalResponse(response: WebResponse, onDone: (name: String, ok: Boolean) -> Unit) {
        val uri = response.uri ?: run {
            response.body?.closeQuietly()
            return
        }
        val name = guessFileName(response, uri)
        val body = response.body
        if (body == null) {
            onDone(name, false)
            return
        }
        Thread {
            var ok = false
            try {
                openOutput(name).use { out ->
                    body.use { input -> input.copyTo(out) }
                }
                ok = true
            } catch (t: Throwable) {
                ok = false
            } finally {
                body.closeQuietly()
            }
            if (ok) store.addDownload(name, uri)
            mainHandler.post { onDone(name, ok) }
        }.start()
    }

    private fun guessFileName(response: WebResponse, uri: String): String {
        val disposition = headerValue(response, "Content-Disposition")
        val type = headerValue(response, "Content-Type")
        val guessed = URLUtil.guessFileName(uri, disposition, type)
        return guessed.ifBlank { "download" }
    }

    private fun headerValue(response: WebResponse, name: String): String? {
        return try {
            val headers = response.headers ?: return null
            for ((key, value) in headers) {
                if (key.equals(name, ignoreCase = true)) {
                    return when (value) {
                        is Array<*> -> value.firstOrNull()?.toString()
                        is List<*> -> value.firstOrNull()?.toString()
                        else -> value?.toString()
                    }
                }
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    private fun openOutput(name: String): OutputStream {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val itemUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            return context.contentResolver.openOutputStream(itemUri)
                ?: throw IllegalStateException("MediaStore stream failed")
        }
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("No downloads directory")
        return File(dir, name).outputStream()
    }

    private fun java.io.InputStream?.closeQuietly() {
        try {
            this?.close()
        } catch (t: Throwable) {
            // already closed
        }
    }
}
