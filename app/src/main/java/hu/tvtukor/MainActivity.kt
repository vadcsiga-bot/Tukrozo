package hu.tvtukor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val REQ_CAPTURE = 100
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusText: TextView
    private lateinit var addressText: TextView
    private lateinit var backupText: TextView
    private lateinit var tvStatusText: TextView
    private lateinit var button: Button
    private lateinit var scanButton: Button
    private lateinit var modeGroup: RadioGroup
    private lateinit var browserBox: LinearLayout
    private lateinit var dlnaBox: LinearLayout
    private lateinit var browserQuality: RadioGroup
    private lateinit var dlnaQuality: RadioGroup
    private lateinit var tvGroup: RadioGroup
    private lateinit var dlnaFpsGroup: RadioGroup
    private lateinit var browserFpsGroup: RadioGroup
    private lateinit var mimeGroup: RadioGroup
    private lateinit var audioGroup: RadioGroup
    private lateinit var profileGroup: RadioGroup
    private lateinit var extGroup: RadioGroup
    private lateinit var logView: TextView

    private var dlnaMode = true
    private var browserSide = 960
    private var dlnaRes = 720
    private var dlnaFps = 30
    private var browserFps = 15
    private var mimeIdx = 0
    private var audioMode = 0
    private var profileIdx = 0
    private var extIdx = 0
    private val renderers = ArrayList<Renderer>()

    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.RECORD_AUDIO)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresh)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun lp(topDp: Int): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        p.topMargin = dp(topDp)
        return p
    }

    private fun label(text: String, size: Float, color: String, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor(color))
        if (bold) t.setTypeface(null, Typeface.BOLD)
        return t
    }

    private fun addRadio(group: RadioGroup, text: String, tag: Int, checked: Boolean) {
        val rb = RadioButton(this)
        rb.id = View.generateViewId()
        rb.text = text
        rb.tag = tag
        rb.setTextColor(Color.WHITE)
        group.addView(rb)
        if (checked) rb.isChecked = true
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(24), dp(32), dp(24), dp(24))
        root.setBackgroundColor(Color.parseColor("#121212"))

        root.addView(label("TV Tükör", 30f, "#FFFFFF", true), lp(0))

        // mód
        root.addView(label("Mód", 16f, "#FFFFFF"), lp(20))
        modeGroup = RadioGroup(this)
        addRadio(modeGroup, "DLNA – folyamatos kép és hang (ajánlott)", 1, true)
        addRadio(modeGroup, "Böngésző – régi módszer", 0, false)
        modeGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) dlnaMode = (rb.tag as Int) == 1
            updateUi()
        }
        root.addView(modeGroup, lp(4))

        statusText = label("", 16f, "#CCCCCC")
        root.addView(statusText, lp(16))

        // DLNA rész
        dlnaBox = LinearLayout(this)
        dlnaBox.orientation = LinearLayout.VERTICAL
        scanButton = Button(this)
        scanButton.text = "Tévé keresése"
        scanButton.setOnClickListener { scanTvs() }
        dlnaBox.addView(scanButton, lp(8))
        tvStatusText = label("Nyomd meg a Tévé keresése gombot (a tévé legyen bekapcsolva).", 14f, "#999999")
        dlnaBox.addView(tvStatusText, lp(8))
        tvGroup = RadioGroup(this)
        dlnaBox.addView(tvGroup, lp(4))
        dlnaBox.addView(label("Képméret", 16f, "#FFFFFF"), lp(20))
        dlnaQuality = RadioGroup(this)
        addRadio(dlnaQuality, "Alap – 720p (ajánlott)", 720, true)
        addRadio(dlnaQuality, "Éles – 1080p", 1080, false)
        addRadio(dlnaQuality, "Gyors – 540p (gyenge wifihez)", 540, false)
        dlnaQuality.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) dlnaRes = rb.tag as Int
        }
        dlnaBox.addView(dlnaQuality, lp(4))
        dlnaBox.addView(label("Képkockaszám (fps)", 16f, "#FFFFFF"), lp(20))
        dlnaFpsGroup = RadioGroup(this)
        addRadio(dlnaFpsGroup, "15 fps", 15, false)
        addRadio(dlnaFpsGroup, "24 fps", 24, false)
        addRadio(dlnaFpsGroup, "30 fps (ajánlott)", 30, true)
        addRadio(dlnaFpsGroup, "60 fps", 60, false)
        dlnaFpsGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) dlnaFps = rb.tag as Int
        }
        dlnaBox.addView(dlnaFpsGroup, lp(4))
        dlnaBox.addView(label("Adatfolyam típusa (ha a tévé nem indítja a képet, próbáld sorban)", 16f, "#FFFFFF"), lp(20))
        mimeGroup = RadioGroup(this)
        addRadio(mimeGroup, "1. Alap (video/mpeg)", 0, true)
        addRadio(mimeGroup, "2. Alternatív (mpeg-tts)", 1, false)
        addRadio(mimeGroup, "3. Alternatív (mp2t)", 2, false)
        mimeGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) mimeIdx = rb.tag as Int
        }
        dlnaBox.addView(mimeGroup, lp(4))
        dlnaBox.addView(label("Hang", 16f, "#FFFFFF"), lp(20))
        audioGroup = RadioGroup(this)
        addRadio(audioGroup, "Nincs hang (csak kép – ezzel kezdd)", 0, true)
        addRadio(audioGroup, "AAC, 48 kHz", 1, false)
        addRadio(audioGroup, "AAC, 44,1 kHz", 2, false)
        audioGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) audioMode = rb.tag as Int
        }
        dlnaBox.addView(audioGroup, lp(4))
        dlnaBox.addView(label("Videóprofil", 16f, "#FFFFFF"), lp(20))
        profileGroup = RadioGroup(this)
        addRadio(profileGroup, "Baseline (legbiztosabb)", 0, true)
        addRadio(profileGroup, "Main", 1, false)
        addRadio(profileGroup, "High", 2, false)
        profileGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) profileIdx = rb.tag as Int
        }
        dlnaBox.addView(profileGroup, lp(4))
        dlnaBox.addView(label("Fájlnév kiterjesztése", 16f, "#FFFFFF"), lp(20))
        extGroup = RadioGroup(this)
        addRadio(extGroup, ".ts", 0, true)
        addRadio(extGroup, ".mpg", 1, false)
        addRadio(extGroup, ".m2ts", 2, false)
        extGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) extIdx = rb.tag as Int
        }
        dlnaBox.addView(extGroup, lp(4))
        logView = label("", 12f, "#888888")
        logView.typeface = Typeface.MONOSPACE
        logView.setTextIsSelectable(true)
        dlnaBox.addView(logView, lp(20))
        root.addView(dlnaBox, lp(0))

        // böngészős rész
        browserBox = LinearLayout(this)
        browserBox.orientation = LinearLayout.VERTICAL
        addressText = label("", 24f, "#64B5F6", true)
        addressText.setTextIsSelectable(true)
        browserBox.addView(addressText, lp(8))
        backupText = label("", 14f, "#999999")
        browserBox.addView(backupText, lp(8))
        browserBox.addView(label("Minőség", 16f, "#FFFFFF"), lp(20))
        browserQuality = RadioGroup(this)
        addRadio(browserQuality, "Villám – leggyorsabb, durvább kép", 640, false)
        addRadio(browserQuality, "Gyors (ajánlott)", 960, true)
        addRadio(browserQuality, "Kiegyensúlyozott", 1280, false)
        addRadio(browserQuality, "Éles", 1600, false)
        addRadio(browserQuality, "Full HD – 1920", 1920, false)
        browserQuality.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) browserSide = rb.tag as Int
        }
        browserBox.addView(browserQuality, lp(4))
        browserBox.addView(label("Képkockaszám (fps)", 16f, "#FFFFFF"), lp(20))
        browserFpsGroup = RadioGroup(this)
        addRadio(browserFpsGroup, "5 fps", 5, false)
        addRadio(browserFpsGroup, "10 fps", 10, false)
        addRadio(browserFpsGroup, "15 fps", 15, true)
        addRadio(browserFpsGroup, "20 fps", 20, false)
        addRadio(browserFpsGroup, "30 fps", 30, false)
        browserFpsGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) browserFps = rb.tag as Int
        }
        browserBox.addView(browserFpsGroup, lp(4))
        browserBox.addView(
            label("Ha a tévé nem bírja, a kép lassabban frissül, de nem csúszik: mindig a legfrissebb képkockát kapja.", 13f, "#999999"),
            lp(8)
        )
        root.addView(browserBox, lp(0))

        button = Button(this)
        button.textSize = 18f
        button.setOnClickListener { onButton() }
        root.addView(button, lp(28))

        root.addView(
            label(
                "Tipp: videóhoz és játékhoz fordítsd fekvő helyzetbe a telefont, így kitölti a tévé képernyőjét. Mindig a teljes képernyő kerül megosztásra.",
                13f, "#999999"
            ), lp(20)
        )

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun selectedRenderer(): Renderer? {
        val id = tvGroup.checkedRadioButtonId
        if (id == -1) return null
        val rb = tvGroup.findViewById<RadioButton>(id) ?: return null
        val idx = rb.tag as Int
        return renderers.getOrNull(idx)
    }

    private fun scanTvs() {
        scanButton.isEnabled = false
        tvStatusText.text = "Keresés folyamatban (kb. 5 másodperc)..."
        Thread {
            val list = try {
                Upnp.discover(this)
            } catch (e: Exception) {
                emptyList<Renderer>()
            }
            runOnUiThread { showRenderers(list) }
        }.start()
    }

    private fun showRenderers(list: List<Renderer>) {
        renderers.clear()
        renderers.addAll(list)
        tvGroup.removeAllViews()
        for ((i, r) in renderers.withIndex()) {
            addRadio(tvGroup, r.name, i, i == 0)
        }
        tvStatusText.text = if (renderers.isEmpty()) {
            "Nem találtam tévét. Kapcsold be a tévét, ellenőrizd, hogy ugyanazon a wifin van-e, majd próbáld újra."
        } else {
            "Találatok: ${renderers.size}. Válaszd ki a tévét:"
        }
        scanButton.isEnabled = true
    }

    private fun updateUi() {
        val bRun = ScreenCastService.running
        val dRun = DlnaCastService.running
        val running = bRun || dRun
        button.text = if (running) "Leállítás" else "Indítás"

        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until dlnaQuality.childCount) dlnaQuality.getChildAt(i).isEnabled = !running
        for (i in 0 until browserQuality.childCount) browserQuality.getChildAt(i).isEnabled = !running
        for (i in 0 until tvGroup.childCount) tvGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until dlnaFpsGroup.childCount) dlnaFpsGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until browserFpsGroup.childCount) browserFpsGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until mimeGroup.childCount) mimeGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until audioGroup.childCount) audioGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until profileGroup.childCount) profileGroup.getChildAt(i).isEnabled = !running
        for (i in 0 until extGroup.childCount) extGroup.getChildAt(i).isEnabled = !running
        logView.text = DlnaCastService.logText

        dlnaBox.visibility = if (dlnaMode) View.VISIBLE else View.GONE
        browserBox.visibility = if (dlnaMode) View.GONE else View.VISIBLE

        if (dlnaMode) {
            val st = DlnaCastService.status
            statusText.text = when {
                st.isNotEmpty() -> st
                selectedRenderer() != null -> "Kész az indításra."
                else -> "Először keresd meg a tévét."
            }
        } else {
            val ip = localIpAddress()
            if (ip == null) {
                statusText.text = "Nincs wifi kapcsolat. Csatlakozz ugyanahhoz a wifi-hálózathoz, mint a tévé."
                addressText.text = ""
                backupText.text = ""
            } else {
                statusText.text = if (bRun) {
                    "Fut. A tévé böngészőjében nyisd meg ezt a címet:"
                } else {
                    "Nincs elindítva. Indítás után a tévé böngészőjében ezt a címet kell megnyitni:"
                }
                addressText.text = "http://$ip:${ScreenCastService.PORT}"
                backupText.text = "Ha a tévén nem jelenik meg a kép, próbáld ezt: http://$ip:${ScreenCastService.PORT}/p"
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun onButton() {
        if (ScreenCastService.running || DlnaCastService.running) {
            if (ScreenCastService.running) {
                startService(Intent(this, ScreenCastService::class.java).setAction(ScreenCastService.ACTION_STOP))
            }
            if (DlnaCastService.running) {
                startService(Intent(this, DlnaCastService::class.java).setAction(DlnaCastService.ACTION_STOP))
            }
            return
        }
        if (dlnaMode && selectedRenderer() == null) {
            Toast.makeText(this, "Előbb keresd meg és válaszd ki a tévét.", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            // csak a teljes képernyő választható, nincs "egy alkalmazás" opció
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        startActivityForResult(captureIntent, REQ_CAPTURE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            val i: Intent
            if (dlnaMode) {
                val r = selectedRenderer()
                if (r == null) {
                    Toast.makeText(this, "Nincs kiválasztott tévé.", Toast.LENGTH_SHORT).show()
                    return
                }
                i = Intent(this, DlnaCastService::class.java)
                    .setAction(DlnaCastService.ACTION_START)
                    .putExtra(DlnaCastService.EXTRA_CODE, resultCode)
                    .putExtra(DlnaCastService.EXTRA_DATA, data)
                    .putExtra(DlnaCastService.EXTRA_RES, dlnaRes)
                    .putExtra(DlnaCastService.EXTRA_CTRL, r.controlUrl)
                    .putExtra(DlnaCastService.EXTRA_TYPE, r.serviceType)
                    .putExtra(DlnaCastService.EXTRA_NAME, r.name)
                    .putExtra(DlnaCastService.EXTRA_MIME, mimeIdx)
                    .putExtra(DlnaCastService.EXTRA_FPS, dlnaFps)
                    .putExtra(DlnaCastService.EXTRA_AUDIO, audioMode)
                    .putExtra(DlnaCastService.EXTRA_PROFILE, profileIdx)
                    .putExtra(DlnaCastService.EXTRA_EXT, extIdx)
            } else {
                i = Intent(this, ScreenCastService::class.java)
                    .setAction(ScreenCastService.ACTION_START)
                    .putExtra(ScreenCastService.EXTRA_CODE, resultCode)
                    .putExtra(ScreenCastService.EXTRA_DATA, data)
                    .putExtra(ScreenCastService.EXTRA_SIDE, browserSide)
                    .putExtra(ScreenCastService.EXTRA_FPS, browserFps)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } else {
            Toast.makeText(this, "A képernyőfelvétel nincs engedélyezve.", Toast.LENGTH_SHORT).show()
        }
    }
}
