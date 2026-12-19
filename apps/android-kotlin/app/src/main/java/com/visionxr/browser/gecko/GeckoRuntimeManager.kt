package com.visionxr.browser.gecko

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime

/**
 * Owns the single GeckoRuntime for the whole VisionXR process.
 *
 * GeckoRuntime.create() throws when a runtime is already active in the
 * process, so creation is funnelled through this synchronized singleton
 * (created once with the application context, never with an Activity).
 * The runtime is intentionally never shut down by activities: sessions
 * come and go, the runtime lives with the process.
 */
object GeckoRuntimeManager {

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Synchronized
    fun get(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val rt = GeckoRuntime.create(context.applicationContext)
        // Note: rt.warmUp() only exists in newer GeckoView lines.
        runtime = rt
        return rt
    }

    fun peek(): GeckoRuntime? = runtime
}
