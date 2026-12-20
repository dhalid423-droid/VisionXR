package com.visionxr.browser.gecko

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.URLUtil
import com.visionxr.browser.BrowserPureUtils
import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded, sanitized download manager for GeckoView's
 * ContentDelegate.onExternalResponse:
 *  - Uses a fixed 2-thread ExecutorService (never unbounded raw threads).
 *  - Sanitizes untrusted server filenames against traversal, illegal chars,
 *    reserved device names, and excessive length (BrowserPureUtils).
 *  - Deduplicates colliding filenames within the session/store.
 *  - Tracks active queue, bytes downloaded, total size, cancellation, and
 *    records completed/failed/cancelled entries in BrowserStore.
 *  - Posts completion notifications on API 26+ (checking POST_NOTIFICATIONS
 *    on API 33+).
 *  - Exposes safe Open / Share intents using the saved MediaStore URI.
 */
class BrowserDownloadManager(
    private val context: Context,
    private val store: BrowserStore,
) {
    data class ActiveDownload(
        val id: String,
        val name: String,
        val url: String,
        val mimeType: String,
        @Volatile var bytesRead: Long = 0L,
        @Volatile var totalBytes: Long = -1L,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    interface Listener {
        fun onProgress(download: ActiveDownload)
        fun onComplete(entry: BrowserStore.DownloadEntry, ok: Boolean)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = ConcurrentHashMap<String, ActiveDownload>()
    private val idSeq = AtomicInteger(1)
    private val notifSeq = AtomicInteger(4000)

    @Volatile
    var listener: Listener? = null

    fun activeDownloads(): List<ActiveDownload> = active.values.sortedBy { it.id }

    fun cancel(id: String): Boolean {
        val dl = active[id] ?: return false
        dl.cancelled.set(true)
        return true
    }

    fun handleExternalResponse(response: WebResponse, onDone: (name: String, ok: Boolean) -> Unit) {
        val uri = response.uri
        val body = response.body
        if (uri.isBlank() || body == null) {
            body.closeQuietly()
            onDone("download", false)
            return
        }
        val rawName = guessFileName(response, uri)
        val mime = headerValue(response, "Content-Type")
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val totalBytes = headerValue(response, "Content-Length")?.trim()?.toLongOrNull() ?: -1L
        val existingNames = HashSet<String>().apply {
            store.downloads().forEach { add(it.name) }
            active.values.forEach { add(it.name) }
        }
        val sanitized = BrowserPureUtils.sanitizeDownloadFilename(rawName)
        val uniqueName = BrowserPureUtils.dedupeFilename(sanitized, existingNames)
        val dlId = "dl-${System.currentTimeMillis()}-${idSeq.getAndIncrement()}"
        val task = ActiveDownload(dlId, uniqueName, uri, mime, totalBytes = totalBytes)
        active[dlId] = task

        ensureChannel()
        executor.execute {
            var ok = false
            var savedUri = ""
            var status = BrowserStore.STATUS_FAILED
            var written = 0L
            var outItemUri: Uri? = null
            try {
                val (outputStream, itemUri) = openOutput(uniqueName, mime)
                outItemUri = itemUri
                outputStream.use { out ->
                    body.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            if (task.cancelled.get()) {
                                status = BrowserStore.STATUS_CANCELLED
                                break
                            }
                            val read = input.read(buffer)
                            if (read < 0) {
                                ok = true
                                status = BrowserStore.STATUS_COMPLETED
                                break
                            }
                            out.write(buffer, 0, read)
                            written += read
                            task.bytesRead = written
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 200L) {
                                lastEmit = now
                                mainHandler.post { listener?.onProgress(task) }
                            }
                        }
                    }
                }
                if (ok) {
                    savedUri = outItemUri?.toString().orEmpty()
                } else {
                    deletePartial(outItemUri)
                }
            } catch (_: Throwable) {
                ok = false
                status = if (task.cancelled.get()) BrowserStore.STATUS_CANCELLED else BrowserStore.STATUS_FAILED
                deletePartial(outItemUri)
            } finally {
                body.closeQuietly()
                active.remove(dlId)
            }
            val entry = BrowserStore.DownloadEntry(
                id = dlId,
                name = uniqueName,
                url = uri,
                mimeType = mime,
                sizeBytes = written,
                contentUri = savedUri,
                status = status,
                timestampMs = System.currentTimeMillis(),
            )
            store.recordDownload(entry)
            mainHandler.post {
                if (ok) postNotification(uniqueName, savedUri, mime)
                listener?.onComplete(entry, ok)
                onDone(uniqueName, ok)
            }
        }
    }

    private fun guessFileName(response: WebResponse, uri: String): String {
        val disposition = headerValue(response, "Content-Disposition")
        val type = headerValue(response, "Content-Type")
        val guessed = URLUtil.guessFileName(uri, disposition, type)
        return guessed.ifBlank { "download" }
    }

    private fun headerValue(response: WebResponse, name: String): String? = try {
        val headers = response.headers
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    } catch (_: Throwable) {
        null
    }

    private fun openOutput(name: String, mime: String): Pair<OutputStream, Uri?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val itemUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            val stream = context.contentResolver.openOutputStream(itemUri)
                ?: throw IllegalStateException("MediaStore stream failed")
            return stream to itemUri
        }
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("No downloads directory")
        val file = File(dir, name)
        return file.outputStream() to Uri.fromFile(file)
    }

    private fun deletePartial(uri: Uri?) {
        if (uri == null) return
        try {
            if (uri.scheme == "content") {
                context.contentResolver.delete(uri, null, null)
            } else if (uri.scheme == "file") {
                uri.path?.let { File(it).delete() }
            }
        } catch (_: Throwable) {
            // best-effort cleanup of incomplete download
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Browser downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Completion notifications for files downloaded in VisionXR Browser"
            }
            nm.createNotificationChannel(channel)
        } catch (_: Throwable) {
            // notifications unavailable
        }
    }

    private fun postNotification(name: String, uriStr: String, mime: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(context)
            }
            builder
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download complete")
                .setContentText(name)
                .setAutoCancel(true)
            if (uriStr.startsWith("content://")) {
                val open = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(uriStr), mime.ifBlank { "*/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val pi = android.app.PendingIntent.getActivity(
                    context,
                    notifSeq.get(),
                    open,
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                )
                builder.setContentIntent(pi)
            }
            nm.notify(notifSeq.getAndIncrement(), builder.build())
        } catch (_: Throwable) {
            // notification display must never crash downloads
        }
    }

    private fun InputStream?.closeQuietly() {
        try {
            this?.close()
        } catch (_: Throwable) {
            // already closed
        }
    }

    companion object {
        private const val CHANNEL_ID = "visionxr_downloads"
        private val executor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "visionxr-download").apply { isDaemon = true }
        }

        fun openDownload(context: Context, entry: BrowserStore.DownloadEntry): Boolean {
            val uri = entry.contentUri.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: return false
            if (uri.scheme != "content") return false
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, entry.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                context.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: Throwable) {
                false
            }
        }

        fun shareDownload(context: Context, entry: BrowserStore.DownloadEntry): Boolean {
            val uri = entry.contentUri.takeIf { it.isNotBlank() }?.let(Uri::parse)
            val intent = if (uri != null && uri.scheme == "content") {
                Intent(Intent.ACTION_SEND).apply {
                    type = entry.mimeType.ifBlank { "*/*" }
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, entry.url)
                }
            }
            return try {
                val chooser = Intent.createChooser(intent, "Share ${entry.name}").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
