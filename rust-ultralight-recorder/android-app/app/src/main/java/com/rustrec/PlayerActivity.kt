package com.rustrec

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import kotlin.math.roundToInt

class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_URI = "video_uri"
        const val EXTRA_NAME = "video_name"
        private const val REQ_SAVE_AS = 301
    }

    private var videoUri: Uri? = null
    private var videoName: String = "RustRec.mp4"
    private lateinit var topBar: LinearLayout
    private lateinit var videoView: VideoView
    private lateinit var errorBanner: TextView
    private var autoRotatedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val uriStr = intent.getStringExtra(EXTRA_URI)
        videoUri = uriStr?.let { Uri.parse(it) }
        videoName = intent.getStringExtra(EXTRA_NAME) ?: "RustRec.mp4"

        if (videoUri == null) {
            finish()
            return
        }

        setContentView(buildUi())

        val controller = MediaController(this)
        controller.setAnchorView(videoView)
        videoView.setMediaController(controller)
        videoView.setVideoURI(videoUri)
        videoView.setOnPreparedListener { mp ->
            errorBanner.visibility = View.GONE
            mp.isLooping = false
            // Auto-switch to landscape fullscreen if the recorded video is horizontal (e.g. game)
            if (!autoRotatedOnce && mp.videoWidth > mp.videoHeight) {
                autoRotatedOnce = true
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            videoView.start()
        }
        videoView.setOnErrorListener { _, what, extra ->
            errorBanner.text = "Built-in player error (what=$what, extra=$extra). Tap 'Open' to try system player."
            errorBanner.visibility = View.VISIBLE
            true
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val topPad = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) dp(10) else dp(36)
        topBar.setPadding(dp(10), topPad, dp(10), dp(10))
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(10), if (isLand) dp(10) else dp(36), dp(10), dp(10))
        }

        val backBtn = makeBarButton("Back", "#334155") { finish() }
        val titleView = TextView(this).apply {
            text = videoName
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val rotBtn = makeBarButton("Rotate", "#475569") { toggleRotation() }
        val extBtn = makeBarButton("Open", "#7C3AED") { openExternal() }
        val saveBtn = makeBarButton("Save", "#059669") { launchSaveAs() }
        val shareBtn = makeBarButton("Share", "#2563EB") { shareVideo() }

        listOf(rotBtn, extBtn, saveBtn, shareBtn).forEach { btn ->
            btn.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply { marginStart = dp(5) }
        }

        topBar.addView(backBtn)
        topBar.addView(titleView)
        topBar.addView(rotBtn)
        topBar.addView(extBtn)
        topBar.addView(saveBtn)
        topBar.addView(shareBtn)

        errorBanner = TextView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            gravity = Gravity.CENTER
        }

        val videoContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.BLACK)
        }

        videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        videoContainer.addView(videoView)

        root.addView(topBar)
        root.addView(errorBanner)
        root.addView(videoContainer)
        return root
    }

    private fun toggleRotation() {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLand) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun makeBarButton(label: String, colorHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(9), 0, dp(9), 0)
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            )
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(Color.parseColor(colorHex))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun openExternal() {
        val uri = videoUri ?: return
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, "Play with"))
        } catch (_: Throwable) {
            Toast.makeText(this, "No external video player found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchSaveAs() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/mp4"
            putExtra(Intent.EXTRA_TITLE, videoName)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_SAVE_AS)
    }

    private fun shareVideo() {
        val uri = videoUri ?: return
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "Share Video"))
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SAVE_AS && resultCode == RESULT_OK) {
            val destUri = data?.data ?: return
            val srcUri = videoUri ?: return
            Thread {
                val ok = VideoRepository.copyVideoToUri(this, srcUri, destUri)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        if (ok) "Video saved successfully" else "Failed to save video",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }
    }

    override fun onPause() {
        super.onPause()
        if (videoView.isPlaying) {
            videoView.pause()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
