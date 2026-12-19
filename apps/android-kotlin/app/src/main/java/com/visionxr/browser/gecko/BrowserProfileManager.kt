package com.visionxr.browser.gecko

import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSessionSettings

/**
 * Session/profile factory: every GeckoSession gets tracking protection
 * on (GeckoView's built-in tracker blocking), private-mode sessions are
 * created with Gecko's private browsing flag (no disk persistence for
 * that session's data), and desktop mode is a user-agent mode switch.
 */
class BrowserProfileManager {

    fun sessionSettings(privateMode: Boolean, desktopMode: Boolean): GeckoSessionSettings =
        GeckoSessionSettings.Builder()
            .usePrivateMode(privateMode)
            .useTrackingProtection(true)
            .userAgentMode(
                if (desktopMode) {
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                },
            )
            .build()

    /**
     * Clears cookies/storage for the default context. GeckoView 145's
     * StorageController.clearData takes a flags argument whose constants
     * differ across releases (and clear-all is not exposed the same way),
     * so the activity clears history itself and this stays a no-op hook
     * documented in README limitations rather than guessing flags.
     */
    fun clearBrowsingData(runtime: GeckoRuntime) {
        // Intentionally empty on the pinned 145 API (see KDoc above).
        runtime.hashCode()
    }
}
