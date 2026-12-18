package com.visionxr.hand

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.FilesetResolver
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.visionxr.gesture.Landmark

/**
 * MediaPipe HandLandmarker (Tasks Vision Android 0.10.x) — the Android
 * counterpart of the web app's CDN `@mediapipe/tasks-vision` load.
 *
 * Setup:
 *  - Maven: com.google.mediapipe:tasks-vision (see app/build.gradle.kts)
 *  - Asset: place `hand_landmarker.task` in app/src/main/assets/
 *    (same model file the web build downloads from
 *    https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task)
 *
 * Android-framework/MediaPipe code: NOT compiled on the dev machine used
 * for the pure-logic tests (no Android SDK platform / MediaPipe AAR in
 * cache). Build it in Android Studio; if the Tasks Vision API surface has
 * moved since 0.10.x, the fix is localised to this file.
 */
data class DetectedHand(
    val landmarks: List<Landmark>,
    /** MediaPipe handedness category, e.g. "Left" / "Right" (mirrored-label caveat as in the web app). */
    val handedness: String,
)

class MediaPipeHandTracker(context: Context) {
    private val landmarker: HandLandmarker

    init {
        val fileset = FilesetResolver.forVisionTasks(context, FilesetResolver.VisionFileset.VISION)
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(
                BaseOptions.builder()
                    .setModelAssetPath(MODEL_ASSET)
                    .build(),
            )
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(2)
            .setMinHandDetectionConfidence(0.5)
            .setMinTrackingConfidence(0.5)
            .build()
        landmarker = HandLandmarker.createFromOptions(fileset, options)
    }

    /**
     * Detect hands in one VIDEO frame. [timestampMs] must increase
     * monotonically across calls (MediaPipe VIDEO mode constraint).
     */
    fun detect(bitmap: Bitmap, timestampMs: Long): List<DetectedHand> {
        val image = BitmapImageBuilder(bitmap).build()
        val result = landmarker.detectForVideo(image, timestampMs)
        val handednesses = result.handednesses()
        return result.landmarks().mapIndexed { i, points ->
            DetectedHand(
                landmarks = points.map { Landmark(it.x(), it.y(), it.z()) },
                handedness = handednesses.getOrNull(i)?.firstOrNull()?.categoryName() ?: "?",
            )
        }
    }

    fun close() = landmarker.close()

    companion object {
        const val MODEL_ASSET = "hand_landmarker.task"
    }
}
