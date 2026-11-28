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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.view.Display
import java.io.ByteArrayOutputStream

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START = "hu.tvtukor.START"
        const val ACTION_STOP = "hu.tvtukor.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_SIDE = "side"
        const val EXTRA_FPS = "fps"
        const val EXTRA_AUTO = "auto"
        const val PORT = 8080
        private const val CHANNEL_ID = "cast"
        private const val NOTIF_ID = 1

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

    private var maxSide = 960
    private var jpegQuality = 50
    private var minInterval = 66L
    private var baseQuality = 50
    private var targetFps = 15
    private var autoAdapt = true
    @Volatile private var level = 0
    private var costEma = 0.0
    private var lastAdjust = 0L
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    // (méretezés, minőségváltozás) – a tévé sebességéhez igazodva lépked
    private val levels = listOf(
        1.0 to 0, 1.0 to -12, 0.8 to -12, 0.65 to -15, 0.5 to -15, 0.4 to -20, 0.3 to -20
    )
    private var outW = 960   // a tévének küldött fix 16:9 kép mérete
    private var outH = 540
    private var width = 0    // a telefon képének mérete ezen belül
    private var height = 0
    private var dpi = 320
    private var stopping = false
    private var started = false

    private var bitmap: Bitmap? = null
    private var canvasBitmap: Bitmap? = null
    private var drawCanvas: Canvas? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var lastEncode = 0L
    private var encodeScheduled = false

    private val sizeCheck = object : Runnable {
        override fun run() {
            if (stopping) return
            resizeCapture()
            handler?.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopCasting()
            ACTION_START -> {
                showForeground()
                if (started) return START_NOT_STICKY
                val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
                val side = intent.getIntExtra(EXTRA_SIDE, 960)
                val fps = intent.getIntExtra(EXTRA_FPS, 15)
                val auto = intent.getBooleanExtra(EXTRA_AUTO, true)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra<Intent>(EXTRA_DATA)
                }
                if (data == null || code != Activity.RESULT_OK) {
                    stopCasting()
                } else {
                    startCasting(code, data, side, fps, auto)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCasting(code: Int, data: Intent, side: Int, fps: Int, auto: Boolean) {
        started = true
        maxSide = side
        jpegQuality = when {
            side <= 640 -> 45
            side <= 960 -> 50
            side <= 1280 -> 60
            side <= 1600 -> 70
            else -> 75
        }
        baseQuality = jpegQuality
        targetFps = maxOf(1, minOf(fps, 60))
        autoAdapt = auto
        level = 0
        minInterval = 1000L / targetFps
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

            val srv = MjpegServer(PORT, frames) { busy, send, waited -> adapt(busy, send, waited) }
            srv.start()
            server = srv
            running = true
            h.postDelayed(sizeCheck, 1000)
        } catch (e: Exception) {
            stopCasting()
        }
    }

    /**
     * A tévének mindig ugyanakkora (16:9) képet küldünk, a telefon képe ebben középre kerül.
     * Így forgatáskor sem változik a képméret, és a tévén sem csúszik ki a kép.
     */
    @Suppress("DEPRECATION")
    private fun computeSize() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        display.getRealMetrics(m)
        val sw = maxOf(1, m.widthPixels)
        val sh = maxOf(1, m.heightPixels)
        dpi = if (m.densityDpi > 0) m.densityDpi else 320

        outW = maxOf(320, (maxSide / 16) * 16)
        outH = ((outW * 9 / 16) / 2) * 2

        val scale = minOf(outW.toDouble() / sw, outH.toDouble() / sh)
        width = maxOf(16, ((sw * scale).toInt() / 16) * 16)
        height = maxOf(16, ((sh * scale).toInt() / 2) * 2)
    }

    /** A tévé válaszidejéből dönt: ha lassú, kisebb/gyengébb képet küld, ha gyors, javít. */
    private fun adapt(busyMs: Long, sendMs: Long, waitedMs: Long) {
        val cost = (busyMs + sendMs).toDouble()
        costEma = if (costEma == 0.0) cost else costEma * 0.8 + cost * 0.2
        if (!autoAdapt) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdjust < 700) return
        val target = 1000.0 / targetFps
        if (costEma > target * 1.25 && level < levels.size - 1) {
            level++
            lastAdjust = now
            costEma = 0.0
        } else if (costEma < target * 0.55 && waitedMs < 25 && level > 0) {
            level--
            lastAdjust = now
            costEma = 0.0
        }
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
        val wait = maxOf(0L, minInterval - (SystemClock.elapsedRealtime() - lastEncode))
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
            val lv = levels[minOf(level, levels.size - 1)]
            val scale = lv.first
            val quality = maxOf(25, baseQuality + lv.second)
            val cw = ((outW * scale).toInt() / 2) * 2
            val ch = ((cw * 9 / 16) / 2) * 2
            val existing = canvasBitmap
            val cb: Bitmap
            if (existing == null || existing.width != cw || existing.height != ch) {
                existing?.recycle()
                cb = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
                canvasBitmap = cb
                drawCanvas = Canvas(cb)
            } else {
                cb = existing
            }
            val c = drawCanvas ?: return
            c.drawColor(Color.BLACK)
            val sw = (frameWidth * scale).toInt()
            val sh = (frameHeight * scale).toInt()
            val dx = (cw - sw) / 2
            val dy = (ch - sh) / 2
            c.drawBitmap(
                bmp,
                Rect(0, 0, frameWidth, frameHeight),
                Rect(dx, dy, dx + sw, dy + sh),
                paint
            )
            val out = ByteArrayOutputStream(64 * 1024)
            cb.compress(Bitmap.CompressFormat.JPEG, quality, out)
            frames.put(out.toByteArray())
        } catch (e: Exception) {
            // kihagyunk egy képkockát
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler?.post { resizeCapture() }
    }

    /** Forgatáskor új méretre állítja a felvételt (a tévének küldött kép mérete nem változik). */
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
        canvasBitmap = null
        drawCanvas = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }
}
