package com.visionxr.gesture

import kotlin.math.hypot

/**
 * Hand-gesture maths — Kotlin port of the original app's handle()
 * (VisionXR/index.html). Threshold-identical with the C++ (native/cv-cpp),
 * Rust (services/host-rust) and TypeScript (web-ui/src/gestures.ts) versions:
 *   finger extended : dist(wrist, tip) > dist(wrist, pip) * 1.12
 *   pinch           : pinchRatio < 0.33 (starts), > 0.50 (ends)
 *   pointing        : index extended, middle/ring folded, pinchRatio > 0.42
 *   open palm       : pinchRatio > 0.60 and all four fingers extended
 *   fist            : every tip closer to the wrist than its pip joint
 *
 * Pure JVM code (no Android imports) so it can be unit-tested with kotlinc.
 */
data class Landmark(val x: Float, val y: Float, val z: Float = 0f)

enum class Gesture { NONE, PINCH, POINTING, OPEN_PALM, FIST }

object GestureMath {
    const val PINCH_START = 0.33
    const val PINCH_END = 0.50
    const val TWO_HAND_PINCH = 0.36
    const val EXTEND_FACTOR = 1.12

    private val FINGERS = listOf(8 to 6, 12 to 10, 16 to 14, 20 to 18)

    fun dist(a: Landmark, b: Landmark): Double = hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())

    /** dist(thumb tip, index tip) / dist(wrist, middle-finger MCP). */
    fun pinchRatio(hand: List<Landmark>): Double {
        require(hand.size >= 21) { "need 21 landmarks, got ${hand.size}" }
        val size = dist(hand[0], hand[9])
        return if (size <= 1e-9) 0.0 else dist(hand[4], hand[8]) / size
    }

    fun fingerExtended(hand: List<Landmark>, tip: Int, pip: Int): Boolean =
        dist(hand[0], hand[tip]) > dist(hand[0], hand[pip]) * EXTEND_FACTOR

    fun isFist(hand: List<Landmark>): Boolean =
        FINGERS.all { (tip, pip) -> dist(hand[0], hand[tip]) < dist(hand[0], hand[pip]) }

    fun isOpenPalm(hand: List<Landmark>): Boolean =
        pinchRatio(hand) > 0.60 && FINGERS.all { (tip, pip) -> fingerExtended(hand, tip, pip) }

    fun isPointing(hand: List<Landmark>): Boolean =
        fingerExtended(hand, 8, 6) && !fingerExtended(hand, 12, 10) &&
            !fingerExtended(hand, 16, 14) && pinchRatio(hand) > 0.42

    /** Single-label classification. Precedence: fist > open palm > pointing > pinch. */
    fun classify(hand: List<Landmark>): Gesture = when {
        isFist(hand) -> Gesture.FIST
        isOpenPalm(hand) -> Gesture.OPEN_PALM
        isPointing(hand) -> Gesture.POINTING
        pinchRatio(hand) < PINCH_START -> Gesture.PINCH
        else -> Gesture.NONE
    }

    fun toFlatArray(hand: List<Landmark>): FloatArray {
        val out = FloatArray(hand.size * 3)
        hand.forEachIndexed { i, p ->
            out[i * 3] = p.x
            out[i * 3 + 1] = p.y
            out[i * 3 + 2] = p.z
        }
        return out
    }

    fun fromFlatArray(flat: FloatArray): List<Landmark> {
        require(flat.size >= 63) { "need 63 floats (21 x,y,z), got ${flat.size}" }
        return (0 until 21).map { i -> Landmark(flat[i * 3], flat[i * 3 + 1], flat[i * 3 + 2]) }
    }
}

/** Pinch state with hysteresis: starts below 0.33, ends above 0.50. */
class PinchDetector {
    var isPinching: Boolean = false
        private set

    /** Returns "start", "end", or null. */
    fun update(ratio: Double): String? {
        if (!isPinching && ratio < GestureMath.PINCH_START) {
            isPinching = true
            return "start"
        }
        if (isPinching && ratio > GestureMath.PINCH_END) {
            isPinching = false
            return "end"
        }
        return null
    }

    fun reset() {
        isPinching = false
    }
}
