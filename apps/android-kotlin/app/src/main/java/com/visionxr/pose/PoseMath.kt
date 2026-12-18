package com.visionxr.pose

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Device-orientation -> camera quaternion math, ported from the original
 * web app's updCam():
 *   Euler YXZ (alpha, beta, -gamma), then multiply by q1 (X-axis -90 deg),
 *   then by a Z-axis rotation of -screenAngle.
 * Original used THREE.Quaternion; this is the same algebra in pure Kotlin
 * (no Android imports) so it is unit-testable on the desktop.
 */
data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    operator fun times(o: Quat): Quat = Quat(
        x = w * o.x + x * o.w + y * o.z - z * o.y,
        y = w * o.y - x * o.z + y * o.w + z * o.x,
        z = w * o.z + x * o.y - y * o.x + z * o.w,
        w = w * o.w - x * o.x - y * o.y - z * o.z,
    )

    fun normalized(): Quat {
        val l = sqrt(x * x + y * y + z * z + w * w)
        return if (l <= 1e-12f) Quat(0f, 0f, 0f, 1f) else Quat(x / l, y / l, z / l, w / l)
    }

    fun dot(o: Quat): Float = x * o.x + y * o.y + z * o.z + w * o.w

    /** Spherical interpolation, same contract as THREE.Quaternion.slerp. */
    fun slerpTo(target: Quat, t: Float): Quat {
        var dot = dot(target)
        var b = target
        if (dot < 0f) {
            dot = -dot
            b = Quat(-b.x, -b.y, -b.z, -b.w)
        }
        if (dot > 0.9995f) {
            return Quat(
                x + t * (b.x - x),
                y + t * (b.y - y),
                z + t * (b.z - z),
                w + t * (b.w - w),
            ).normalized()
        }
        val theta = acos(dot.coerceIn(-1f, 1f))
        val sinTheta = sin(theta)
        val a = sin((1f - t) * theta) / sinTheta
        val c = sin(t * theta) / sinTheta
        return Quat(
            a * x + c * b.x,
            a * y + c * b.y,
            a * z + c * b.z,
            a * w + c * b.w,
        ).normalized()
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)
        // Original q1 = Quaternion(-sqrt(1/2), 0, 0, sqrt(1/2))
        val Q1 = Quat(-0.70710678f, 0f, 0f, 0.70710678f)

        fun fromAxisAngle(ax: Float, ay: Float, az: Float, angleRad: Float): Quat {
            val s = sin(angleRad / 2f)
            return Quat(ax * s, ay * s, az * s, cos(angleRad / 2f)).normalized()
        }

        /** Euler order 'YXZ': q = qY(alpha) * qX(beta) * qZ(gamma). */
        fun fromEulerYXZ(alphaRad: Float, betaRad: Float, gammaRad: Float): Quat {
            val qy = fromAxisAngle(0f, 1f, 0f, alphaRad)
            val qx = fromAxisAngle(1f, 0f, 0f, betaRad)
            val qz = fromAxisAngle(0f, 0f, 1f, gammaRad)
            return (qy * qx * qz).normalized()
        }
    }
}

object PoseMath {
    const val SLERP_T = 0.4f
    const val ANGLE_EPSILON = 0.004

    /**
     * Full updCam() quaternion for one orientation sample.
     * Angles are degrees as delivered by SensorEvent / DeviceOrientationEvent.
     */
    fun quaternionFromOrientation(
        alphaDeg: Float,
        betaDeg: Float,
        gammaDeg: Float,
        screenRotationDeg: Float,
    ): Quat {
        val d = (PI / 180.0).toFloat()
        val e = Quat.fromEulerYXZ(alphaDeg * d, betaDeg * d, -gammaDeg * d)
        val qzScreen = Quat.fromAxisAngle(0f, 0f, 1f, -screenRotationDeg * d)
        return (e * Quat.Q1 * qzScreen).normalized()
    }

    /** Angular distance proxy: 1 - |dot| is ~0 for equal rotations. */
    fun angleDotDistance(a: Quat, b: Quat): Float = abs(a.dot(b))

    /** Original: yawOf(v) = atan2(-v.x, -v.z). */
    fun yawOf(x: Float, z: Float): Float = atan2(-x, -z)

    /** Original smoothing: slerp toward target with t=0.4 when moved enough. */
    fun smooth(current: Quat, target: Quat): Quat = current.slerpTo(target, SLERP_T)
}
