package com.visionxr.pose

import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.TrackingState

/**
 * ARCore pose source (optional enhancement over SensorManager orientation).
 *
 * Honest capability boundary:
 *  - Screen-space UI: flat HUD chrome (dock, control center, notifications).
 *  - Gyroscope orientation (3DoF): SensorPoseProvider / DeviceOrientation
 *    used everywhere as the reliable baseline.
 *  - True ARCore 6DoF tracking / plane detection / world anchors: availability
 *    check, session configuration, pause/resume/close lifecycle, and
 *    pose-quaternion conversion live here. A GLSurfaceView render thread
 *    calling session.setCameraTextureName() + session.update() is required
 *    to drive live 6DoF frames and world anchors on ARCore-capable hardware
 *    and is NOT claimed active until that surface loop runs on-device.
 */
class ArPoseProvider(private val context: Context) {

    sealed interface Availability {
        object Available : Availability
        data class Unavailable(val reason: String) : Availability
    }

    sealed interface PoseStatus {
        object Idle : PoseStatus
        object Searching : PoseStatus
        data class Tracking(val position: FloatArray, val rotationXyzw: Quat) : PoseStatus
        data class Error(val reason: String) : PoseStatus
    }

    fun checkAvailability(): Availability = try {
        when (ArCoreApk.getInstance().checkAvailability(context)) {
            ArCoreApk.Availability.SUPPORTED_INSTALLED -> Availability.Available
            ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD ->
                Availability.Unavailable("ARCore APK too old — update Google Play Services for AR")
            ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED ->
                Availability.Unavailable("ARCore not installed")
            else -> Availability.Unavailable("ARCore unsupported on this device")
        }
    } catch (t: Throwable) {
        Availability.Unavailable("ARCore check failed: ${t.message}")
    }

    private var session: Session? = null
    @Volatile
    var status: PoseStatus = PoseStatus.Idle
        private set

    fun isSessionActive(): Boolean = session != null

    /** Create + configure an ARCore session. Returns false when unusable. */
    fun createSession(enablePlanes: Boolean = false): Boolean {
        if (checkAvailability() !is Availability.Available) return false
        return try {
            val s = Session(context)
            val config = Config(s).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                planeFindingMode = if (enablePlanes) {
                    Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                } else {
                    Config.PlaneFindingMode.DISABLED
                }
                lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                focusMode = Config.FocusMode.AUTO
            }
            s.configure(config)
            session = s
            status = PoseStatus.Searching
            true
        } catch (t: Throwable) {
            session = null
            status = PoseStatus.Error(t.message ?: "ARCore session error")
            false
        }
    }

    /** Call from the GL surface thread once camera texture is bound. */
    fun updateFrame(): PoseStatus {
        val s = session ?: return PoseStatus.Idle
        return try {
            val frame = s.update()
            val cam = frame.camera
            if (cam.trackingState == TrackingState.TRACKING) {
                val pose = cam.displayOrientedPose
                val rot = pose.rotationQuaternion
                val xyzw = Quat(rot[0], rot[1], rot[2], rot[3]).normalized()
                PoseStatus.Tracking(pose.translation, xyzw).also { status = it }
            } else {
                PoseStatus.Searching.also { status = it }
            }
        } catch (t: Throwable) {
            PoseStatus.Error(t.message ?: "ARCore frame error").also { status = it }
        }
    }

    fun resume() {
        try {
            session?.resume()
        } catch (t: Throwable) {
            status = PoseStatus.Error(t.message ?: "ARCore resume error")
        }
    }

    fun pause() {
        try {
            session?.pause()
        } catch (_: Throwable) {
            // session already paused or closed
        }
    }

    fun close() {
        try {
            session?.close()
        } catch (_: Throwable) {
            // already closed
        }
        session = null
        status = PoseStatus.Idle
    }

    companion object {
        /**
         * ARCore Pose rotation helper for [w, x, y, z] inputs; VisionXR's
         * PoseMath uses xyzw order. Pure function — testable.
         */
        fun poseQuaternionToXyzw(wxyz: FloatArray): Quat {
            require(wxyz.size >= 4) { "need wxyz[4]" }
            return Quat(wxyz[1], wxyz[2], wxyz[3], wxyz[0]).normalized()
        }
    }
}
