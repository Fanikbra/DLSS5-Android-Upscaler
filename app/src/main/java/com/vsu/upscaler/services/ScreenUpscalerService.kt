package com.vsu.upscaler.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.vsu.upscaler.ui.EasuCasGLSurfaceView
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * No-root experimental pipeline:
 * Android MediaProjection -> reduced-resolution ImageReader -> GLES EASU-style pass -> CAS pass.
 * Output is intentionally a small floating preview. A full-screen mirrored overlay would cover
 * the launcher/game and make it look as if the captured game frame were frozen.
 */
class ScreenUpscalerService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var windowManager: WindowManager? = null
    private var upscalerView: EasuCasGLSurfaceView? = null
    private var lastFrameNanos = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) return START_NOT_STICKY

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode == 0 || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startCaptureForeground()
            beginProjection(resultCode, resultData)
        } catch (error: Throwable) {
            android.util.Log.e(TAG, "Could not start screen upscaler", error)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCaptureForeground() {
        val channelId = "vsu_screen_upscaler"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "VSU Screen Upscaler", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = Intent(this, ScreenUpscalerService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 701, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("VSU Screen Upscaler active")
            .setContentText("GPU EASU-style reconstruction + CAS")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginProjection(resultCode: Int, resultData: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            throw SecurityException("Allow display over other apps for VSU's output overlay.")
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val outputWidth = max(1, metrics.widthPixels)
        val outputHeight = max(1, metrics.heightPixels)

        // Ask Android's compositor for a reduced-resolution mirror, then reconstruct to display resolution.
        val inputWidth = max(1, (outputWidth * CAPTURE_SCALE).roundToInt())
        val inputHeight = max(1, (outputHeight * CAPTURE_SCALE).roundToInt())

        captureThread = HandlerThread("VSU-Screen-Capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        imageReader = ImageReader.newInstance(inputWidth, inputHeight, PixelFormat.RGBA_8888, 3)
        imageReader!!.setOnImageAvailableListener({ reader -> consumeFrame(reader) }, captureHandler)

        createOutputOverlay()

        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = manager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("Android did not create a MediaProjection session")
        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }
        projection!!.registerCallback(projectionCallback!!, captureHandler)

        virtualDisplay = projection!!.createVirtualDisplay(
            "VSU-External-Upscaler",
            inputWidth,
            inputHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            captureHandler
        ) ?: throw IllegalStateException("Unable to create mirrored virtual display")

        android.util.Log.i(TAG, "Capture active: " + inputWidth + "x" + inputHeight + " -> " + outputWidth + "x" + outputHeight)
    }

    private fun createOutputOverlay() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = EasuCasGLSurfaceView(this)
        upscalerView = view
        val density = resources.displayMetrics.density
        val previewWidth = (300 * density).toInt()
        val previewHeight = (170 * density).toInt()
        val params = WindowManager.LayoutParams(
            previewWidth,
            previewHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * density).toInt()
            y = (72 * density).toInt()
            setTitle("VSU processed preview")
        }
        windowManager!!.addView(view, params)
    }

    private fun consumeFrame(reader: ImageReader) {
        val now = System.nanoTime()
        val image = reader.acquireLatestImage() ?: return
        try {
            if (now - lastFrameNanos < FRAME_INTERVAL_NANOS) return
            lastFrameNanos = now

            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val source = plane.buffer.duplicate()
            val base = source.position()
            val packed = ByteBuffer.allocateDirect(width * height * 4)

            if (pixelStride == 4) {
                for (y in 0 until height) {
                    val rowStart = base + y * rowStride
                    source.position(rowStart)
                    source.limit(rowStart + width * 4)
                    packed.put(source)
                    source.limit(plane.buffer.limit())
                }
            } else {
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val offset = base + y * rowStride + x * pixelStride
                        packed.put(source.get(offset))
                        packed.put(source.get(offset + 1))
                        packed.put(source.get(offset + 2))
                        packed.put(source.get(offset + 3))
                    }
                }
            }
            packed.flip()
            upscalerView?.submitFrame(width, height, packed)
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "Frame copy failed", error)
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
            imageReader = null
            projectionCallback?.let { callback ->
                try { projection?.unregisterCallback(callback) } catch (_: Throwable) { }
            }
            projectionCallback = null
            projection?.stop()
            projection = null
            upscalerView?.onPause()
            upscalerView?.let { view ->
                try { windowManager?.removeView(view) } catch (_: Throwable) { }
            }
            upscalerView = null
            captureThread?.quitSafely()
            captureThread = null
            captureHandler = null
        } catch (error: Throwable) {
            android.util.Log.w(TAG, "Cleanup issue", error)
        }
    }

    companion object {
        const val ACTION_START = "com.vsu.upscaler.action.START_SCREEN_UPSCALER"
        const val ACTION_STOP = "com.vsu.upscaler.action.STOP_SCREEN_UPSCALER"
        const val EXTRA_RESULT_CODE = "vsu_result_code"
        const val EXTRA_RESULT_DATA = "vsu_result_data"
        private const val TAG = "VSU_ScreenUpscaler"
        private const val NOTIFICATION_ID = 2201
        private const val CAPTURE_SCALE = 0.75f
        private const val FRAME_INTERVAL_NANOS = 33_000_000L
    }
}
