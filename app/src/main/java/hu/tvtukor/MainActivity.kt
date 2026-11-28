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
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        // módok
        const val M_TS = 0        // DLNA – folyamatos TS
        const val M_DLNA_HLS = 1  // DLNA – HLS
        const val M_BROWSER_HLS = 2 // böngésző – videó (HLS)
        const val M_JPEG = 3      // böngésző – képek (JPEG)
    }

    private val REQ_CAPTURE = 100
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var statusText: TextView
    private lateinit var addressText: TextView
    private lateinit var backupText: TextView
    private lateinit var tvStatusText: TextView
    private lateinit var logView: TextView
    private lateinit var button: Button
    private lateinit var scanButton: Button
    private lateinit var autoCheck: CheckBox
    private lateinit var modeGroup: RadioGroup
    private lateinit var tvGroup: RadioGroup
    private lateinit var tvBox: LinearLayout
    private lateinit var videoBox: LinearLayout
    private lateinit var tsBox: LinearLayout
    private lateinit var jpegBox: LinearLayout
    private lateinit var logBox: LinearLayout
    private val allGroups = ArrayList<RadioGroup>()

    private var mode = M_JPEG
    private var jpegSide = 960
    private var jpegFps = 15
    private var videoRes = 720
    private var videoFps = 30
    private var audioMode = 0
    private var profileIdx = 0
    private var mimeIdx = 0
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

    /** Címke + választó csoport egy dobozba. */
    private fun addChoice(
        box: LinearLayout, title: String,
        options: List<Triple<String, Int, Boolean>>, onChange: (Int) -> Unit
    ) {
        box.addView(label(title, 16f, "#FFFFFF"), lp(20))
        val g = RadioGroup(this)
        for (o in options) addRadio(g, o.first, o.second, o.third)
        g.setOnCheckedChangeListener { grp, id ->
            val rb = grp.findViewById<RadioButton>(id)
            if (rb != null) onChange(rb.tag as Int)
        }
        box.addView(g, lp(4))
        allGroups.add(g)
    }

    private fun newBox(): LinearLayout {
        val b = LinearLayout(this)
        b.orientation = LinearLayout.VERTICAL
        return b
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(24), dp(32), dp(24), dp(24))
        root.setBackgroundColor(Color.parseColor("#121212"))

        root.addView(label("TV Tükör", 30f, "#FFFFFF", true), lp(0))

        // ---- mód ----
        root.addView(label("Mód", 16f, "#FFFFFF"), lp(20))
        modeGroup = RadioGroup(this)
        addRadio(modeGroup, "Böngésző – képek, automatikus sebesség (ajánlott)", M_JPEG, true)
        addRadio(modeGroup, "Böngésző – videó (HLS)", M_BROWSER_HLS, false)
        addRadio(modeGroup, "DLNA – HLS", M_DLNA_HLS, false)
        addRadio(modeGroup, "DLNA – folyamatos videó (TS)", M_TS, false)
        modeGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) mode = rb.tag as Int
            updateUi()
        }
        root.addView(modeGroup, lp(4))
        allGroups.add(modeGroup)

        statusText = label("", 16f, "#CCCCCC")
        root.addView(statusText, lp(16))

        // ---- DLNA tévé-választó (TS és DLNA-HLS) ----
        tvBox = newBox()
        scanButton = Button(this)
        scanButton.text = "Tévé keresése"
        scanButton.setOnClickListener { scanTvs() }
        tvBox.addView(scanButton, lp(8))
        tvStatusText = label("Nyomd meg a Tévé keresése gombot (a tévé legyen bekapcsolva).", 14f, "#999999")
        tvBox.addView(tvStatusText, lp(8))
        tvGroup = RadioGroup(this)
        tvBox.addView(tvGroup, lp(4))
        allGroups.add(tvGroup)
        root.addView(tvBox, lp(0))

        // ---- videós módok közös beállításai ----
        videoBox = newBox()
        addChoice(videoBox, "Képméret", listOf(
            Triple("Alap – 720p (ajánlott)", 720, true),
            Triple("Éles – 1080p", 1080, false),
            Triple("Gyors – 540p (gyenge wifihez)", 540, false)
        )) { videoRes = it }
        addChoice(videoBox, "Képkockaszám (fps)", listOf(
            Triple("15 fps", 15, false),
            Triple("24 fps", 24, false),
            Triple("30 fps (ajánlott)", 30, true),
            Triple("60 fps", 60, false)
        )) { videoFps = it }
        addChoice(videoBox, "Hang", listOf(
            Triple("Nincs hang (csak kép)", 0, true),
            Triple("AAC, 48 kHz", 1, false),
            Triple("AAC, 44,1 kHz", 2, false),
            Triple("AAC-LATM, 48 kHz (DVB-s tévékhez)", 3, false)
        )) { audioMode = it }
        addChoice(videoBox, "Videóprofil", listOf(
            Triple("Baseline (legbiztosabb)", 0, true),
            Triple("Main", 1, false),
            Triple("High", 2, false)
        )) { profileIdx = it }
        root.addView(videoBox, lp(0))

        // ---- csak a folyamatos TS-hez ----
        tsBox = newBox()
        addChoice(tsBox, "Adatfolyam típusa (ha a tévé nem indítja, próbáld sorban)", listOf(
            Triple("1. Alap (video/mpeg)", 0, true),
            Triple("2. Alternatív (mpeg-tts)", 1, false),
            Triple("3. Alternatív (mp2t)", 2, false)
        )) { mimeIdx = it }
        addChoice(tsBox, "Fájlnév kiterjesztése", listOf(
            Triple(".ts", 0, true),
            Triple(".mpg", 1, false),
            Triple(".m2ts", 2, false)
        )) { extIdx = it }
        root.addView(tsBox, lp(0))

        // ---- böngészős képes mód ----
        jpegBox = newBox()
        addressText = label("", 24f, "#64B5F6", true)
        addressText.setTextIsSelectable(true)
        jpegBox.addView(addressText, lp(8))
        backupText = label("", 14f, "#999999")
        jpegBox.addView(backupText, lp(8))
        addChoice(jpegBox, "Legjobb minőség", listOf(
            Triple("Villám – durvább kép", 640, false),
            Triple("Gyors (ajánlott)", 960, true),
            Triple("Kiegyensúlyozott", 1280, false),
            Triple("Éles", 1600, false),
            Triple("Full HD – 1920", 1920, false)
        )) { jpegSide = it }
        addChoice(jpegBox, "Célzott képkockaszám (fps)", listOf(
            Triple("5 fps", 5, false),
            Triple("10 fps", 10, false),
            Triple("15 fps", 15, true),
            Triple("20 fps", 20, false),
            Triple("30 fps", 30, false)
        )) { jpegFps = it }
        autoCheck = CheckBox(this)
        autoCheck.text = "Automatikus sebesség: a minőséget a tévé tempójához igazítja, így nincs csúszás"
        autoCheck.setTextColor(Color.WHITE)
        autoCheck.isChecked = true
        jpegBox.addView(autoCheck, lp(16))
        root.addView(jpegBox, lp(0))

        // ---- napló ----
        logBox = newBox()
        logView = label("", 12f, "#888888")
        logView.typeface = Typeface.MONOSPACE
        logView.setTextIsSelectable(true)
        logBox.addView(logView, lp(20))
        root.addView(logBox, lp(0))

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
        return renderers.getOrNull(rb.tag as Int)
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
        for ((i, r) in renderers.withIndex()) addRadio(tvGroup, r.name, i, i == 0)
        tvStatusText.text = if (renderers.isEmpty()) {
            "Nem találtam tévét. Kapcsold be a tévét, ellenőrizd, hogy ugyanazon a wifin van-e, majd próbáld újra."
        } else {
            "Találatok: ${renderers.size}. Válaszd ki a tévét:"
        }
        scanButton.isEnabled = true
    }

    private fun setEnabledAll(enabled: Boolean) {
        for (g in allGroups) for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = enabled
        autoCheck.isEnabled = enabled
    }

    private fun vis(v: View, show: Boolean) {
        v.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun updateUi() {
        val bRun = ScreenCastService.running
        val dRun = DlnaCastService.running
        val running = bRun || dRun
        button.text = if (running) "Leállítás" else "Indítás"
        setEnabledAll(!running)

        val needTv = mode == M_TS || mode == M_DLNA_HLS
        vis(tvBox, needTv)
        vis(videoBox, mode != M_JPEG)
        vis(tsBox, mode == M_TS)
        vis(jpegBox, mode == M_JPEG)
        vis(logBox, mode != M_JPEG)
        logView.text = DlnaCastService.logText

        if (mode == M_JPEG) {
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
                backupText.text = "Régi módszer (folyamatos kép), ha az előző nem megy: http://$ip:${ScreenCastService.PORT}/m"
            }
        } else {
            val st = DlnaCastService.status
            statusText.text = when {
                st.isNotEmpty() -> st
                mode == M_BROWSER_HLS -> "Indítás után a tévé böngészőjében nyisd meg a megjelenő címet."
                selectedRenderer() != null -> "Kész az indításra."
                else -> "Először keresd meg a tévét."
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
        if ((mode == M_TS || mode == M_DLNA_HLS) && selectedRenderer() == null) {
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
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "A képernyőfelvétel nincs engedélyezve.", Toast.LENGTH_SHORT).show()
            return
        }
        val i: Intent
        if (mode == M_JPEG) {
            i = Intent(this, ScreenCastService::class.java)
                .setAction(ScreenCastService.ACTION_START)
                .putExtra(ScreenCastService.EXTRA_CODE, resultCode)
                .putExtra(ScreenCastService.EXTRA_DATA, data)
                .putExtra(ScreenCastService.EXTRA_SIDE, jpegSide)
                .putExtra(ScreenCastService.EXTRA_FPS, jpegFps)
                .putExtra(ScreenCastService.EXTRA_AUTO, autoCheck.isChecked)
        } else {
            val r = if (mode == M_BROWSER_HLS) null else selectedRenderer()
            if (mode != M_BROWSER_HLS && r == null) {
                Toast.makeText(this, "Nincs kiválasztott tévé.", Toast.LENGTH_SHORT).show()
                return
            }
            i = Intent(this, DlnaCastService::class.java)
                .setAction(DlnaCastService.ACTION_START)
                .putExtra(DlnaCastService.EXTRA_CODE, resultCode)
                .putExtra(DlnaCastService.EXTRA_DATA, data)
                .putExtra(DlnaCastService.EXTRA_RES, videoRes)
                .putExtra(DlnaCastService.EXTRA_FPS, videoFps)
                .putExtra(DlnaCastService.EXTRA_AUDIO, audioMode)
                .putExtra(DlnaCastService.EXTRA_PROFILE, profileIdx)
                .putExtra(DlnaCastService.EXTRA_EXT, extIdx)
                .putExtra(DlnaCastService.EXTRA_MIME, mimeIdx)
                .putExtra(DlnaCastService.EXTRA_PLAY, if (mode == M_TS) 0 else if (mode == M_DLNA_HLS) 1 else 2)
                .putExtra(DlnaCastService.EXTRA_NAME, r?.name ?: "böngésző")
            if (r != null) {
                i.putExtra(DlnaCastService.EXTRA_CTRL, r.controlUrl)
                    .putExtra(DlnaCastService.EXTRA_TYPE, r.serviceType)
            }
        }
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }
}
