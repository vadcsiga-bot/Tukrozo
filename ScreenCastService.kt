package hu.tvtukor

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START = "hu.tvtukor.START"
        const val ACTION_STOP = "hu.tvtukor.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_SIDE = "side"
        const val PORT = 8080
        private const val CHANNEL_ID = "cast"
        private const val NOTIF_ID = 1
        private const val MIN_INTERVAL_MS = 66L // kb. 15 kép/mp

        @Volatile
        var running = false
    }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var server: MjpegServer? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val frames = FrameBuffer()

    private var maxSide = 1280
    private var jpegQuality = 60
    private var width = 0
    private var height = 0
    private var dpi = 320
    private var stopping = false
    private var started = false

    private var bitmap: Bitmap? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var lastEncode = 0L
    private var encodeScheduled = false

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopCasting()
            ACTION_START -> {
                showForeground()
                if (started) return START_NOT_STICKY
                val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
                val side = intent.getIntExtra(EXTRA_SIDE, 1280)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra<Intent>(EXTRA_DATA)
                }
                if (data == null || code != Activity.RESULT_OK) {
                    stopCasting()
                } else {
                    startCasting(code, data, side)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCasting(code: Int, data: Intent, side: Int) {
        started = true
        maxSide = side
        jpegQuality = if (side <= 960) 55 else if (side <= 1280) 60 else 70
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            if (proj == null) {
                stopCasting()
                return
            }
            projection = proj

            val t = HandlerThread("capture")
            t.start()
            thread = t
            val h = Handler(t.looper)
            handler = h

            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCasting()
                }
            }
            projectionCallback = cb
            proj.registerCallback(cb, h)

            computeSize()
            val reader = createReader()
            imageReader = reader
            virtualDisplay = proj.createVirtualDisplay(
                "TvTukor", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, h
            )

            val srv = MjpegServer(PORT, frames)
            srv.start()
            server = srv
            running = true
        } catch (e: Exception) {
            stopCasting()
        }
    }

    @Suppress("DEPRECATION")
    private fun computeSize() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val sw: Int
        val sh: Int
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            sw = b.width()
            sh = b.height()
        } else {
            val m = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(m)
            sw = m.widthPixels
            sh = m.heightPixels
        }
        dpi = resources.displayMetrics.densityDpi
        val scale = minOf(1.0, maxSide.toDouble() / maxOf(sw, sh).toDouble())
        width = maxOf(16, ((sw * scale).toInt() / 16) * 16)
        height = maxOf(16, ((sh * scale).toInt() / 2) * 2)
    }

    private fun createReader(): ImageReader {
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd -> onImage(rd) }, handler)
        return r
    }

    private fun onImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val bmpW = plane.rowStride / plane.pixelStride
            var bmp = bitmap
            if (bmp == null || bmp.width != bmpW || bmp.height != image.height) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(bmpW, image.height, Bitmap.Config.ARGB_8888)
                bitmap = bmp
            }
            bmp!!.copyPixelsFromBuffer(plane.buffer)
            frameWidth = image.width
            frameHeight = image.height
        } catch (e: Exception) {
            return
        } finally {
            image.close()
        }
        scheduleEncode()
    }

    private fun scheduleEncode() {
        if (encodeScheduled) return
        val wait = maxOf(0L, MIN_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastEncode))
        encodeScheduled = true
        handler?.postDelayed({
            encodeScheduled = false
            encode()
        }, wait)
    }

    private fun encode() {
        val bmp = bitmap ?: return
        lastEncode = SystemClock.elapsedRealtime()
        try {
            val out = ByteArrayOutputStream(96 * 1024)
            if (frameWidth in 1 until bmp.width) {
                val cropped = Bitmap.createBitmap(bmp, 0, 0, frameWidth, frameHeight)
                cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                cropped.recycle()
            } else {
                bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            }
            frames.put(out.toByteArray())
        } catch (e: Exception) {
            // kihagyunk egy képkockát
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler?.post { resizeCapture() }
    }

    /** Forgatáskor új méretre állítja a felvételt. */
    private fun resizeCapture() {
        if (stopping || virtualDisplay == null) return
        val ow = width
        val oh = height
        computeSize()
        if (ow == width && oh == height) return
        try {
            val old = imageReader
            val reader = createReader()
            imageReader = reader
            virtualDisplay?.resize(width, height, dpi)
            virtualDisplay?.surface = reader.surface
            old?.close()
            bitmap?.recycle()
            bitmap = null
        } catch (e: Exception) {
            // marad a régi méret
        }
    }

    @Suppress("DEPRECATION")
    private fun showForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Képernyőmegosztás", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stopPi = PendingIntent.getService(
            this, 0, Intent(this, ScreenCastService::class.java).setAction(ACTION_STOP), flags
        )
        val openPi = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val ip = localIpAddress()
        val text = if (ip != null) "Cím a tévén: http://$ip:$PORT" else "Nincs wifi kapcsolat"

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("TV Tükör fut")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Leállítás", stopPi
            ).build()
        )
        val n = builder.build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun stopCasting() {
        if (stopping) return
        stopping = true
        running = false
        try { server?.stop() } catch (e: Exception) { }
        server = null
        handler?.removeCallbacksAndMessages(null)
        try { virtualDisplay?.release() } catch (e: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (e: Exception) { }
        imageReader = null
        val p = projection
        projection = null
        try {
            projectionCallback?.let { p?.unregisterCallback(it) }
            p?.stop()
        } catch (e: Exception) { }
        thread?.quitSafely()
        thread = null
        handler = null
        bitmap = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }
}
