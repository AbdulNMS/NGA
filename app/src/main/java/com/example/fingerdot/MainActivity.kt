package com.example.fingerdot

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class DotView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val radiusPx = 7f * resources.displayMetrics.density

    @Volatile private var targetNx = 0.5f
    @Volatile private var targetNy = 0.5f
    private var cx = Float.NaN
    private var cy = Float.NaN
    private var lastFrameNs = 0L

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun setTarget(nx: Float, ny: Float) {
        targetNx = nx.coerceIn(0f, 1f)
        targetNy = ny.coerceIn(0f, 1f)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val minX = radiusPx
        val maxX = max(minX, w - radiusPx)
        val minY = radiusPx
        val maxY = max(minY, h - radiusPx)
        val tx = minX + targetNx * (maxX - minX)
        val ty = minY + targetNy * (maxY - minY)

        val now = SystemClock.elapsedRealtimeNanos()
        if (cx.isNaN() || cy.isNaN()) {
            cx = tx
            cy = ty
        } else {
            val dt = if (lastFrameNs == 0L) 0.016f else min((now - lastFrameNs) / 1e9f, 0.1f)
            val dx = tx - cx
            val dy = ty - cy
            val speed = (hypot(dx, dy) / (min(w, h) * 0.25f)).coerceIn(0f, 1f)
            val tau = 0.09f - 0.075f * speed
            val alpha = 1f - exp(-dt / tau)
            cx += dx * alpha
            cy += dy * alpha
        }
        lastFrameNs = now

        canvas.drawCircle(cx, cy, radiusPx, paint)

        if (hypot(tx - cx, ty - cy) > 0.3f) postInvalidateOnAnimation() else lastFrameNs = 0L
    }
}

class HandTracker(
    context: Context,
    private val onFingertip: (Float, Float) -> Unit,
) {
    private val landmarker: HandLandmarker
    private var rawBitmap: Bitmap? = null
    private var lastTimestampMs = 0L

    init {
        val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, _ -> handleResult(result) }
            .setErrorListener { e -> Log.e("HandTracker", "MediaPipe error", e) }
            .build()
        landmarker = HandLandmarker.createFromOptions(context, options)
    }

    fun analyze(image: ImageProxy) {
        try {
            val width = image.width
            val height = image.height
            val plane = image.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride

            var raw = rawBitmap
            if (raw == null || raw.width != rowPixels || raw.height != height) {
                raw = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
                rawBitmap = raw
            }
            plane.buffer.rewind()
            raw.copyPixelsFromBuffer(plane.buffer)

            val matrix = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()) }
            var upright = Bitmap.createBitmap(raw, 0, 0, width, height, matrix, false)
            if (upright === raw) upright = raw.copy(Bitmap.Config.ARGB_8888, false)

            var ts = SystemClock.uptimeMillis()
            if (ts <= lastTimestampMs) ts = lastTimestampMs + 1
            lastTimestampMs = ts

            landmarker.detectAsync(BitmapImageBuilder(upright).build(), ts)
        } catch (e: Exception) {
            Log.e("HandTracker", "Frame analysis failed", e)
        } finally {
            image.close()
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val hands = result.landmarks()
        if (hands.isEmpty()) return
        val tip = hands[0][8]
        val margin = 0.1f
        val mirroredX = 1f - tip.x()
        val nx = ((mirroredX - margin) / (1f - 2f * margin)).coerceIn(0f, 1f)
        val ny = ((tip.y() - margin) / (1f - 2f * margin)).coerceIn(0f, 1f)
        onFingertip(nx, ny)
    }

    fun close() {
        landmarker.close()
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var dotView: DotView
    private lateinit var messageView: TextView
    private var cameraProvider: ProcessCameraProvider? = null
    private var tracker: HandTracker? = null
    private var analysisExecutor: ExecutorService? = null
    private var cameraRunning = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else showPermissionMessage()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        dotView = DotView(this)
        messageView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            visibility = View.GONE
            setOnClickListener { onMessageTapped() }
        }
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(dotView, FrameLayout.LayoutParams(match, match))
            addView(messageView, FrameLayout.LayoutParams(match, match))
        }
        setContentView(root)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (hasCameraPermission()) {
            messageView.visibility = View.GONE
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        stopCamera()
        super.onPause()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showPermissionMessage() {
        messageView.text =
            "Camera access is needed to follow your fingertip.\nNothing is recorded or stored.\n\nTap to grant permission."
        messageView.visibility = View.VISIBLE
    }

    private fun onMessageTapped() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                },
            )
        }
    }

    private fun startCamera() {
        if (cameraRunning) return
        cameraRunning = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!cameraRunning) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider

                val newTracker = HandTracker(this) { nx, ny -> dotView.setTarget(nx, ny) }
                val executor = Executors.newSingleThreadExecutor()
                tracker = newTracker
                analysisExecutor = executor

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor) { image -> newTracker.analyze(image) }

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
            } catch (e: Exception) {
                Log.e("FingerDot", "Could not start camera/tracker", e)
                cameraRunning = false
                messageView.text = "Could not start the camera or hand tracker.\n${e.message}"
                messageView.visibility = View.VISIBLE
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        cameraRunning = false
        cameraProvider?.unbindAll()
        analysisExecutor?.let {
            it.shutdown()
            try {
                it.awaitTermination(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }
        analysisExecutor = null
        tracker?.close()
        tracker = null
    }
}
