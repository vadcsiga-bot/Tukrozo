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
    private lateinit var button: Button
    private lateinit var qualityGroup: RadioGroup
    private var maxSide = 960

    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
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

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(24), dp(32), dp(24), dp(24))
        root.setBackgroundColor(Color.parseColor("#121212"))

        val title = TextView(this)
        title.text = "TV Tükör"
        title.textSize = 30f
        title.setTextColor(Color.WHITE)
        title.setTypeface(null, Typeface.BOLD)
        root.addView(title, lp(0))

        statusText = TextView(this)
        statusText.textSize = 16f
        statusText.setTextColor(Color.parseColor("#CCCCCC"))
        root.addView(statusText, lp(16))

        addressText = TextView(this)
        addressText.textSize = 24f
        addressText.setTextColor(Color.parseColor("#64B5F6"))
        addressText.setTypeface(null, Typeface.BOLD)
        addressText.setTextIsSelectable(true)
        root.addView(addressText, lp(8))

        backupText = TextView(this)
        backupText.textSize = 14f
        backupText.setTextColor(Color.parseColor("#999999"))
        root.addView(backupText, lp(8))

        val qualityLabel = TextView(this)
        qualityLabel.text = "Minőség"
        qualityLabel.textSize = 16f
        qualityLabel.setTextColor(Color.WHITE)
        root.addView(qualityLabel, lp(28))

        qualityGroup = RadioGroup(this)
        val options = listOf(
            Pair("Villám – leggyorsabb, durvább kép", 640),
            Pair("Gyors (ajánlott)", 960),
            Pair("Kiegyensúlyozott", 1280),
            Pair("Éles – nagyobb terhelés", 1600)
        )
        for (o in options) {
            val rb = RadioButton(this)
            rb.id = View.generateViewId()
            rb.text = o.first
            rb.tag = o.second
            rb.setTextColor(Color.WHITE)
            qualityGroup.addView(rb)
            if (o.second == maxSide) rb.isChecked = true
        }
        qualityGroup.setOnCheckedChangeListener { g, id ->
            val rb = g.findViewById<RadioButton>(id)
            if (rb != null) maxSide = rb.tag as Int
        }
        root.addView(qualityGroup, lp(4))

        button = Button(this)
        button.textSize = 18f
        button.setOnClickListener { onButton() }
        root.addView(button, lp(28))

        val tip = TextView(this)
        tip.text = "Tipp: videóhoz és játékhoz fordítsd fekvő helyzetbe a telefont, így kitölti a tévé képernyőjét. Mindig a teljes képernyő kerül megosztásra."
        tip.textSize = 13f
        tip.setTextColor(Color.parseColor("#999999"))
        root.addView(tip, lp(20))

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun updateUi() {
        val running = ScreenCastService.running
        val ip = localIpAddress()
        button.text = if (running) "Leállítás" else "Indítás"
        for (i in 0 until qualityGroup.childCount) {
            qualityGroup.getChildAt(i).isEnabled = !running
        }
        if (ip == null) {
            statusText.text = "Nincs wifi kapcsolat. Csatlakozz ugyanahhoz a wifi-hálózathoz, mint a tévé."
            addressText.text = ""
            backupText.text = ""
        } else {
            statusText.text = if (running) {
                "Fut. A tévé böngészőjében nyisd meg ezt a címet:"
            } else {
                "Nincs elindítva. Indítás után a tévé böngészőjében ezt a címet kell megnyitni:"
            }
            addressText.text = "http://$ip:${ScreenCastService.PORT}"
            backupText.text = "Ha a tévén nem jelenik meg a kép, próbáld ezt: http://$ip:${ScreenCastService.PORT}/p"
        }
    }

    @Suppress("DEPRECATION")
    private fun onButton() {
        if (ScreenCastService.running) {
            startService(Intent(this, ScreenCastService::class.java).setAction(ScreenCastService.ACTION_STOP))
        } else {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                // csak a teljes képernyő választható, nincs "egy alkalmazás" opció
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpm.createScreenCaptureIntent()
            }
            startActivityForResult(captureIntent, REQ_CAPTURE)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ScreenCastService::class.java)
                .setAction(ScreenCastService.ACTION_START)
                .putExtra(ScreenCastService.EXTRA_CODE, resultCode)
                .putExtra(ScreenCastService.EXTRA_DATA, data)
                .putExtra(ScreenCastService.EXTRA_SIDE, maxSide)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } else {
            Toast.makeText(this, "A képernyőfelvétel nincs engedélyezve.", Toast.LENGTH_SHORT).show()
        }
    }
}
