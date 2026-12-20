package com.visionxr.browser.gecko

import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController

/**
 * Session/profile factory and storage-clearing helper.
 *
 * Verified directly against GeckoView 145.0.20251124145406 sources:
 *  - Tracking protection enabled per session.
 *  - Private-mode sessions use Gecko's built-in isolated private browsing.
 *  - Desktop mode switches both userAgentMode and viewportMode.
 *  - Background sessions suspend media when inactive to save battery/RAM.
 *  - StorageController.ClearFlags (COOKIES, DOM_STORAGES, ALL_CACHES,
 *    PERMISSIONS, AUTH_SESSIONS, SITE_DATA, ALL) are present and wired.
 */
class BrowserProfileManager {

    fun sessionSettings(privateMode: Boolean, desktopMode: Boolean): GeckoSessionSettings =
        GeckoSessionSettings.Builder()
            .usePrivateMode(privateMode)
            .useTrackingProtection(true)
            .suspendMediaWhenInactive(true)
            .userAgentMode(
                if (desktopMode) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE,
            )
            .viewportMode(
                if (desktopMode) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE,
            )
            .build()

    /**
     * Clear runtime site data using GeckoView 145's real StorageController API.
     * Note: callers should close or discard open sessions before clearing ALL
     * so live tabs do not immediately re-persist cookies/storage.
     */
    fun clearBrowsingData(
        runtime: GeckoRuntime,
        flags: Long = StorageController.ClearFlags.SITE_DATA,
        onDone: ((ok: Boolean, error: String?) -> Unit)? = null,
    ) {
        runtime.storageController.clearData(flags).accept(
            { onDone?.invoke(true, null) },
            { err -> onDone?.invoke(false, err?.message ?: "Failed to clear site data") },
        )
    }

    companion object {
        const val CLEAR_COOKIES_AND_STORAGE =
            StorageController.ClearFlags.COOKIES or
                StorageController.ClearFlags.DOM_STORAGES or
                StorageController.ClearFlags.AUTH_SESSIONS
        const val CLEAR_CACHE = StorageController.ClearFlags.ALL_CACHES
        const val CLEAR_PERMISSIONS = StorageController.ClearFlags.PERMISSIONS
        const val CLEAR_ALL = StorageController.ClearFlags.ALL
    }
}
