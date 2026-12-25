package com.rustrec

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        private const val REQ_PROJECTION = 100
        private const val REQ_NOTIF = 101
    }

    private lateinit var actionButton: Button
    private lateinit var statusText: TextView

    private val resButtons = mutableMapOf<Int, Button>()
    private val fpsButtons = mutableMapOf<Int, Button>()
    private val bitrateButtons = mutableMapOf<Int, Button>()
    private val codecButtons = mutableMapOf<Boolean, Button>()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B1120")
        window.navigationBarColor = Color.parseColor("#0B1120")

        setContentView(buildMinimalUi())
        refreshUi()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }

        handleAutoStart(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        refreshUi()
        handleAutoStart(intent)
    }

    private fun handleAutoStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true && !Prefs.isRecording(this)) {
            intent.removeExtra(EXTRA_AUTO_START)
            requestScreenCapture()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(RecordService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filter)
        }
        refreshUi()
    }

    override fun onStop() {
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    private fun buildMinimalUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(40), dp(20), dp(28))
        }

        val title = TextView(this).apply {
            text = "RustRec"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }

        val subtitle = TextView(this).apply {
            text = "Zero-Copy Async NDK Engine • Pure Rust Core"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(22))
        }

        root.addView(title)
        root.addView(subtitle)

        root.addView(sectionLabel("Resolution (Short Side)"))
        root.addView(
            optionRow(
                listOf(720 to "720p (Ultra Light)", 1080 to "1080p", 0 to "Native"),
                resButtons
            ) {
                Prefs.setShortSide(this, it)
                refreshUi()
            }
        )

        root.addView(sectionLabel("Frame Rate"))
        root.addView(
            optionRow(
                listOf(30 to "30 FPS", 60 to "60 FPS"),
                fpsButtons
            ) {
                Prefs.setFps(this, it)
                refreshUi()
            }
        )

        root.addView(sectionLabel("Target Bitrate (VBR)"))
        root.addView(
            optionRow(
                listOf(6 to "6 Mbps", 12 to "12 Mbps", 20 to "20 Mbps"),
                bitrateButtons
            ) {
                Prefs.setBitrateMbps(this, it)
                refreshUi()
            }
        )

        root.addView(sectionLabel("Hardware Encoder"))
        root.addView(
            optionRow(
                listOf(true to "HEVC (H.265)", false to "AVC (H.264)"),
                codecButtons
            ) {
                Prefs.setUseHevc(this, it)
                refreshUi()
            }
        )

        actionButton = Button(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                topMargin = dp(28)
            }
            layoutParams = lp
            setOnClickListener {
                if (Prefs.isRecording(this@MainActivity)) {
                    stopRecording()
                } else {
                    requestScreenCapture()
                }
            }
        }
        root.addView(actionButton)

        statusText = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(14), 0, 0)
        }
        root.addView(statusText)

        scroll.addView(root)
        return scroll
    }

    private fun sectionLabel(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#CBD5E1"))
        setPadding(0, dp(14), 0, dp(8))
    }

    private fun <T> optionRow(
        items: List<Pair<T, String>>,
        registry: MutableMap<T, Button>,
        onSelect: (T) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        items.forEachIndexed { idx, (value, label) ->
            val btn = Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setPadding(dp(8), dp(10), dp(8), dp(10))
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (idx > 0) lp.marginStart = dp(8)
                layoutParams = lp
                setOnClickListener { onSelect(value) }
            }
            registry[value] = btn
            row.addView(btn)
        }
        return row
    }

    private fun styleChip(btn: Button, selected: Boolean) {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (selected) {
                setColor(Color.parseColor("#1D4ED8"))
                setStroke(dp(1), Color.parseColor("#60A5FA"))
            } else {
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
        }
        btn.background = bg
        btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
    }

    private fun refreshUi() {
        val selectedRes = Prefs.getShortSide(this)
        val selectedFps = Prefs.getFps(this)
        val selectedBitrate = Prefs.getBitrateMbps(this)
        val selectedHevc = Prefs.getUseHevc(this)
        val recording = Prefs.isRecording(this)

        resButtons.forEach { (k, btn) -> styleChip(btn, k == selectedRes) }
        fpsButtons.forEach { (k, btn) -> styleChip(btn, k == selectedFps) }
        bitrateButtons.forEach { (k, btn) -> styleChip(btn, k == selectedBitrate) }
        codecButtons.forEach { (k, btn) -> styleChip(btn, k == selectedHevc) }

        val btnBg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(if (recording) Color.parseColor("#DC2626") else Color.parseColor("#10B981"))
        }
        actionButton.background = btnBg
        actionButton.text = if (recording) "Stop Recording" else "Start Recording"
        statusText.text = if (recording) {
            "Recording in isolated :rec process • Saved to Movies/RustRec"
        } else {
            "UI auto-closes on start to free RAM • Quick Settings Tile supported"
        }
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    private fun stopRecording() {
        startService(Intent(this, RecordService::class.java).setAction(RecordService.ACTION_STOP))
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION && resultCode == RESULT_OK && data != null) {
            val (w, h, dpi) = computeTargetGeometry()
            val svc = Intent(this, RecordService::class.java).apply {
                action = RecordService.ACTION_START
                putExtra(RecordService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RecordService.EXTRA_RESULT_DATA, data)
                putExtra(RecordService.EXTRA_WIDTH, w)
                putExtra(RecordService.EXTRA_HEIGHT, h)
                putExtra(RecordService.EXTRA_DPI, dpi)
                putExtra(RecordService.EXTRA_FPS, Prefs.getFps(this@MainActivity))
                putExtra(RecordService.EXTRA_BITRATE, Prefs.getBitrateMbps(this@MainActivity) * 1_000_000)
                putExtra(RecordService.EXTRA_HEVC, Prefs.getUseHevc(this@MainActivity))
            }
            startForegroundService(svc)

            // Immediately close UI task so Android reclaims UI memory, leaving only :rec (~12-18 MB)
            finishAndRemoveTask()
        }
    }

    private fun computeTargetGeometry(): Triple<Int, Int, Int> {
        val rawW: Int
        val rawH: Int
        val dpi = resources.displayMetrics.densityDpi

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels
            rawH = dm.heightPixels
        }

        val targetShort = Prefs.getShortSide(this)
        val shortSide = min(rawW, rawH)
        val scale = if (targetShort > 0 && shortSide > targetShort) {
            targetShort.toDouble() / shortSide.toDouble()
        } else {
            1.0
        }

        val outW = ((rawW * scale).roundToInt() and 15.inv()).coerceAtLeast(16)
        val outH = ((rawH * scale).roundToInt() and 15.inv()).coerceAtLeast(16)
        val outDpi = (dpi * scale).roundToInt().coerceAtLeast(120)
        return Triple(outW, outH, outDpi)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
