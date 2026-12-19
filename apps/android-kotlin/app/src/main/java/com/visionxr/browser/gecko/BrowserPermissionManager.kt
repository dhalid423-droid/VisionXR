package com.visionxr.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession

/**
 * Website-permission prompts for GeckoView. Nothing sensitive is ever
 * auto-granted:
 *  - Android runtime permissions go through the system dialog
 *    (onAndroidPermissionsRequest) and the callback only grants when
 *    every requested permission is actually held.
 *  - Camera/mic (media) and content permissions (geolocation,
 *    notifications, persistent storage) show an explicit per-origin
 *    dialog; dismissing it denies. Inaudible-autoplay and DRM media-key
 *    system access are allowed without a prompt (they grant no device
 *    access); everything else unknown is denied.
 */
class BrowserPermissionManager(private val activity: Activity) {

    private var pendingCallback: GeckoSession.PermissionDelegate.Callback? = null
    private var pendingGrantedAll: Boolean = false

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
        pendingCallback = callback
        pendingGrantedAll = false
        @Suppress("DEPRECATION")
        activity.requestPermissions(missing.toTypedArray(), REQUEST_CODE)
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQUEST_CODE) return
        val cb = pendingCallback ?: return
        pendingCallback = null
        val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        pendingGrantedAll = allGranted
        if (allGranted) cb.grant() else cb.reject()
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
            .setMessage("$uri wants to use your ${kinds.joinToString(" and ")}.")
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
        val label = when (type) {
            GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "location"
            GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "notifications"
            GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> "persistent storage"
            else -> null
        }
        if (label == null || !usable()) {
            return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
        }
        val result = GeckoResult<Int>()
        // perm.notifyShown() does not exist in the pinned 145 API.
        AlertDialog.Builder(activity)
            .setTitle("Allow $label?")
            .setMessage("${perm.uri} is asking for $label access.")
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

    private fun usable(): Boolean =
        !activity.isFinishing && (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !activity.isDestroyed)

    companion object {
        const val REQUEST_CODE = 0xB20
    }
}
