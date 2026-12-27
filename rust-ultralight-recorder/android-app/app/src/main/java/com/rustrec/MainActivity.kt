package com.rustrec

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        private const val REQ_PROJECTION = 100
        private const val REQ_NOTIF = 101
        private const val REQ_SAVE_AS = 102
        private const val REQ_AUDIO_FOR_START = 103
        private const val REQ_AUDIO_TOGGLE = 104
    }

    private lateinit var actionButton: Button
    private lateinit var overlayPermButton: Button
    private lateinit var statusText: TextView
    private lateinit var videosContainer: LinearLayout
    private lateinit var videosHeader: TextView

    private val resButtons = mutableMapOf<Int, Button>()
    private val fpsButtons = mutableMapOf<Int, Button>()
    private val bitrateButtons = mutableMapOf<Int, Button>()
    private val codecButtons = mutableMapOf<Boolean, Button>()
    private val audioButtons = mutableMapOf<Boolean, Button>()
    private val floatingButtons = mutableMapOf<Boolean, Button>()

    private var pendingExportVideo: RecordedVideo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B1120")
        window.navigationBarColor = Color.parseColor("#0B1120")

        setContentView(buildMinimalUi())
        refreshUi()
        loadVideosAsync()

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
        loadVideosAsync()
        handleAutoStart(intent)
    }

    private fun handleAutoStart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true && !RecordService.isRecording.get()) {
            intent.removeExtra(EXTRA_AUTO_START)
            beginStartFlow()
        }
    }

    override fun onStart() {
        super.onStart()
        RecordService.onStateChanged = {
            runOnUiThread {
                refreshUi()
                loadVideosAsync()
            }
        }
        refreshUi()
        loadVideosAsync()
    }

    override fun onStop() {
        RecordService.onStateChanged = null
        super.onStop()
    }

    private fun buildMinimalUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(36), dp(20), dp(28))
        }

        val title = TextView(this).apply {
            text = "RustRec"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }

        val subtitle = TextView(this).apply {
            text = "Zero-Copy Video + Internal Audio • Pure Rust Core v0.7"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(16))
        }

        root.addView(title)
        root.addView(subtitle)

        root.addView(sectionLabel("Resolution (Short Side)"))
        root.addView(
            optionRow(
                listOf(720 to "720p (Light)", 1080 to "1080p", 0 to "Native"),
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

        root.addView(sectionLabel("Target Bitrate"))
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
                listOf(false to "AVC (H.264)", true to "HEVC (H.265)"),
                codecButtons
            ) {
                Prefs.setUseHevc(this, it)
                refreshUi()
            }
        )

        root.addView(sectionLabel("Internal Audio (Phone Sound Only • No Mic)"))
        root.addView(
            optionRow(
                listOf(true to "On (Internal AAC)", false to "Off (Video Only)"),
                audioButtons
            ) { enabled ->
                if (enabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    Toast.makeText(
                        this,
                        "Internal audio requires Android 10 or higher",
                        Toast.LENGTH_SHORT
                    ).show()
                    Prefs.setInternalAudio(this, false)
                } else {
                    Prefs.setInternalAudio(this, enabled)
                    if (enabled &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            REQ_AUDIO_TOGGLE
                        )
                    }
                }
                refreshUi()
            }
        )

        root.addView(sectionLabel("Floating Stop Button (On-Screen)"))
        root.addView(
            optionRow(
                listOf(true to "On (Floating)", false to "Off (Notif Only)"),
                floatingButtons
            ) { enabled ->
                Prefs.setFloatingStop(this, enabled)
                if (enabled && !Settings.canDrawOverlays(this)) {
                    openOverlaySettings()
                }
                refreshUi()
            }
        )

        overlayPermButton = Button(this).apply {
            text = "⚠ Allow Floating Stop Button (Tap to Enable)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply {
                topMargin = dp(10)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#B45309"))
            }
            setOnClickListener { openOverlaySettings() }
        }
        root.addView(overlayPermButton)

        actionButton = Button(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                topMargin = dp(20)
            }
            layoutParams = lp
            setOnClickListener {
                if (RecordService.isRecording.get()) {
                    RecordService.requestStop(this@MainActivity)
                } else {
                    beginStartFlow()
                }
            }
        }
        root.addView(actionButton)

        statusText = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(10), 0, dp(18))
        }
        root.addView(statusText)

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { bottomMargin = dp(14) }
        }
        root.addView(divider)

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        videosHeader = TextView(this).apply {
            text = "Saved Recordings"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val refreshBtn = Button(this).apply {
            text = "Refresh"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setOnClickListener { loadVideosAsync() }
        }

        headerRow.addView(videosHeader)
        headerRow.addView(refreshBtn)
        root.addView(headerRow)

        videosContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(videosContainer)

        scroll.addView(root)
        return scroll
    }

    private fun beginStartFlow() {
        val wantAudio = Prefs.getInternalAudio(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (wantAudio &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_FOR_START)
            return
        }
        requestScreenCapture()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_FOR_START) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Toast.makeText(
                    this,
                    "Audio permission not granted — recording video only",
                    Toast.LENGTH_SHORT
                ).show()
            }
            requestScreenCapture()
        } else if (requestCode == REQ_AUDIO_TOGGLE) {
            refreshUi()
        }
    }

    private fun openOverlaySettings() {
        Toast.makeText(
            this,
            "Enable 'Display over other apps' for RustRec",
            Toast.LENGTH_LONG
        ).show()
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun loadVideosAsync() {
        Thread {
            val list = VideoRepository.listVideos(this)
            runOnUiThread {
                renderVideos(list)
            }
        }.start()
    }

    private fun renderVideos(videos: List<RecordedVideo>) {
        videosContainer.removeAllViews()
        videosHeader.text = "Saved Recordings (${videos.size})"

        if (videos.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No recordings yet. Videos are auto-saved to Gallery (Movies/RustRec)."
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(dp(12), dp(18), dp(12), dp(18))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#111827"))
                }
            }
            videosContainer.addView(empty)
            return
        }

        for (video in videos) {
            videosContainer.addView(buildVideoCard(video))
        }
    }

    private fun buildVideoCard(video: RecordedVideo): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            layoutParams = lp
        }

        val nameView = TextView(this).apply {
            text = video.name
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        }

        val parts = mutableListOf<String>()
        parts.add(VideoRepository.formatSize(video.sizeBytes))
        val dur = VideoRepository.formatDuration(video.durationMs)
        if (dur.isNotEmpty()) parts.add(dur)
        val dt = VideoRepository.formatDate(video.dateAddedSec)
        if (dt.isNotEmpty()) parts.add(dt)

        val metaView = TextView(this).apply {
            text = parts.joinToString(" • ")
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(3), 0, dp(10))
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val playBtn = smallActionBtn("▶ Watch", "#2563EB") { openPlayer(video) }
        val saveBtn = smallActionBtn("Save As", "#059669") { exportVideo(video) }
        val shareBtn = smallActionBtn("Share", "#475569") { shareVideo(video) }
        val delBtn = smallActionBtn("Delete", "#991B1B") { deleteVideo(video) }

        listOf(playBtn, saveBtn, shareBtn, delBtn).forEachIndexed { idx, btn ->
            val lp = LinearLayout.LayoutParams(0, dp(36), 1f)
            if (idx > 0) lp.marginStart = dp(6)
            btn.layoutParams = lp
            actionsRow.addView(btn)
        }

        card.addView(nameView)
        card.addView(metaView)
        card.addView(actionsRow)
        return card
    }

    private fun smallActionBtn(label: String, colorHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), 0)
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor(colorHex))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun openPlayer(video: RecordedVideo) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_URI, video.uri.toString())
            putExtra(PlayerActivity.EXTRA_NAME, video.name)
        }
        startActivity(intent)
    }

    private fun exportVideo(video: RecordedVideo) {
        pendingExportVideo = video
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/mp4"
            putExtra(Intent.EXTRA_TITLE, video.name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_SAVE_AS)
    }

    private fun shareVideo(video: RecordedVideo) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, video.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "Share Video"))
    }

    private fun deleteVideo(video: RecordedVideo) {
        Thread {
            val ok = VideoRepository.deleteVideo(this, video)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (ok) "Deleted ${video.name}" else "Failed to delete",
                    Toast.LENGTH_SHORT
                ).show()
                loadVideosAsync()
            }
        }.start()
    }

    private fun sectionLabel(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#CBD5E1"))
        setPadding(0, dp(12), 0, dp(6))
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
                setPadding(dp(8), dp(9), dp(8), dp(9))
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
        val selectedAudio = Prefs.getInternalAudio(this)
        val selectedFloating = Prefs.getFloatingStop(this)
        val recording = RecordService.isRecording.get()
        val hasOverlay = Settings.canDrawOverlays(this)

        resButtons.forEach { (k, btn) -> styleChip(btn, k == selectedRes) }
        fpsButtons.forEach { (k, btn) -> styleChip(btn, k == selectedFps) }
        bitrateButtons.forEach { (k, btn) -> styleChip(btn, k == selectedBitrate) }
        codecButtons.forEach { (k, btn) -> styleChip(btn, k == selectedHevc) }
        audioButtons.forEach { (k, btn) -> styleChip(btn, k == selectedAudio) }
        floatingButtons.forEach { (k, btn) -> styleChip(btn, k == selectedFloating) }

        overlayPermButton.visibility = if (selectedFloating && !hasOverlay) View.VISIBLE else View.GONE

        val btnBg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(if (recording) Color.parseColor("#DC2626") else Color.parseColor("#10B981"))
        }
        actionButton.background = btnBg
        actionButton.text = if (recording) "■ Stop Recording" else "● Start Recording"

        val lastMsg = Prefs.getLastMessage(this)
        statusText.text = when {
            recording -> "Recording active • Tap Stop (button, overlay, or notification)"
            lastMsg.isNotEmpty() -> lastMsg
            else -> "Internal audio uses Android AudioPlaybackCapture (no microphone)"
        }
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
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
                putExtra(RecordService.EXTRA_INTERNAL_AUDIO, Prefs.getInternalAudio(this@MainActivity))
                putExtra(RecordService.EXTRA_FLOATING_STOP, Prefs.getFloatingStop(this@MainActivity))
            }
            startForegroundService(svc)
            moveTaskToBack(true)
        } else if (requestCode == REQ_SAVE_AS && resultCode == RESULT_OK) {
            val destUri = data?.data ?: return
            val src = pendingExportVideo ?: return
            pendingExportVideo = null
            Thread {
                val ok = VideoRepository.copyVideoToUri(this, src.uri, destUri)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (ok) "Saved copy of ${src.name}" else "Failed to save copy",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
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
