package com.visionxr.cv

import com.visionxr.gesture.Gesture
import com.visionxr.gesture.GestureMath

/**
 * JNI bridge to the C++ CV core (native/cv-cpp/src/jni_bridge.cpp).
 * Library name "visionxr_cv" must match the CMake target in app/src/main/cpp.
 *
 * Every native call goes through a safe wrapper: if the native library is
 * not present for this ABI (e.g. emulator without the .so), the pure-Kotlin
 * GestureMath fallback is used so the app still works.
 */
object CvNative {
    private var loaded = false

    init {
        loaded = try {
            System.loadLibrary("visionxr_cv")
            true
        } catch (e: UnsatisfiedLinkError) {
            false
        }
    }

    val isAvailable: Boolean get() = loaded

    @JvmStatic
    external fun nativePinchRatio(landmarks: FloatArray): Float

    @JvmStatic
    external fun nativeClassify(landmarks: FloatArray): Int

    @JvmStatic
    external fun nativeGrayscale(rgb: ByteArray, width: Int, height: Int): ByteArray

    fun pinchRatioOrFallback(flat: FloatArray): Double = if (loaded) {
        nativePinchRatio(flat).toDouble()
    } else {
        GestureMath.pinchRatio(GestureMath.fromFlatArray(flat))
    }

    /** C++ Gesture enum order: 0 none, 1 pinch, 2 pointing, 3 open_palm, 4 fist. */
    fun classifyOrFallback(flat: FloatArray): Gesture {
        if (!loaded) return GestureMath.classify(GestureMath.fromFlatArray(flat))
        return when (nativeClassify(flat)) {
            1 -> Gesture.PINCH
            2 -> Gesture.POINTING
            3 -> Gesture.OPEN_PALM
            4 -> Gesture.FIST
            else -> Gesture.NONE
        }
    }
}
