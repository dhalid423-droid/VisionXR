package com.visionxr.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession

/**
 * Website-permission prompts for GeckoView. Nothing sensitive is ever
 * silently granted:
 *  - Android runtime permissions use a FIFO queue so concurrent requests
 *    never overwrite or strand an earlier callback.
 *  - Camera/mic (media) and content permissions (geolocation,
 *    notifications, persistent storage) always show an explicit per-origin
 *    dialog; dismissing denies.
 *  - Provides site-permission inspection and reset via GeckoView 145's
 *    StorageController API.
 */
class BrowserPermissionManager(private val activity: Activity) {

    private data class PendingOsRequest(
        val missing: Array<String>,
        val callback: GeckoSession.PermissionDelegate.Callback,
    )

    private val pendingQueue = ArrayDeque<PendingOsRequest>()
    private var activeRequest: PendingOsRequest? = null

    fun onAndroidPermissionsRequest(
        permissions: Array<String>,
        callback: GeckoSession.PermissionDelegate.Callback,
    ) {
        val missing = permissions.filter { perm ->
            activity.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            callback.grant()
            return
        }
        pendingQueue.addLast(PendingOsRequest(missing.toTypedArray(), callback))
        dispatchNext()
    }

    private fun dispatchNext() {
        if (activeRequest != null) return
        val next = pendingQueue.removeFirstOrNull() ?: return
        if (!usable()) {
            next.callback.reject()
            dispatchNext()
            return
        }
        activeRequest = next
        @Suppress("DEPRECATION")
        activity.requestPermissions(next.missing, REQUEST_CODE)
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQUEST_CODE) return
        val current = activeRequest ?: return
        activeRequest = null
        val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (allGranted) current.callback.grant() else current.callback.reject()
        dispatchNext()
    }

    fun onMediaPermissionRequest(
        uri: String,
        video: Array<GeckoSession.PermissionDelegate.MediaSource>?,
        audio: Array<GeckoSession.PermissionDelegate.MediaSource>?,
        callback: GeckoSession.PermissionDelegate.MediaCallback,
    ) {
        if (!usable()) {
            callback.reject()
            return
        }
        val kinds = mutableListOf<String>()
        if (!video.isNullOrEmpty()) kinds.add("camera")
        if (!audio.isNullOrEmpty()) kinds.add("microphone")
        AlertDialog.Builder(activity)
            .setTitle("Allow ${kinds.joinToString(" + ")}?")
            .setMessage("$uri is requesting access to your ${kinds.joinToString(" and ")}.")
            .setPositiveButton("Allow") { _, _ ->
                callback.grant(video?.firstOrNull(), audio?.firstOrNull())
            }
            .setNegativeButton("Deny") { _, _ -> callback.reject() }
            .setOnCancelListener { callback.reject() }
            .show()
    }

    fun onContentPermissionRequest(
        perm: GeckoSession.PermissionDelegate.ContentPermission,
    ): GeckoResult<Int> {
        val type = perm.permission
        if (type == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ||
            type == GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS
        ) {
            return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
        }
        val label = permissionLabel(type)
        if (label == null || !usable()) {
            return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
        }
        val result = GeckoResult<Int>()
        AlertDialog.Builder(activity)
            .setTitle("Allow $label?")
            .setMessage("${perm.uri} is requesting $label access.")
            .setPositiveButton("Allow") { _, _ ->
                result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
            }
            .setNegativeButton("Deny") { _, _ ->
                result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
            }
            .setOnCancelListener {
                result.complete(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
            }
            .show()
        return result
    }

    fun listStoredPermissions(
        runtime: GeckoRuntime,
        onResult: (List<GeckoSession.PermissionDelegate.ContentPermission>) -> Unit,
    ) {
        runtime.storageController.getAllPermissions().accept(
            { perms -> onResult(perms ?: emptyList()) },
            { _ -> onResult(emptyList()) },
        )
    }

    fun setStoredPermission(
        runtime: GeckoRuntime,
        perm: GeckoSession.PermissionDelegate.ContentPermission,
        value: Int,
    ) {
        runtime.storageController.setPermission(perm, value)
    }

    fun cancelPending() {
        activeRequest?.callback?.reject()
        activeRequest = null
        while (pendingQueue.isNotEmpty()) {
            pendingQueue.removeFirst().callback.reject()
        }
    }

    private fun usable(): Boolean =
        !activity.isFinishing && (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !activity.isDestroyed)

    companion object {
        const val REQUEST_CODE = 0xB20

        fun permissionLabel(type: Int): String? = when (type) {
            GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "location"
            GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "notifications"
            GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> "persistent storage"
            else -> null
        }

        fun valueLabel(value: Int): String = when (value) {
            GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW -> "Allowed"
            GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY -> "Blocked"
            else -> "Ask"
        }
    }
}
