package com.visionxr

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.webkit.WebViewAssetLoader
import com.visionxr.browser.BrowserPureUtils
import com.visionxr.browser.BrowserStore
import com.visionxr.browser.gecko.BrowserPermissionManager
import com.visionxr.browser.gecko.GeckoBrowserActivity
import com.visionxr.browser.gecko.SpatialBrowserBridge
import com.visionxr.browser.gecko.SpatialBrowserHost
import com.visionxr.camera.CameraController
import com.visionxr.cv.CvNative
import com.visionxr.gesture.GestureMath
import com.visionxr.hand.MediaPipeHandTracker
import com.visionxr.host.HostClient
import com.visionxr.pose.ArPoseProvider
import com.visionxr.pose.SensorPoseProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * VisionXR V2 Android shell: Camera2 passthrough + MediaPipe hands +
 * C++ (JNI) / Kotlin gesture classification + Rust host reporting.
 *
 * Programmatic UI (no XML layout) to keep the module dependency-light:
 * framework views only, no AndroidX.
 *
 * Android-framework code — first compile happens in Android Studio with
 * an installed SDK platform (see README). The pure logic it calls
 * (GestureMath, PoseMath, HostClient parsing) is desktop-test-covered.
 */
class MainActivity : Activity() {

    private lateinit var textureView: TextureView
    private lateinit var statusView: TextView
    private var camera: CameraController? = null
    private var tracker: MediaPipeHandTracker? = null
    private var trackerError: String? = null
    private lateinit var poseProvider: SensorPoseProvider
    private lateinit var arProvider: ArPoseProvider
    private lateinit var browserBtn: Button
    private var poseStarted = false
    private val executor = Executors.newSingleThreadExecutor()
    private var lastFrameMs = 0L
    private var cameraStarted = false

    // Embedded spatial UI (assets/web) + GeckoView overlay host. When the
    // web assets are present this WebView IS the spatial interface and
    // the native Camera2/tracker stay off (the WebView's getUserMedia
    // owns the camera). See SpatialBrowserHost/Bridge KDoc.
    private var spatialWebView: WebView? = null
    private var spatialHost: SpatialBrowserHost? = null
    private var spatialEnabled = false
    @Volatile
    private var trustedMainUrl: String = ""
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    // Rust host on the laptop, same Wi-Fi. Start it with --host 0.0.0.0.
    // The address can be overridden at launch (see DEFAULT_HOST_URL).
    private lateinit var hostClient: HostClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hostClient = HostClient(intent?.getStringExtra("host") ?: DEFAULT_HOST_URL)

        textureView = TextureView(this)
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            textSize = 14f
            setPadding(24, 16, 24, 16)
            text = "VisionXR — starting…"
        }

        val root = FrameLayout(this).apply {
            addView(textureView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(statusView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            // Native GeckoView browser button (visible in native shell mode;
            // in embedded spatial mode the Liquid Glass dock launches it cleanly).
            browserBtn = Button(this@MainActivity).apply {
                text = "Browser"
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, GeckoBrowserActivity::class.java))
                }
            }
            addView(browserBtn, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END).apply { setMargins(0, 24, 24, 0) })
        }
        setContentView(root)
        setupSpatialWebView(root)

        if (spatialEnabled) {
            // Embedded spatial UI owns camera/motion/hands via the trusted
            // WebView; keep native Camera2, MediaPipe and SensorManager idle
            // so the camera is never stolen or double-allocated.
            browserBtn.visibility = View.GONE
            return
        }

        arProvider = ArPoseProvider(this)
        var lastPoseStatusMs = 0L
        poseProvider = SensorPoseProvider(this) { q ->
            val now = SystemClock.uptimeMillis()
            if (now - lastPoseStatusMs >= 250) {
                lastPoseStatusMs = now
                updateStatus("pose quat x=${"%.2f".format(q.x)} y=${"%.2f".format(q.y)} z=${"%.2f".format(q.z)} w=${"%.2f".format(q.w)}")
            }
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, w: Int, h: Int) {
                ensureCameraPermissionThenStart()
            }

            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
        }

        // Hand tracker is created eagerly only for native shell mode.
        try {
            tracker = MediaPipeHandTracker(this)
        } catch (t: Throwable) {
            trackerError = t.message ?: t.javaClass.simpleName
        }
    }

    override fun onResume() {
        super.onResume()
        if (spatialEnabled) {
            // Embedded TS spatial UI owns camera/sensors in the WebView.
            spatialHost?.onResume()
            spatialWebView?.onResume()
            return
        }
        if (::poseProvider.isInitialized) {
            poseProvider.start()
            poseStarted = true
        }
        // Camera was closed in onPause; reopen if the surface is still alive.
        if (textureView.isAvailable) ensureCameraPermissionThenStart()
    }

    override fun onPause() {
        if (spatialEnabled) {
            spatialWebView?.onPause()
            spatialHost?.onPause()
            super.onPause()
            return
        }
        if (poseStarted && ::poseProvider.isInitialized) {
            poseProvider.stop()
            poseStarted = false
        }
        camera?.stop()
        camera = null
        cameraStarted = false
        super.onPause()
    }

    override fun onDestroy() {
        pendingWebPermission?.deny()
        pendingWebPermission = null
        pendingGeoCallback?.invoke(pendingGeoOrigin, false, false)
        pendingGeoCallback = null
        spatialHost?.onDestroy()
        spatialHost = null
        spatialWebView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        spatialWebView = null
        SpatialBrowserBridge.webViewRef = null
        camera?.stop()
        camera = null
        tracker?.close()
        if (::arProvider.isInitialized) arProvider.close()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------ embedded spatial UI
    /**
     * Embeds the TS spatial UI (built web assets) in a trusted WebView
     * above the native camera texture, plus the GeckoView overlay
     * container above that. The bridge object is registered ONLY on
     * this WebView; GeckoView website content never receives it.
     * Without web assets (local dev build) the native shell runs alone.
     */
    private fun setupSpatialWebView(root: FrameLayout) {
        val hasAssets = try {
            assets.open("web/index.html").close()
            true
        } catch (t: Throwable) {
            false
        }
        if (!hasAssets) {
            updateStatus("VisionXR native shell — web assets not built (see README build steps).")
            return
        }
        spatialEnabled = true
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val wv = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(false)
                builtInZoomControls = false
            }
        }
        // CRITICAL: setDomain("visionxr.local") is required — without it
        // WebViewAssetLoader defaults to appassets.androidplatform.net and
        // https://visionxr.local/assets/web/index.html fails to load.
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("visionxr.local")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                trustedMainUrl = url.orEmpty()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                trustedMainUrl = url.orEmpty()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                trustedMainUrl = url.orEmpty()
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!BrowserPureUtils.isTrustedBridgeOrigin(request.origin?.toString())) {
                    request.deny()
                    return
                }
                val needed = mutableListOf<String>()
                for (res in request.resources) {
                    if (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE &&
                        checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                    ) {
                        needed.add(Manifest.permission.CAMERA)
                    }
                    if (res == PermissionRequest.RESOURCE_AUDIO_CAPTURE &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    ) {
                        needed.add(Manifest.permission.RECORD_AUDIO)
                    }
                }
                if (needed.isEmpty()) {
                    request.grant(request.resources)
                } else {
                    pendingWebPermission?.deny()
                    pendingWebPermission = request
                    requestPermissions(needed.toTypedArray(), REQUEST_WEB_MEDIA)
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?,
            ) {
                if (callback == null || !BrowserPureUtils.isTrustedBridgeOrigin(origin)) {
                    callback?.invoke(origin, false, false)
                    return
                }
                if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), REQUEST_WEB_GEO)
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                wv.visibility = View.GONE
                (wv.parent as? ViewGroup)?.addView(
                    view,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
            }

            override fun onHideCustomView() {
                val view = customView ?: return
                customView = null
                (view.parent as? ViewGroup)?.removeView(view)
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                wv.visibility = View.VISIBLE
            }
        }
        val bridge = SpatialBrowserBridge(
            activity = this,
            hostProvider = { getOrCreateSpatialHost(overlay) },
            isTrustedOrigin = { BrowserPureUtils.isTrustedBridgeOrigin(trustedMainUrl) },
        )
        wv.addJavascriptInterface(bridge, "VisionXRNative")
        SpatialBrowserBridge.webViewRef = wv
        spatialWebView = wv
        root.addView(wv, 1, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        root.addView(overlay, 2, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        statusView.visibility = View.GONE
        trustedMainUrl = "https://visionxr.local/assets/web/index.html"
        wv.loadUrl(trustedMainUrl)
    }

    private var spatialOverlay: FrameLayout? = null

    private fun getOrCreateSpatialHost(overlay: FrameLayout): SpatialBrowserHost? {
        spatialOverlay = overlay
        spatialHost?.let { return it }
        return try {
            val host = SpatialBrowserHost(
                activity = this,
                overlayContainer = overlay,
                store = BrowserStore(this),
                emit = { json -> SpatialBrowserBridge.emitToWebView(json) },
            )
            spatialHost = host
            host
        } catch (t: Throwable) {
            // Gecko unavailable: TS side sees bridge results fail and
            // shows an explicit retry/fallback message (no silent iframe
            // swap on Android).
            spatialHost = null
            null
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        spatialHost?.onFileResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = spatialWebView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ------------------------------------------------------------ permission
    private fun ensureCameraPermissionThenStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BrowserPermissionManager.REQUEST_CODE) {
            spatialHost?.permissionManager?.onRequestPermissionsResult(requestCode, grantResults)
            return
        }
        if (requestCode == REQUEST_WEB_MEDIA) {
            val req = pendingWebPermission
            pendingWebPermission = null
            if (req != null) {
                val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
                if (granted) req.grant(req.resources) else req.deny()
            }
            return
        }
        if (requestCode == REQUEST_WEB_GEO) {
            val cb = pendingGeoCallback
            val origin = pendingGeoOrigin
            pendingGeoCallback = null
            pendingGeoOrigin = null
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            cb?.invoke(origin, granted, false)
            return
        }
        if (requestCode == REQUEST_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
            else updateStatus("Camera permission denied — VisionXR needs the back camera.")
        }
    }

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        camera = CameraController(this) { image -> onAnalysisFrame(image) }
        camera?.start(textureView)
        val ar = arProvider.checkAvailability()
        updateStatus(
            buildString {
                append("Camera on. ")
                if (tracker == null) append("Hand model unavailable (${trackerError ?: "?"}). ")
                append(
                    when (ar) {
                        is ArPoseProvider.Availability.Available -> "ARCore available."
                        is ArPoseProvider.Availability.Unavailable -> "Sensor pose only (${ar.reason})."
                    },
                )
            },
        )
    }

    // ------------------------------------------------------------ frame loop
    private fun onAnalysisFrame(image: Image) {
        var bitmap: Bitmap? = null
        try {
            // Rotate the frame upright for the portrait activity: the sensor
            // is mounted landscape, and MediaPipe on a sideways image tracks
            // badly or not at all.
            bitmap = imageToBitmap(image, camera?.frameRotationDegrees ?: 0)
        } catch (t: Throwable) {
            // Conversion hiccup on one frame must not kill the pipeline.
        } finally {
            image.close()
        }
        val bmp = bitmap ?: return
        val tracker = this.tracker ?: run {
            bmp.recycle()
            return
        }
        // MediaPipe VIDEO mode needs strictly increasing timestamps.
        val now = SystemClock.uptimeMillis()
        val ts = if (now <= lastFrameMs) lastFrameMs + 1 else now
        lastFrameMs = ts

        // detect() consumes the bitmap synchronously; recycle exactly once
        // afterwards, whether it returned results or threw.
        val hands = try {
            tracker.detect(bmp, ts)
        } catch (t: Throwable) {
            emptyList()
        } finally {
            bmp.recycle()
        }
        if (hands.isEmpty()) {
            updateStatus("Show your hand to the back camera")
            return
        }

        val hand = hands.first()
        val flat = GestureMath.toFlatArray(hand.landmarks)
        val kotlinGesture = GestureMath.classify(hand.landmarks)
        val nativeGesture = CvNative.classifyOrFallback(flat)
        val nativeRatio = CvNative.pinchRatioOrFallback(flat)

        updateStatus(
            "Hands: ${hands.size} (${hand.handedness}) · gesture=$nativeGesture " +
                "(kotlin=$kotlinGesture) · pinch=${"%.3f".format(nativeRatio)} · " +
                "native=${CvNative.isAvailable}",
        )

        // Report to the Rust host off the camera thread.
        try {
            executor.execute {
                val reply = hostClient.postHand(flat)
                val remote = HostClient.extractGesture(reply)
                if (remote != null && remote != nativeGesture.name.lowercase()) {
                    updateStatus("Host disagrees: rust=$remote kotlin/native=$nativeGesture")
                }
            }
        } catch (t: java.util.concurrent.RejectedExecutionException) {
            // Activity is being destroyed; drop this frame's report.
        }
    }

    private fun updateStatus(text: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) statusView.text = text
        }
    }

    companion object {
        private const val REQUEST_CAMERA = 42
        private const val REQUEST_WEB_MEDIA = 43
        private const val REQUEST_WEB_GEO = 44
        // Default laptop host address. Override per device without a rebuild:
        //   adb shell am start -n com.visionxr/.MainActivity --es host http://192.168.1.23:18765
        // The Rust host must run with --host 0.0.0.0 to accept LAN connections.
        private const val DEFAULT_HOST_URL = "http://192.168.1.10:18765"
    }
}

// ------------------------------------------------------------ YUV -> Bitmap
/**
 * Minimal YUV_420_888 -> Bitmap via NV21 + YuvImage JPEG round-trip.
 *
 * NV21 interleaves V then U. YUV_420_888 does NOT guarantee the plane order
 * (plane[1] is U and plane[2] is V on most devices, but the spec only
 * guarantees pixelStride 1 for Y and 2 for one chroma plane, 1 for the
 * other) - so the chroma planes are identified by pixelStride, not by index.
 * Each plane is indexed with its OWN rowStride/pixelStride, and every read
 * is bounded by that plane's buffer limit (a rowStride-padded final row has
 * fewer valid bytes than rowStride implies - indexing past it throws).
 * [rotationDegrees] rotates the decoded bitmap upright (the camera sensor is
 * mounted landscape while this activity is portrait).
 */
private fun imageToBitmap(image: Image, rotationDegrees: Int = 0): Bitmap? {
    val width = image.width
    val height = image.height
    val nv21 = ByteArray(width * height * 3 / 2)
    val yPlane = image.planes[0]

    // --- Y plane: copy row by row, honouring rowStride padding.
    val yBuf = yPlane.buffer
    yBuf.position(0)
    val yLimit = yBuf.limit()
    var yOut = 0
    for (row in 0 until height) {
        val rowStart = row * yPlane.rowStride
        if (rowStart + width > yLimit) break
        yBuf.position(rowStart)
        yBuf.get(nv21, yOut, width)
        yOut += width
    }

    // --- Chroma: find the U and V planes by their pixel strides.
    val p1 = image.planes[1]
    val p2 = image.planes[2]
    val uPlane: Image.Plane
    val vPlane: Image.Plane
    if (p1.pixelStride == 2 && p2.pixelStride == 1) {
        uPlane = p1; vPlane = p2
    } else if (p2.pixelStride == 2 && p1.pixelStride == 1) {
        uPlane = p2; vPlane = p1
    } else {
        // Both stride 2 (fully interleaved NV12/NV21-style): plane[1] is U,
        // plane[2] is V by convention on Android devices.
        uPlane = p1; vPlane = p2
    }
    val uBuf = uPlane.buffer
    val vBuf = vPlane.buffer
    uBuf.position(0)
    vBuf.position(0)
    val uLimit = uBuf.limit()
    val vLimit = vBuf.limit()
    var uvOut = width * height
    for (row in 0 until height / 2) {
        val uRow = row * uPlane.rowStride
        val vRow = row * vPlane.rowStride
        for (col in 0 until width / 2) {
            if (uvOut + 1 >= nv21.size) break
            val uIdx = uRow + col * uPlane.pixelStride
            val vIdx = vRow + col * vPlane.pixelStride
            if (uIdx >= uLimit || vIdx >= vLimit) break
            nv21[uvOut++] = vBuf.get(vIdx) // V first (NV21)
            nv21[uvOut++] = uBuf.get(uIdx) // then U
        }
    }

    val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
    val baos = ByteArrayOutputStream()
    yuv.compressToJpeg(Rect(0, 0, width, height), 85, baos)
    val decoded = BitmapFactory.decodeByteArray(baos.toByteArray(), 0, baos.size()) ?: return null
    if (rotationDegrees == 0) return decoded
    val m = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
    val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
    if (rotated !== decoded) decoded.recycle()
    return rotated
}
