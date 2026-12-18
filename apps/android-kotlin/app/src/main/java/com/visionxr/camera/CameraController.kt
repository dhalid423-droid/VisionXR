package com.visionxr.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Camera2 back-camera passthrough + analysis frames.
 *
 * - Preview goes straight to the TextureView surface (zero-copy viewfinder).
 * - Analysis ImageReader (YUV_420_888) delivers frames to [onFrame];
 *   the callback owns the Image and must close it.
 *
 * Camera permission must already be granted by the activity.
 * Android-framework code: compile-checked only in Android Studio
 * (no SDK platform on the dev machine used for the pure-logic tests).
 */
class CameraController(
    private val context: Context,
    private val onFrame: (Image) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private val openLock = Semaphore(1)

    /**
     * Degrees the analysis frame must be rotated to appear upright on screen:
     * the sensor is mounted landscape on most phones while this activity is
     * portrait, so without this the hand model sees a sideways image and
     * tracking is poor or wrong. 0 until a camera has been opened.
     */
    @Volatile
    var frameRotationDegrees: Int = 0
        private set

    fun start(preview: TextureView) {
        stop()

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return

        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // Smallest YUV size: the hand model runs far faster on a small frame
        // and normalized landmarks do not care about resolution. When a device
        // has no YUV analysis output at all, fall back to preview-only instead
        // of refusing to open the camera.
        val analysisSize = map?.getOutputSizes(ImageFormat.YUV_420_888)?.minByOrNull { it.width * it.height }

        frameRotationDegrees = frameRotation(characteristics)

        // Only now that every early return is behind us does the thread
        // start, so a bail-out above can never leak a running HandlerThread.
        thread = HandlerThread("visionxr-camera").apply { start() }
        handler = Handler(thread!!.looper)

        if (analysisSize != null) {
            reader = ImageReader.newInstance(analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 2)
            reader?.setOnImageAvailableListener({ r ->
                val image = try {
                    r.acquireLatestImage()
                } catch (t: Throwable) {
                    null
                } ?: return@setOnImageAvailableListener
                // The callback contract: whoever handles the frame owns the
                // Image and closes it. Guard here as well so a throwing
                // handler can never leak the buffer and stall the pipeline.
                var closed = false
                try {
                    onFrame(image)
                    closed = true // handler closed it in its finally
                } catch (t: Throwable) {
                    // fall through
                } finally {
                    if (!closed) {
                        try {
                            image.close()
                        } catch (t: Throwable) {
                            // already closed by the handler before it threw
                        }
                    }
                }
            }, handler)
        }

        val textureViewSurface: Surface? = preview.surface?.let { Surface(it) }
        val surfaceTexture: SurfaceTexture? = preview.surfaceTexture
        if (surfaceTexture == null || textureViewSurface == null) {
            // Nothing to preview on: release what we already opened instead
            // of leaking the ImageReader and its thread until a later stop().
            textureViewSurface?.release()
            reader?.close()
            reader = null
            thread?.quitSafely()
            thread = null
            handler = null
            return
        }
        previewSurface = textureViewSurface
        try {
            if (!openLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                stop()
                return
            }
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    openLock.release()
                    val ps = previewSurface
                    if (ps == null) {
                        // stop() won the race while the camera was opening.
                        cam.close()
                        return
                    }
                    device = cam
                    startSession(cam, ps, surfaceTexture)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    openLock.release()
                    cam.close()
                    device = null
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    openLock.release()
                    cam.close()
                    device = null
                }
            }, handler)
        } catch (e: Exception) {
            openLock.release()
            stop()
        }
    }

    private fun startSession(cam: CameraDevice, previewSurf: Surface, surfaceTexture: SurfaceTexture) {
        surfaceTexture.setDefaultBufferSize(previewSurfaceWidth(), previewSurfaceHeight())
        val analysisSurface = reader?.surface
        val targets = listOfNotNull(previewSurf, analysisSurface)
        @Suppress("DEPRECATION")
        cam.createCaptureSession(
            targets,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurf)
                            if (analysisSurface != null) addTarget(analysisSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        s.setRepeatingRequest(req.build(), null, handler)
                    } catch (e: Exception) {
                        // Surface gone (activity stopped) - next start() re-creates.
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    session = null
                }
            },
            handler,
        )
    }

    /**
     * Rotation that makes the analysis frame upright, formula from the
     * Camera2 docs (sensor orientation vs the current display rotation,
     * mirrored for front cameras):
     *   back:  (sensor - display + 360) % 360
     *   front: (sensor + display) % 360, then 360 - that
     */
    private fun frameRotation(characteristics: CameraCharacteristics): Int {
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val display = try {
            when ((context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (t: Throwable) {
            0
        }
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (360 - (sensor + display) % 360) % 360
        } else {
            (sensor - display + 360) % 360
        }
    }

    // Preview buffer size is set by the TextureView itself; these are only
    // fallbacks so setDefaultBufferSize never receives 0.
    private fun previewSurfaceWidth(): Int = 1280
    private fun previewSurfaceHeight(): Int = 720

    fun stop() {
        try {
            session?.close()
        } catch (e: Exception) {
            // already closed
        }
        session = null
        try {
            device?.close()
        } catch (e: Exception) {
            // already closed
        }
        device = null
        reader?.close()
        reader = null
        previewSurface?.release()
        previewSurface = null
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
