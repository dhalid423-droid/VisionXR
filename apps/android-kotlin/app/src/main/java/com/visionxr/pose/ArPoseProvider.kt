package com.visionxr.pose

import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session

/**
 * ARCore pose source (optional enhancement over SensorManager).
 *
 * Status: availability check + session lifecycle are real; the per-frame
 * camera-pose read needs a GL surface thread driving the session
 * (session.setCameraTextureName + update() inside a GLSurfaceView
 * renderer), which is device work that cannot be compiled or exercised
 * without the Android SDK + an ARCore-capable phone. The pure conversion
 * below is what that loop will feed — [poseQuaternionToXyzw] mirrors the
 * original app's pose maths and IS covered by the pure tests' sister
 * checks in PoseMath (same quaternion conventions).
 *
 * MainActivity therefore uses SensorManager orientation as the primary
 * pose source (works on every device) and this provider only reports
 * whether ARCore could take over on this phone.
 */
class ArPoseProvider(private val context: Context) {

    sealed interface Availability {
        object Available : Availability
        data class Unavailable(val reason: String) : Availability
    }

    fun checkAvailability(): Availability = try {
        when (ArCoreApk.getInstance().checkAvailability(context)) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> Availability.Available
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD ->
                Availability.Unavailable("ARCore APK too old — prompt an update")
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED ->
                Availability.Unavailable("ARCore not installed — prompt install")
            else -> Availability.Unavailable("ARCore unsupported on this device")
        }
    } catch (t: Throwable) {
        Availability.Unavailable("ARCore check failed: ${t.message}")
    }

    private var session: Session? = null

    /** Create + configure a session. Returns false when ARCore is unusable. */
    fun createSession(): Boolean {
        if (checkAvailability() !is Availability.Available) return false
        return try {
            val s = Session(context)
            val config = Config(s).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                // Keep the feature surface minimal: camera pose only.
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                lightEstimationMode = Config.LightEstimationMode.DISABLED
            }
            s.configure(config)
            session = s
            true
        } catch (t: Throwable) {
            session = null
            false
        }
    }

    fun close() {
        try {
            session?.close()
        } catch (t: Throwable) {
            // already closed
        }
        session = null
    }

    companion object {
        /**
         * ARCore Pose rotation quaternion is [w, x, y, z]; the rest of the
         * app (and PoseMath) uses xyzw order. Pure function — testable.
         */
        fun poseQuaternionToXyzw(wxyz: FloatArray): Quat {
            require(wxyz.size >= 4) { "need wxyz[4]" }
            return Quat(wxyz[1], wxyz[2], wxyz[3], wxyz[0]).normalized()
        }
    }
}
