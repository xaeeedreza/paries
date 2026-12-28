package com.paries.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Lightweight zero-dependency Camera2 streamer (~1 fps JPEG) for live multimodal Gemini Vision chat
 * about real-world objects, documents, scenes, and surroundings.
 */
class LiveCameraStreamer(
    private val context: Context,
    private val onJpegFrame: (ByteArray, Bitmap) -> Unit,
    private val onError: (String) -> Unit
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile private var running = false
    @Volatile private var lastSentMs = 0L
    @Volatile var minFrameIntervalMs: Long = 1100L
    @Volatile var jpegQuality: Int = 62
    @Volatile var useFront = false
    private var sensorOrientation = 90

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(front: Boolean = useFront) {
        if (running) stop()
        useFront = front
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cm.cameraIdList.firstOrNull()

        if (camId == null) {
            onError("دوربین در دسترس نیست")
            return
        }
        val chars = cm.getCameraCharacteristics(camId)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val ht = HandlerThread("PariesCamThread").also { it.start() }
        thread = ht
        handler = Handler(ht.looper)

        val ir = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        reader = ir
        ir.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (running && now - lastSentMs >= minFrameIntervalMs) {
                    lastSentMs = now
                    val pair = yuvToRotatedJpegAndBitmap(img, sensorOrientation, useFront, jpegQuality)
                    if (pair != null) onJpegFrame(pair.first, pair.second)
                }
            } catch (_: Throwable) {
            } finally {
                try { img.close() } catch (_: Throwable) {}
            }
        }, handler)

        running = true
        try {
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(dev: CameraDevice) {
                    camera = dev
                    try {
                        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(ir.surface)
                        }
                        @Suppress("DEPRECATION")
                        dev.createCaptureSession(listOf(ir.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    s.setRepeatingRequest(req.build(), null, handler)
                                } catch (t: Throwable) {
                                    onError("خطای پخش دوربین: ${t.message}")
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                onError("پیکربندی دوربین ناموفق بود")
                            }
                        }, handler)
                    } catch (t: Throwable) {
                        onError("خطای جلسه دوربین: ${t.message}")
                    }
                }
                override fun onDisconnected(dev: CameraDevice) { stop() }
                override fun onError(dev: CameraDevice, error: Int) {
                    onError("خطای سخت‌افزار دوربین ($error)")
                    stop()
                }
            }, handler)
        } catch (t: Throwable) {
            running = false
            onError("مجوز یا دسترسی دوربین رد شد: ${t.message}")
            stop()
        }
    }

    fun flip(): Boolean {
        val next = !useFront
        if (running) start(next) else useFront = next
        return next
    }

    fun stop() {
        running = false
        try { session?.close() } catch (_: Throwable) {}
        try { camera?.close() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { thread?.quitSafely() } catch (_: Throwable) {}
        session = null; camera = null; reader = null; thread = null; handler = null
    }

    private fun yuvToRotatedJpegAndBitmap(image: Image, rotationDeg: Int, mirror: Boolean, quality: Int): Pair<ByteArray, Bitmap>? {
        val yBuf = image.planes[0].buffer
        val uBuf = image.planes[1].buffer
        val vBuf = image.planes[2].buffer
        val ySize = yBuf.remaining()
        val uSize = uBuf.remaining()
        val vSize = vBuf.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuf.get(nv21, 0, ySize)
        vBuf.get(nv21, ySize, vSize)
        uBuf.get(nv21, ySize + vSize, uSize)

        val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        val rawOut = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, image.width, image.height), quality.coerceIn(32, 75), rawOut)
        val rawBytes = rawOut.toByteArray()
        val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null

        val m = Matrix().apply {
            if (rotationDeg != 0) postRotate(rotationDeg.toFloat())
            if (mirror) postScale(-1f, 1f)
            val maxSide = max(bmp.width, bmp.height)
            if (maxSide > 768) {
                val sc = 768f / maxSide
                postScale(sc, sc)
            }
        }
        val finalBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (finalBmp !== bmp) bmp.recycle()
        val out = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(32, 75), out)
        return out.toByteArray() to finalBmp
    }
}
