package com.visionxr.browser.gecko

import android.content.Context
import com.visionxr.browser.BrowserStore
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

/**
 * Owns the single GeckoRuntime for the whole VisionXR process.
 *
 * GeckoRuntime.create() throws when a runtime is already active in the
 * process and must be called on the UI thread with the application context.
 * Privacy and security defaults are configured up front using GeckoView 145's
 * verified ContentBlocking/GeckoRuntimeSettings APIs:
 *  - Safe Browsing on (malware/phishing/unwanted/harmful).
 *  - Enhanced Tracking Protection on (DEFAULT or STRICT via BrowserStore).
 *  - Cross-site cookie isolation (ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS).
 *  - Global Privacy Control enabled.
 *  - WebExtensions enabled (Mozilla-signed .xpi enforced by GeckoView).
 *  - Preferred color scheme synced with VisionXR appearance mode.
 */
object GeckoRuntimeManager {

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Synchronized
    fun get(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val appCtx = context.applicationContext
        val store = BrowserStore(appCtx)
        val strict = store.trackingProtectionStrict
        val cb = ContentBlocking.Settings.Builder()
            .antiTracking(
                if (strict) ContentBlocking.AntiTracking.STRICT
                else ContentBlocking.AntiTracking.DEFAULT,
            )
            .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            .enhancedTrackingProtectionLevel(
                if (strict) ContentBlocking.EtpLevel.STRICT
                else ContentBlocking.EtpLevel.DEFAULT,
            )
            .build()
        val colorScheme = when (store.appearanceMode) {
            "dark" -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            "light" -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            else -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        }
        val settings = GeckoRuntimeSettings.Builder()
            .contentBlocking(cb)
            .globalPrivacyControlEnabled(true)
            .automaticFontSizeAdjustment(true)
            .extensionsWebAPIEnabled(true)
            .preferredColorScheme(colorScheme)
            .aboutConfigEnabled(false)
            .build()
        val rt = GeckoRuntime.create(appCtx, settings)
        runtime = rt
        return rt
    }

    fun applyAppearance(mode: String) {
        val rt = runtime ?: return
        val scheme = when (mode) {
            "dark" -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            "light" -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            else -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        }
        rt.settings.setPreferredColorScheme(scheme)
    }

    fun applyTrackingStrict(strict: Boolean) {
        val rt = runtime ?: return
        rt.settings.contentBlocking.setAntiTracking(
            if (strict) ContentBlocking.AntiTracking.STRICT
            else ContentBlocking.AntiTracking.DEFAULT,
        )
        rt.settings.contentBlocking.setEnhancedTrackingProtectionLevel(
            if (strict) ContentBlocking.EtpLevel.STRICT
            else ContentBlocking.EtpLevel.DEFAULT,
        )
    }

    fun peek(): GeckoRuntime? = runtime
}
