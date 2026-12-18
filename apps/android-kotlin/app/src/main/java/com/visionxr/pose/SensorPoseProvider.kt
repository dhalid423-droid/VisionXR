package com.visionxr.pose

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import android.view.WindowManager
import kotlin.math.PI

/**
 * Device-orientation pose from SensorManager's rotation vector, smoothed
 * with the same slerp (t=0.4) as the web app's updCam().
 *
 * The rotation-vector sensor delivers a quaternion directly
 * (values[0..2] = axis*sin(theta/2), values[3] = cos(theta/2) = w), which
 * is the Android-native equivalent of the web DeviceOrientation
 * alpha/beta/gamma path in PoseMath.quaternionFromOrientation(). The
 * screen-rotation correction (rotate about Z by -screenAngle) is applied
 * the same way in both.
 */
class SensorPoseProvider(
    context: Context,
    private val onPose: (Quat) -> Unit,
) : SensorEventListener {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var current: Quat = Quat.IDENTITY
    private var hasPose = false

    fun start() {
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        val v = event.values
        if (v.size < 4) return
        var q = Quat(v[0], v[1], v[2], v[3]).normalized() // sensor order: xyzw already

        val screenDeg = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90f
            Surface.ROTATION_180 -> 180f
            Surface.ROTATION_270 -> 270f
            else -> 0f
        }
        if (screenDeg != 0f) {
            val correction = Quat.fromAxisAngle(0f, 0f, 1f, -screenDeg * (PI / 180f).toFloat())
            q = (q * correction).normalized()
        }

        current = if (!hasPose) {
            hasPose = true
            q
        } else {
            PoseMath.smooth(current, q)
        }
        onPose(current)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // No-op: pose quality is surfaced via the (optional) ARCore path.
    }

    fun currentPose(): Quat? = if (hasPose) current else null
}
