package com.salto.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.salto.core.Lm
import com.salto.core.PoseSnapshot
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Camera + on-device body tracking.
 *
 * Runs ML Kit's pose detector on every analysis frame and hands out [PoseSnapshot]s in the
 * canonical normalized layout the rest of the app speaks, mirrored so the player sees themselves
 * as in a mirror. Everything happens on a single background thread; the UI thread only draws.
 */
class PoseTracker(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onSnapshot: (PoseSnapshot) -> Unit,
    private val onPreviewJpeg: (ByteArray) -> Unit,
    private val onSourceAspect: (Float) -> Unit = {},
) {
    /** Send small JPEG previews to the TV. */
    @Volatile
    var streamPreview: Boolean = true

    @Volatile
    var running: Boolean = false
        private set

    private val worker = Executors.newSingleThreadExecutor()
    private val detector = PoseDetection.getClient(
        PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build(),
    )

    private var provider: ProcessCameraProvider? = null
    private var mirrored = true
    private var lastJpegMs = 0L
    private var reportedAspect = 0f

    fun start() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                bind(future.get())
            } catch (e: Exception) {
                Log.e(TAG, "camera unavailable", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun bind(cameraProvider: ProcessCameraProvider) {
        provider = cameraProvider
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(Size(480, 640))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(worker, ::analyze) }

        cameraProvider.unbindAll()
        // Front camera is what you want when you are standing in front of the phone; fall back to
        // the back camera on devices (and emulators) that do not have one.
        for (selector in listOf(CameraSelector.DEFAULT_FRONT_CAMERA, CameraSelector.DEFAULT_BACK_CAMERA)) {
            try {
                cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                mirrored = selector == CameraSelector.DEFAULT_FRONT_CAMERA
                running = true
                Log.i(TAG, "camera bound (mirrored=$mirrored)")
                return
            } catch (e: Exception) {
                Log.w(TAG, "could not bind camera $selector", e)
            }
        }
    }

    fun stop() {
        running = false
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "unbind", e)
        }
    }

    fun release() {
        stop()
        worker.shutdown()
        detector.close()
    }

    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val sideways = rotation == 90 || rotation == 270
        val frameW = (if (sideways) proxy.height else proxy.width).toFloat()
        val frameH = (if (sideways) proxy.width else proxy.height).toFloat()
        if (reportedAspect == 0f && frameH > 0f) {
            reportedAspect = frameW / frameH
            onSourceAspect(reportedAspect)
        }
        val timestamp = SystemClock.elapsedRealtime()

        val input = try {
            InputImage.fromMediaImage(media, rotation)
        } catch (e: Exception) {
            proxy.close()
            return
        }

        detector.process(input)
            .addOnSuccessListener(worker) { pose ->
                onSnapshot(convert(pose, frameW, frameH, timestamp))
            }
            .addOnFailureListener(worker) { e ->
                Log.w(TAG, "pose detection failed", e)
                onSnapshot(PoseSnapshot.empty(timestamp))
            }
            .addOnCompleteListener(worker) {
                maybeSendPreview(proxy, rotation)
                proxy.close()
            }
    }

    private fun convert(
        pose: com.google.mlkit.vision.pose.Pose,
        frameW: Float,
        frameH: Float,
        timestamp: Long,
    ): PoseSnapshot {
        val xy = FloatArray(Lm.COUNT * 2)
        val vis = FloatArray(Lm.COUNT)
        for (i in 0 until Lm.COUNT) {
            val landmark = pose.getPoseLandmark(i) ?: continue
            var x = landmark.position.x / frameW
            val y = landmark.position.y / frameH
            if (mirrored) x = 1f - x
            xy[i * 2] = x.coerceIn(-0.5f, 1.5f)
            xy[i * 2 + 1] = y.coerceIn(-0.5f, 1.5f)
            vis[i] = landmark.inFrameLikelihood.coerceIn(0f, 1f)
        }
        return PoseSnapshot(timestamp, xy, vis)
    }

    /** A tiny, heavily compressed preview so the TV can show who is playing. */
    private fun maybeSendPreview(proxy: ImageProxy, rotation: Int) {
        if (!streamPreview) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastJpegMs < PREVIEW_INTERVAL_MS) return
        lastJpegMs = now
        try {
            val raw = proxy.toBitmap()
            val matrix = Matrix().apply {
                postRotate(rotation.toFloat())
                if (mirrored) postScale(-1f, 1f)
            }
            val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            val scale = PREVIEW_MAX_SIDE / max(upright.width, upright.height).toFloat()
            val small = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    upright,
                    (upright.width * scale).toInt().coerceAtLeast(1),
                    (upright.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                upright
            }
            val out = ByteArrayOutputStream(8 * 1024)
            small.compress(Bitmap.CompressFormat.JPEG, 40, out)
            onPreviewJpeg(out.toByteArray())
            if (small != upright) small.recycle()
            if (upright != raw) upright.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "preview frame failed", e)
            streamPreview = false
        }
    }

    private companion object {
        const val TAG = "SaltoTracker"
        const val PREVIEW_INTERVAL_MS = 140L
        const val PREVIEW_MAX_SIDE = 220f
    }
}
