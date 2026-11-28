package hu.tvtukor

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Képernyő + hang H.264/AAC MPEG-TS adatfolyamként a tévének (DLNA/UPnP vezérléssel).
 * A tévé a saját hardveres dekóderével játssza le, ezért sokkal gyorsabb, mint a böngészős módszer.
 */
class DlnaCastService : Service() {

    companion object {
        const val ACTION_START = "hu.tvtukor.DLNA_START"
        const val ACTION_STOP = "hu.tvtukor.DLNA_STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_RES = "res"
        const val EXTRA_CTRL = "ctrl"
        const val EXTRA_TYPE = "type"
        const val EXTRA_NAME = "name"
        const val EXTRA_MIME = "mime"
        const val TS_PORT = 8081
        private const val CHANNEL_ID = "cast"
        private const val NOTIF_ID = 2
        val MIMES = arrayOf("video/mpeg", "video/vnd.dlna.mpeg-tts")

        @Volatile
        var running = false

        @Volatile
        var status = ""
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var server: TsServer? = null
    private var muxer: TsMuxer? = null
    private val broadcaster = TsBroadcaster()
    private var renderer: Renderer? = null

    @Volatile private var stopping = false
    private var started = false
    @Volatile private var spsPps: ByteArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopCasting()
            ACTION_START -> {
                val name = intent.getStringExtra(EXTRA_NAME) ?: "tévé"
                showForeground(name)
                if (started) return START_NOT_STICKY
                val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
                val res = intent.getIntExtra(EXTRA_RES, 720)
                val ctrl = intent.getStringExtra(EXTRA_CTRL)
                val type = intent.getStringExtra(EXTRA_TYPE)
                val mimeIdx = intent.getIntExtra(EXTRA_MIME, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra<Intent>(EXTRA_DATA)
                }
                if (data == null || code != Activity.RESULT_OK || ctrl == null || type == null) {
                    stopCasting()
                } else {
                    startCasting(code, data, res, Renderer(name, ctrl, type), mimeIdx)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startCasting(code: Int, data: Intent, res: Int, r: Renderer, mimeIdx: Int) {
        started = true
        renderer = r
        status = "Indítás..."
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            if (proj == null) {
                fail("Hiba: nem sikerült elindítani a képernyőfelvételt.")
                return
            }
            projection = proj
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCasting()
                }
            }
            projectionCallback = cb
            proj.registerCallback(cb, mainHandler)

            val size = when (res) {
                540 -> Triple(960, 540, 2_500_000)
                1080 -> Triple(1920, 1080, 8_000_000)
                else -> Triple(1280, 720, 4_500_000)
            }
            val w = size.first
            val h = size.second
            val bitrate = size.third

            val hasAudio = setupAudio(proj)
            val baseUs = System.nanoTime() / 1000
            val mux = TsMuxer(hasAudio, baseUs) { chunk, key -> broadcaster.push(chunk, key) }
            muxer = mux
            broadcaster.onNeedKey = { requestKeyFrame() }
            broadcaster.onClientConnected = {
                if (!stopping) status = "Fut – a tévé lejátssza a streamet"
            }

            val enc = createVideoEncoder(w, h, bitrate)
            videoEncoder = enc
            val surface = enc.createInputSurface()
            enc.start()

            virtualDisplay = proj.createVirtualDisplay(
                "TvTukorDlna", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null
            )

            val idx = if (mimeIdx in MIMES.indices) mimeIdx else 0
            val srv = TsServer(TS_PORT, broadcaster, MIMES[idx])
            srv.start()
            server = srv
            running = true

            Thread { videoLoop(baseUs) }.start()
            if (hasAudio) Thread { audioLoop() }.start()
            Thread { connectTv(r, idx) }.start()
        } catch (e: Exception) {
            fail("Hiba: ${e.message ?: "az indítás nem sikerült"}")
        }
    }

    private fun createVideoEncoder(w: Int, h: Int, bitrate: Int): MediaCodec {
        fun makeFormat(full: Boolean): MediaFormat {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (full) {
                f.setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
                f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                f.setInteger("prepend-sps-pps-to-idr-frames", 1)
                if (Build.VERSION.SDK_INT >= 23) f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            return f
        }

        var codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(makeFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            try { codec.release() } catch (e2: Exception) { }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(makeFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    /** Telefon hangjának rögzítése (Android 10+). Ha nem megy, hang nélkül folytatjuk. */
    private fun setupAudio(proj: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        var rec: AudioRecord? = null
        var enc: MediaCodec? = null
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(44100)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(16384)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2)
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            af.setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            audioRecord = rec
            audioEncoder = enc
            return true
        } catch (e: Exception) {
            try { rec?.release() } catch (e2: Exception) { }
            try { enc?.release() } catch (e2: Exception) { }
            return false
        }
    }

    private fun requestKeyFrame() {
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            videoEncoder?.setParameters(b)
        } catch (e: Exception) {
        }
    }

    private fun videoLoop(baseUs: Long) {
        val enc = videoEncoder ?: return
        val mux = muxer ?: return
        val info = MediaCodec.BufferInfo()
        var offsetUs: Long? = null
        while (!stopping) {
            val idx = try {
                enc.dequeueOutputBuffer(info, 100_000)
            } catch (e: Exception) {
                break
            }
            if (idx >= 0) {
                try {
                    val buf = enc.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buf.get(bytes)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            spsPps = bytes
                        } else {
                            var off = offsetUs
                            if (off == null) {
                                val nowUs = System.nanoTime() / 1000
                                off = if (Math.abs(nowUs - info.presentationTimeUs) < 5_000_000L) 0L
                                else nowUs - info.presentationTimeUs
                                offsetUs = off
                            }
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            mux.writeVideo(bytes, info.presentationTimeUs + off, key, spsPps)
                        }
                    }
                } catch (e: Exception) {
                }
                try { enc.releaseOutputBuffer(idx, false) } catch (e: Exception) { }
            }
        }
        if (!stopping) fail("Hiba: a videókódoló leállt.")
    }

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val enc = audioEncoder ?: return
        val mux = muxer ?: return
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(4096)
        var totalSamples = 0L
        var startUs = -1L
        try {
            rec.startRecording()
        } catch (e: Exception) {
            return
        }
        try {
            while (!stopping) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }
                if (startUs < 0) startUs = System.nanoTime() / 1000
                val inIdx = enc.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    val ib = enc.getInputBuffer(inIdx)
                    if (ib != null) {
                        ib.clear()
                        ib.put(pcm, 0, n)
                        val pts = startUs + totalSamples * 1_000_000L / 44100
                        enc.queueInputBuffer(inIdx, 0, n, pts, 0)
                        totalSamples += (n / 4).toLong()
                    }
                }
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, 0)
                    if (outIdx < 0) break
                    val ob = enc.getOutputBuffer(outIdx)
                    if (ob != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        ob.get(bytes)
                        mux.writeAudio(bytes, info.presentationTimeUs)
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
            }
        } catch (e: Exception) {
            // hang nélkül folytatjuk
        }
    }

    private fun connectTv(r: Renderer, mimeIdx: Int) {
        try {
            Thread.sleep(400)
            if (stopping) return
            val ip = Upnp.localIpFor(r.controlUrl) ?: localIpAddress()
            if (ip == null) {
                fail("Hiba: nincs wifi kapcsolat.")
                return
            }
            status = "Csatlakozás a tévéhez..."
            val url = "http://$ip:$TS_PORT/live.ts"
            Upnp.stop(r) // ha valami már megy a tévén; a hibát nem vesszük figyelembe
            val e1 = Upnp.setUri(r, url, MIMES[mimeIdx])
            if (e1 != null) {
                fail("Hiba: a tévé nem fogadta el a címet ($e1). Próbáld az alternatív típussal.")
                return
            }
            val e2 = Upnp.play(r)
            if (e2 != null) {
                status = "A tévé hibát jelzett a lejátszásnál ($e2). Ha nem indul, próbáld az alternatív típussal."
            } else if (status.startsWith("Csatlakozás")) {
                status = "A tévé megnyitja a streamet..."
            }
        } catch (e: Exception) {
            fail("Hiba: ${e.message ?: "a tévé vezérlése nem sikerült"}")
        }
    }

    private fun fail(msg: String) {
        status = msg
        mainHandler.post { stopCasting() }
    }

    @Suppress("DEPRECATION")
    private fun showForeground(name: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Képernyőmegosztás", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stopPi = PendingIntent.getService(
            this, 2, Intent(this, DlnaCastService::class.java).setAction(ACTION_STOP), flags
        )
        val openPi = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), flags)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("TV Tükör fut")
            .setContentText("Tükrözés: $name")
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
        if (!status.startsWith("Hiba")) status = ""

        val r = renderer
        if (r != null && started) {
            Thread { try { Upnp.stop(r) } catch (e: Exception) { } }.start()
        }
        try { server?.stop() } catch (e: Exception) { }
        server = null
        try { virtualDisplay?.release() } catch (e: Exception) { }
        virtualDisplay = null
        try { videoEncoder?.stop() } catch (e: Exception) { }
        try { videoEncoder?.release() } catch (e: Exception) { }
        videoEncoder = null
        try { audioRecord?.stop() } catch (e: Exception) { }
        try { audioRecord?.release() } catch (e: Exception) { }
        audioRecord = null
        try { audioEncoder?.stop() } catch (e: Exception) { }
        try { audioEncoder?.release() } catch (e: Exception) { }
        audioEncoder = null
        val p = projection
        projection = null
        try {
            projectionCallback?.let { p?.unregisterCallback(it) }
            p?.stop()
        } catch (e: Exception) { }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }
}
