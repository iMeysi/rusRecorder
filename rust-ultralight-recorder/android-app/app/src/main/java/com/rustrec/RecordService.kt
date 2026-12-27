package com.rustrec

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class RecordService : Service() {

    companion object {
        const val ACTION_START = "com.rustrec.action.START"
        const val ACTION_STOP = "com.rustrec.action.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_HEVC = "use_hevc"
        const val EXTRA_FLOATING_STOP = "floating_stop"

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
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var outputName: String = "RustRec.mp4"
    private var floatingBarView: View? = null
    private var floatingStopLabel: TextView? = null
    private val stopping = AtomicBoolean(false)
    private val finishedShutdown = AtomicBoolean(false)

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

        val width = (intent.getIntExtra(EXTRA_WIDTH, 720) and 15.inv()).coerceAtLeast(16)
        val height = (intent.getIntExtra(EXTRA_HEIGHT, 1280) and 15.inv()).coerceAtLeast(16)
        val dpi = intent.getIntExtra(EXTRA_DPI, 320)
        val fps = intent.getIntExtra(EXTRA_FPS, 60)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 12_000_000)
        val useHevc = intent.getBooleanExtra(EXTRA_HEVC, false)
        val showFloatingStop = intent.getBooleanExtra(EXTRA_FLOATING_STOP, true)

        createNotificationChannels()
        val notification = buildRecordingNotification(width, height, fps)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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

        val pfd = openOutputFile()
        if (pfd == null) {
            projection.stop()
            failAndExit("Could not create MP4 file in Movies/RustRec")
            return
        }

        val surface = try {
            NativeRecorder.nativeStart(
                fd = pfd.fd,
                width = width,
                height = height,
                bitrate = bitrate,
                fps = fps,
                useHevc = useHevc
            )
        } catch (t: Throwable) {
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.stop()
            failAndExit("Rust engine error: ${t.message}")
            return
        }

        if (surface == null) {
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.stop()
            failAndExit("Hardware encoder failed to start (${width}x${height})")
            return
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
            NativeRecorder.nativeFinishStop()
            surface.release()
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.unregisterCallback(projectionCallback)
            projection.stop()
            failAndExit("VirtualDisplay error: ${t.message}")
            return
        }

        if (display == null) {
            NativeRecorder.nativeFinishStop()
            surface.release()
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.unregisterCallback(projectionCallback)
            projection.stop()
            failAndExit("VirtualDisplay returned null")
            return
        }

        mediaProjection = projection
        virtualDisplay = display
        inputSurface = surface
        outputPfd = pfd
        stopping.set(false)
        finishedShutdown.set(false)

        if (showFloatingStop && Settings.canDrawOverlays(this)) {
            attachFloatingStopButton()
        }

        Prefs.setLastMessage(this, "Recording ${width}x${height} @ ${fps}fps...")
        notifyState(true)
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

            // Left handle: drag to move without interfering with the Stop button
            val dragHandle = TextView(this).apply {
                text = "⋮⋮"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#E2E8F0"))
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(6), dp(8))
            }

            // Right button: pure click target, ALWAYS triggers Stop on single tap
            val stopLabel = TextView(this).apply {
                text = "■ STOP"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(14), dp(8))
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
                y = dp(140)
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
                        params.y = (startY + dy).coerceAtLeast(dp(24))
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
            floatingStopLabel?.text = "Saving..."
            removeFloatingStopButton()
        }

        val display = virtualDisplay
        val surface = inputSurface
        val pfd = outputPfd
        val uri = outputUri
        val file = outputFile
        val name = outputName
        val projection = mediaProjection

        virtualDisplay = null
        inputSurface = null
        outputPfd = null
        outputUri = null
        outputFile = null
        mediaProjection = null

        // Safety watchdog: even if a buggy vendor MediaCodec HAL stalls, force service shutdown in 3.5s
        mainHandler.postDelayed({
            if (finishedShutdown.compareAndSet(false, true)) {
                try { projection?.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
                try { projection?.stop() } catch (_: Throwable) {}
                try { pfd?.close() } catch (_: Throwable) {}
                finalizeOutputFile(uri)
                Prefs.setLastMessage(this@RecordService, "Saved (timeout fallback): $name")
                cleanupAndExit()
            }
        }, 3500L)

        Thread({
            var framesResult = 0
            try {
                // 1) Signal EOS while VirtualDisplay is still attached so VPU flushes cleanly
                NativeRecorder.nativeSignalEos()
                // 2) Disconnect VirtualDisplay & Java Surface before stopping/deleting codec
                try { display?.release() } catch (_: Throwable) {}
                try { surface?.release() } catch (_: Throwable) {}
                // 3) Stop codec & finalize MP4 muxer in Rust
                framesResult = NativeRecorder.nativeFinishStop()
            } catch (_: Throwable) {
                framesResult = -2
            } finally {
                try { pfd?.close() } catch (_: Throwable) {}
                try {
                    projection?.unregisterCallback(projectionCallback)
                    projection?.stop()
                } catch (_: Throwable) {}

                val playableUri: Uri? = if (framesResult > 0) {
                    finalizeOutputFile(uri)
                    uri ?: file?.let { Uri.fromFile(it) }
                } else {
                    deleteIncompleteOutput(uri, file)
                    null
                }

                val statusMsg = when {
                    framesResult > 0 -> "Saved $name ($framesResult frames)"
                    framesResult == 0 -> "Not saved: 0 frames captured (try AVC/H.264)"
                    framesResult == -1 -> "Not saved: MP4 muxer stop error"
                    else -> "Not saved: encoder error ($framesResult)"
                }

                if (finishedShutdown.compareAndSet(false, true)) {
                    mainHandler.post {
                        Prefs.setLastMessage(this@RecordService, statusMsg)
                        if (playableUri != null) {
                            showSavedNotification(playableUri, name)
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
            }
        }, "rustrec-stop").start()
    }

    private fun cleanupAndExit() {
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

    private fun openOutputFile(): ParcelFileDescriptor? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "RustRec_$stamp.mp4"
        outputName = name

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RustRec")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            outputUri = uri
            outputFile = null
            contentResolver.openFileDescriptor(uri, "rw")
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "RustRec")
            dir.mkdirs()
            val outFile = File(dir, name)
            outputFile = outFile
            outputUri = null
            ParcelFileDescriptor.open(
                outFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE
            )
        }
    }

    private fun finalizeOutputFile(uri: Uri?) {
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, values, null, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun deleteIncompleteOutput(uri: Uri?, file: File?) {
        try {
            if (uri != null) {
                contentResolver.delete(uri, null, null)
            }
            if (file != null && file.exists()) {
                file.delete()
            }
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

    private fun buildRecordingNotification(width: Int, height: Int, fps: Int): Notification {
        // Use Broadcast PendingIntent so Android 14-16 / HyperOS never blocks Stop!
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

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_rec)
            .setContentTitle("RustRec Recording")
            .setContentText("${width}x${height} @ ${fps}fps • Tap STOP to save")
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
        removeFloatingStopButton()
        if (mediaProjection != null) {
            stopRecordingAsync()
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        isRecording.set(false)
        super.onDestroy()
    }
}
