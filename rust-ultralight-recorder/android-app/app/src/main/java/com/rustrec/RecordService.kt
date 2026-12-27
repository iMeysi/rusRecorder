package com.rustrec

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class RecordService : Service() {

    companion object {
        const val ACTION_START = "com.rustrec.action.START"
        const val ACTION_STOP = "com.rustrec.action.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_SHORT = "target_short"
        const val EXTRA_ORIENTATION_MODE = "orientation_mode"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_HEVC = "use_hevc"
        const val EXTRA_INTERNAL_AUDIO = "internal_audio"
        const val EXTRA_FLOATING_STOP = "floating_stop"

        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHANNELS = 2
        private const val AUDIO_BITRATE = 128_000

        // Portrait launcher transition shorter than 5s is discarded when Auto flips to Landscape game
        private const val MIN_KEEP_SEGMENT_MS = 5000L

        private const val CHANNEL_ID = "rustrec_channel"
        private const val SAVED_CHANNEL_ID = "rustrec_saved_channel"
        private const val NOTIF_ID = 1001
        private const val SAVED_NOTIF_ID = 1002

        @Volatile
        var activeInstance: RecordService? = null
            private set

        val isRecording = AtomicBoolean(false)

        @Volatile
        var onStateChanged: (() -> Unit)? = null

        fun requestStop(ctx: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.stopRecordingAsync()
            } else {
                isRecording.set(false)
                try {
                    ctx.stopService(Intent(ctx, RecordService::class.java))
                } catch (_: Throwable) {
                }
                onStateChanged?.invoke()
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var tempPfd: ParcelFileDescriptor? = null
    private var tempFile: File? = null
    private var outputName: String = "RustRec.mp4"

    private var cfgTargetShort: Int = 720
    private var cfgOrientationMode: Int = Prefs.ORIENTATION_AUTO
    private var cfgFps: Int = 60
    private var cfgBitrate: Int = 12_000_000
    private var cfgUseHevc: Boolean = false
    private var activeIsLandscape: Boolean = false
    private var segmentStartMs: Long = 0L

    private var audioRecord: AudioRecord? = null
    private var audioPumpThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)
    private val audioPipeLock = Any()
    private var audioWritePfd: ParcelFileDescriptor? = null
    private var audioOutStream: FileOutputStream? = null

    private var floatingBarView: View? = null
    private var floatingStopLabel: TextView? = null
    private val stopping = AtomicBoolean(false)
    private val rotating = AtomicBoolean(false)

    private var displayListenerRegistered = false
    private var pendingRotateRunnable: Runnable? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            if (cfgOrientationMode != Prefs.ORIENTATION_AUTO) return
            if (!isRecording.get() || stopping.get()) return

            val nowLand = isDisplayLandscape()
            if (nowLand == activeIsLandscape) return

            pendingRotateRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                pendingRotateRunnable = null
                if (!isRecording.get() || stopping.get()) return@Runnable
                val confirmedLand = isDisplayLandscape()
                if (confirmedLand != activeIsLandscape) {
                    rotateRecordingAsync(confirmedLand)
                }
            }
            pendingRotateRunnable = r
            // Short debounce so transient animations do not trigger unnecessary restarts
            mainHandler.postDelayed(r, 350L)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopRecordingAsync()
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        when (intent?.action) {
            ACTION_START -> startRecording(intent)
            ACTION_STOP -> stopRecordingAsync()
        }
        return START_NOT_STICKY
    }

    private fun isDisplayLandscape(): Boolean {
        return try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
            val mode = display.mode
            val naturalLandscape = mode.physicalWidth > mode.physicalHeight
            val rot = display.rotation
            val rotated90 = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            naturalLandscape xor rotated90
        } catch (_: Throwable) {
            false
        }
    }

    private fun computeGeometry(targetShort: Int, wantLandscape: Boolean): Triple<Int, Int, Int> {
        var rawW = resources.displayMetrics.widthPixels
        var rawH = resources.displayMetrics.heightPixels
        val dpi = resources.displayMetrics.densityDpi

        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val mode = display.mode
                if (mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                    rawW = mode.physicalWidth
                    rawH = mode.physicalHeight
                }
            }
        } catch (_: Throwable) {
        }

        val shortRaw = min(rawW, rawH).coerceAtLeast(16)
        val longRaw = max(rawW, rawH).coerceAtLeast(16)
        val scale = if (targetShort > 0 && shortRaw > targetShort) {
            targetShort.toDouble() / shortRaw.toDouble()
        } else {
            1.0
        }

        val scaledShort = ((shortRaw * scale).roundToInt() and 15.inv()).coerceAtLeast(16)
        val scaledLong = ((longRaw * scale).roundToInt() and 15.inv()).coerceAtLeast(16)
        val outDpi = (dpi * scale).roundToInt().coerceAtLeast(120)

        return if (wantLandscape) {
            Triple(scaledLong, scaledShort, outDpi)
        } else {
            Triple(scaledShort, scaledLong, outDpi)
        }
    }

    private fun startRecording(intent: Intent) {
        if (mediaProjection != null) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            failAndExit("Screen capture permission was cancelled")
            return
        }

        cfgTargetShort = intent.getIntExtra(EXTRA_TARGET_SHORT, 720)
        cfgOrientationMode = intent.getIntExtra(EXTRA_ORIENTATION_MODE, Prefs.ORIENTATION_AUTO)
        cfgFps = intent.getIntExtra(EXTRA_FPS, 60)
        cfgBitrate = intent.getIntExtra(EXTRA_BITRATE, 12_000_000)
        cfgUseHevc = intent.getBooleanExtra(EXTRA_HEVC, false)
        val wantAudio = intent.getBooleanExtra(EXTRA_INTERNAL_AUDIO, true)
        val showFloatingStop = intent.getBooleanExtra(EXTRA_FLOATING_STOP, true)

        val wantLandscape = when (cfgOrientationMode) {
            Prefs.ORIENTATION_LANDSCAPE -> true
            Prefs.ORIENTATION_PORTRAIT -> false
            else -> isDisplayLandscape()
        }
        val (width, height, dpi) = computeGeometry(cfgTargetShort, wantLandscape)

        val hasAudioPerm =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val canCaptureInternalAudio =
            wantAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasAudioPerm

        createNotificationChannels()
        val notification = buildRecordingNotification(width, height, cfgFps, canCaptureInternalAudio)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && canCaptureInternalAudio) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mpm.getMediaProjection(resultCode, resultData)
        } catch (t: Throwable) {
            failAndExit("MediaProjection error: ${t.message}")
            return
        }
        if (projection == null) {
            failAndExit("MediaProjection returned null")
            return
        }

        val (localFile, pfd) = openLocalTempFile() ?: run {
            projection.stop()
            failAndExit("Could not create local temp MP4 file")
            return
        }

        var activeAudioRec: AudioRecord? = null
        var readPfd: ParcelFileDescriptor? = null
        var writePfd: ParcelFileDescriptor? = null
        var audioFdForRust = -1

        if (canCaptureInternalAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val captureCfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val audioFmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)

                val rec = AudioRecord.Builder()
                    .setAudioFormat(audioFmt)
                    .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(16384))
                    .setAudioPlaybackCaptureConfig(captureCfg)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    val pipe = ParcelFileDescriptor.createPipe()
                    readPfd = pipe[0]
                    writePfd = pipe[1]
                    activeAudioRec = rec
                    audioFdForRust = readPfd.fd
                } else {
                    rec.release()
                }
            } catch (_: Throwable) {
                try { activeAudioRec?.release() } catch (_: Throwable) {}
                try { readPfd?.close() } catch (_: Throwable) {}
                try { writePfd?.close() } catch (_: Throwable) {}
                activeAudioRec = null
                readPfd = null
                writePfd = null
                audioFdForRust = -1
            }
        }

        val surface = try {
            NativeRecorder.nativeStart(
                fd = pfd.fd,
                width = width,
                height = height,
                bitrate = cfgBitrate,
                fps = cfgFps,
                useHevc = cfgUseHevc,
                audioFd = audioFdForRust,
                audioSampleRate = AUDIO_SAMPLE_RATE,
                audioChannels = AUDIO_CHANNELS,
                audioBitrate = AUDIO_BITRATE
            )
        } catch (t: Throwable) {
            try { activeAudioRec?.release() } catch (_: Throwable) {}
            try { readPfd?.close() } catch (_: Throwable) {}
            try { writePfd?.close() } catch (_: Throwable) {}
            pfd.close()
            localFile.delete()
            projection.stop()
            failAndExit("Rust engine error: ${t.message}")
            return
        }

        try { readPfd?.close() } catch (_: Throwable) {}
        readPfd = null

        if (surface == null) {
            try { activeAudioRec?.release() } catch (_: Throwable) {}
            try { writePfd?.close() } catch (_: Throwable) {}
            pfd.close()
            localFile.delete()
            projection.stop()
            failAndExit("Hardware encoder failed to start (${width}x${height})")
            return
        }

        if (activeAudioRec != null && writePfd != null) {
            audioRecord = activeAudioRec
            setActiveAudioPipe(writePfd)
            audioRunning.set(true)
            val recRef = activeAudioRec
            val pump = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                val buf = ByteArray(4096)
                try {
                    recRef.startRecording()
                    while (audioRunning.get()) {
                        val n = recRef.read(buf, 0, buf.size)
                        if (n > 0) {
                            synchronized(audioPipeLock) {
                                try {
                                    audioOutStream?.write(buf, 0, n)
                                } catch (_: Throwable) {
                                }
                            }
                        } else if (n < 0) {
                            break
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    closeActiveAudioPipe()
                }
            }, "rustrec-aud-pump")
            audioPumpThread = pump
            pump.start()
        }

        projection.registerCallback(projectionCallback, mainHandler)

        val display = try {
            projection.createVirtualDisplay(
                "RustRecDisplay",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
        } catch (t: Throwable) {
            stopAudioCapture()
            NativeRecorder.nativeStop()
            surface.release()
            pfd.close()
            localFile.delete()
            projection.unregisterCallback(projectionCallback)
            projection.stop()
            failAndExit("VirtualDisplay error: ${t.message}")
            return
        }

        if (display == null) {
            stopAudioCapture()
            NativeRecorder.nativeStop()
            surface.release()
            pfd.close()
            localFile.delete()
            projection.unregisterCallback(projectionCallback)
            projection.stop()
            failAndExit("VirtualDisplay returned null")
            return
        }

        mediaProjection = projection
        virtualDisplay = display
        inputSurface = surface
        tempPfd = pfd
        tempFile = localFile
        activeIsLandscape = wantLandscape
        segmentStartMs = SystemClock.elapsedRealtime()
        stopping.set(false)
        rotating.set(false)

        if (cfgOrientationMode == Prefs.ORIENTATION_AUTO) {
            registerDisplayListener()
        }

        if (showFloatingStop && Settings.canDrawOverlays(this)) {
            attachFloatingStopButton()
        }

        val audioModeLabel = if (audioRecord != null) "+ Internal Audio" else "(Video Only)"
        Prefs.setLastMessage(this, "Recording ${width}x${height} @ ${cfgFps}fps $audioModeLabel...")
        notifyState(true)
    }

    /**
     * Seamlessly switches the active encoder & VirtualDisplay to Landscape (or Portrait)
     * in Auto mode when entering a horizontal game — keeping MediaProjection & AudioRecord alive.
     */
    private fun rotateRecordingAsync(newIsLandscape: Boolean) {
        if (stopping.get() || !rotating.compareAndSet(false, true)) return

        Thread({
            try {
                if (stopping.get() || mediaProjection == null || virtualDisplay == null) return@Thread

                val vd = virtualDisplay ?: return@Thread
                val oldSurface = inputSurface
                val oldPfd = tempPfd
                val oldFile = tempFile
                val oldName = outputName
                val oldElapsedMs = SystemClock.elapsedRealtime() - segmentStartMs

                // 1. Detach VirtualDisplay surface & close old audio pipe (EOF) while AudioRecord keeps running
                try { vd.setSurface(null) } catch (_: Throwable) {}
                closeActiveAudioPipe()

                // 2. Finalize old segment in Rust
                val oldFrames = try {
                    NativeRecorder.nativeStop()
                } catch (_: Throwable) {
                    0
                }
                try { oldSurface?.release() } catch (_: Throwable) {}
                try { oldPfd?.close() } catch (_: Throwable) {}

                // Keep old segment if it was a real recording (>= 5s); discard brief launcher transition
                if (oldFile != null) {
                    if (oldFrames > 0 && oldElapsedMs >= MIN_KEEP_SEGMENT_MS) {
                        val check = VideoRepository.validateLocalMp4(oldFile)
                        if (check.ok) {
                            VideoRepository.publishLocalMp4ToGallery(
                                this@RecordService,
                                oldFile,
                                oldName,
                                check.durationMs
                            )
                        }
                    }
                    try { oldFile.delete() } catch (_: Throwable) {}
                }

                if (stopping.get()) {
                    inputSurface = null
                    tempPfd = null
                    tempFile = null
                    return@Thread
                }

                // 3. Start fresh Rust encoder with the new orientation's fullscreen dimensions
                val (newW, newH, newDpi) = computeGeometry(cfgTargetShort, newIsLandscape)
                val (newFile, newPfd) = openLocalTempFile() ?: run {
                    mainHandler.post { stopRecordingAsync() }
                    return@Thread
                }

                var newReadPfd: ParcelFileDescriptor? = null
                var newWritePfd: ParcelFileDescriptor? = null
                var audioFd = -1
                if (audioRecord != null && audioRunning.get()) {
                    try {
                        val pipe = ParcelFileDescriptor.createPipe()
                        newReadPfd = pipe[0]
                        newWritePfd = pipe[1]
                        audioFd = newReadPfd.fd
                    } catch (_: Throwable) {
                        audioFd = -1
                    }
                }

                val newSurface = try {
                    NativeRecorder.nativeStart(
                        fd = newPfd.fd,
                        width = newW,
                        height = newH,
                        bitrate = cfgBitrate,
                        fps = cfgFps,
                        useHevc = cfgUseHevc,
                        audioFd = audioFd,
                        audioSampleRate = AUDIO_SAMPLE_RATE,
                        audioChannels = AUDIO_CHANNELS,
                        audioBitrate = AUDIO_BITRATE
                    )
                } catch (_: Throwable) {
                    null
                }

                try { newReadPfd?.close() } catch (_: Throwable) {}

                if (newSurface == null) {
                    try { newWritePfd?.close() } catch (_: Throwable) {}
                    try { newPfd.close() } catch (_: Throwable) {}
                    try { newFile.delete() } catch (_: Throwable) {}
                    mainHandler.post { stopRecordingAsync() }
                    return@Thread
                }

                if (newWritePfd != null) {
                    setActiveAudioPipe(newWritePfd)
                }

                // 4. Resize existing VirtualDisplay and attach new Surface (0 black bars!)
                try {
                    vd.resize(newW, newH, newDpi)
                    vd.setSurface(newSurface)
                } catch (_: Throwable) {
                    NativeRecorder.nativeStop()
                    try { newSurface.release() } catch (_: Throwable) {}
                    try { newPfd.close() } catch (_: Throwable) {}
                    try { newFile.delete() } catch (_: Throwable) {}
                    mainHandler.post { stopRecordingAsync() }
                    return@Thread
                }

                inputSurface = newSurface
                tempPfd = newPfd
                tempFile = newFile
                activeIsLandscape = newIsLandscape
                segmentStartMs = SystemClock.elapsedRealtime()

                mainHandler.post {
                    try {
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.notify(
                            NOTIF_ID,
                            buildRecordingNotification(newW, newH, cfgFps, audioRecord != null)
                        )
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                rotating.set(false)
            }
        }, "rustrec-rotate").start()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterDisplayListener() {
        pendingRotateRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRotateRunnable = null
        if (!displayListenerRegistered) return
        displayListenerRegistered = false
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
    }

    private fun setActiveAudioPipe(pfd: ParcelFileDescriptor) {
        synchronized(audioPipeLock) {
            audioWritePfd = pfd
            audioOutStream = FileOutputStream(pfd.fileDescriptor)
        }
    }

    private fun closeActiveAudioPipe() {
        val stream: FileOutputStream?
        val pfd: ParcelFileDescriptor?
        synchronized(audioPipeLock) {
            stream = audioOutStream
            pfd = audioWritePfd
            audioOutStream = null
            audioWritePfd = null
        }
        try { stream?.close() } catch (_: Throwable) {}
        try { pfd?.close() } catch (_: Throwable) {}
    }

    private fun stopAudioCapture() {
        audioRunning.set(false)
        val rec = audioRecord
        val pump = audioPumpThread

        audioRecord = null
        audioPumpThread = null

        try { rec?.stop() } catch (_: Throwable) {}
        closeActiveAudioPipe()
        try { pump?.join(300) } catch (_: Throwable) {}
        try { rec?.release() } catch (_: Throwable) {}
    }

    private fun openLocalTempFile(): Pair<File, ParcelFileDescriptor>? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        outputName = "RustRec_$stamp.mp4"
        return try {
            val file = File(cacheDir, "rec_active_${stamp}_${System.nanoTime() and 0xFFFF}.mp4")
            if (file.exists()) file.delete()
            val pfd = ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_TRUNCATE
            )
            file to pfd
        } catch (_: Throwable) {
            null
        }
    }

    private fun failAndExit(reason: String) {
        Prefs.setLastMessage(this, reason)
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        cleanupAndExit()
    }

    private fun attachFloatingStopButton() {
        removeFloatingStopButton()
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).roundToInt()

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.parseColor("#E6DC2626"))
                    setStroke(dp(1), Color.parseColor("#99FFFFFF"))
                }
                elevation = dp(6).toFloat()
            }

            val dragHandle = TextView(this).apply {
                text = "⋮⋮"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#E2E8F0"))
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(10), dp(6), dp(10))
            }

            val stopLabel = TextView(this).apply {
                text = "■ STOP"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(16), dp(10))
                isClickable = true
                setOnClickListener {
                    text = "Saving..."
                    stopRecordingAsync()
                }
            }
            floatingStopLabel = stopLabel

            container.addView(dragHandle)
            container.addView(stopLabel)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(48)
            }

            var startX = 0
            var startY = 0
            var downRawX = 0f
            var downRawY = 0f

            dragHandle.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).roundToInt()
                        val dy = (event.rawY - downRawY).roundToInt()
                        params.x = (startX - dx).coerceAtLeast(0)
                        params.y = (startY + dy).coerceAtLeast(dp(16))
                        try {
                            wm.updateViewLayout(container, params)
                        } catch (_: Throwable) {
                        }
                        true
                    }
                    else -> true
                }
            }

            wm.addView(container, params)
            floatingBarView = container
        } catch (_: Throwable) {
            floatingBarView = null
            floatingStopLabel = null
        }
    }

    private fun removeFloatingStopButton() {
        val view = floatingBarView ?: return
        floatingBarView = null
        floatingStopLabel = null
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    fun stopRecordingAsync() {
        if (!stopping.compareAndSet(false, true)) return

        mainHandler.post {
            unregisterDisplayListener()
            floatingStopLabel?.text = "Saving..."
            removeFloatingStopButton()
        }

        Thread({
            // If an Auto-rotation swap is mid-flight, wait briefly for it to settle cleanly
            val waitStart = SystemClock.elapsedRealtime()
            while (rotating.get() && SystemClock.elapsedRealtime() - waitStart < 1500L) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    break
                }
            }

            val display = virtualDisplay
            val surface = inputSurface
            val pfd = tempPfd
            val localFile = tempFile
            val name = outputName
            val projection = mediaProjection

            virtualDisplay = null
            inputSurface = null
            tempPfd = null
            tempFile = null
            mediaProjection = null

            var framesResult = 0
            try {
                stopAudioCapture()
                try { display?.release() } catch (_: Throwable) {}
                framesResult = NativeRecorder.nativeStop()
            } catch (_: Throwable) {
                framesResult = -2
            } finally {
                try { surface?.release() } catch (_: Throwable) {}
                try { pfd?.close() } catch (_: Throwable) {}
                try {
                    projection?.unregisterCallback(projectionCallback)
                    projection?.stop()
                } catch (_: Throwable) {}

                var publishedUri: Uri? = null
                val statusMsg: String

                if (framesResult > 0 && localFile != null) {
                    val check = VideoRepository.validateLocalMp4(localFile)
                    if (check.ok) {
                        publishedUri = VideoRepository.publishLocalMp4ToGallery(
                            this@RecordService,
                            localFile,
                            name,
                            check.durationMs
                        )
                        statusMsg = if (publishedUri != null) {
                            "Saved $name (${check.detail}, $framesResult frames)"
                        } else {
                            "Recorded OK (${check.detail}) but Gallery copy failed"
                        }
                    } else {
                        statusMsg = "Invalid MP4 ($framesResult frames): ${check.detail}"
                    }
                } else {
                    statusMsg = when {
                        framesResult == 0 -> "Not saved: 0 frames captured"
                        framesResult == -1 -> "Not saved: MP4 muxer stop failed"
                        else -> "Not saved: encoder error ($framesResult)"
                    }
                }

                try { localFile?.delete() } catch (_: Throwable) {}

                mainHandler.post {
                    Prefs.setLastMessage(this@RecordService, statusMsg)
                    if (publishedUri != null) {
                        showSavedNotification(publishedUri, name)
                        Toast.makeText(
                            this@RecordService,
                            "Saved: $name",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@RecordService,
                            statusMsg,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    cleanupAndExit()
                }
            }
        }, "rustrec-stop").start()
    }

    private fun cleanupAndExit() {
        unregisterDisplayListener()
        removeFloatingStopButton()
        notifyState(false)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun notifyState(recording: Boolean) {
        isRecording.set(recording)
        mainHandler.post {
            onStateChanged?.invoke()
        }
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, RecordTileService::class.java)
            )
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val recChannel = NotificationChannel(
            CHANNEL_ID,
            "Screen Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(recChannel)

        val savedChannel = NotificationChannel(
            SAVED_CHANNEL_ID,
            "Saved Recordings",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(savedChannel)
    }

    private fun buildRecordingNotification(
        width: Int,
        height: Int,
        fps: Int,
        withAudio: Boolean
    ): Notification {
        val stopIntent = Intent(this, StopActionReceiver::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getBroadcast(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openAppPi = PendingIntent.getActivity(
            this,
            2,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            null,
            "■ STOP",
            stopPi
        ).build()

        val audioStr = if (withAudio) " + Internal Audio" else ""
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_rec)
            .setContentTitle("RustRec Recording")
            .setContentText("${width}x${height} @ ${fps}fps$audioStr • Tap STOP")
            .setContentIntent(openAppPi)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    private fun showSavedNotification(uri: Uri, name: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val watchIntent = Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_URI, uri.toString())
                putExtra(PlayerActivity.EXTRA_NAME, name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val watchPi = PendingIntent.getActivity(
                this,
                3,
                watchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = Notification.Builder(this, SAVED_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_rec)
                .setContentTitle("Recording Saved")
                .setContentText("$name • Tap to watch or save")
                .setContentIntent(watchPi)
                .setAutoCancel(true)
                .build()

            nm.notify(SAVED_NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        unregisterDisplayListener()
        removeFloatingStopButton()
        if (mediaProjection != null) {
            stopRecordingAsync()
        } else {
            stopAudioCapture()
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        isRecording.set(false)
        super.onDestroy()
    }
}
