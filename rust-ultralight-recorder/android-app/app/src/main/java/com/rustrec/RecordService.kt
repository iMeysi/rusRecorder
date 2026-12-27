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
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

class RecordService : Service() {

    companion object {
        const val ACTION_START = "com.rustrec.action.START"
        const val ACTION_STOP = "com.rustrec.action.STOP"
        const val ACTION_STATE_CHANGED = "com.rustrec.action.STATE_CHANGED"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_HEVC = "use_hevc"
        const val EXTRA_FLOATING_STOP = "floating_stop"
        const val EXTRA_IS_RECORDING = "is_recording"

        private const val CHANNEL_ID = "rustrec_channel"
        private const val SAVED_CHANNEL_ID = "rustrec_saved_channel"
        private const val NOTIF_ID = 1001
        private const val SAVED_NOTIF_ID = 1002
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var outputName: String = "RustRec.mp4"
    private var floatingStopView: View? = null
    private val stopping = AtomicBoolean(false)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopRecordingAsync()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            stopSelf()
            return
        }

        val width = (intent.getIntExtra(EXTRA_WIDTH, 720) and 15.inv()).coerceAtLeast(16)
        val height = (intent.getIntExtra(EXTRA_HEIGHT, 1280) and 15.inv()).coerceAtLeast(16)
        val dpi = intent.getIntExtra(EXTRA_DPI, 320)
        val fps = intent.getIntExtra(EXTRA_FPS, 60)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 12_000_000)
        val useHevc = intent.getBooleanExtra(EXTRA_HEVC, true)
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
        val projection = mpm.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            cleanupAndExit()
            return
        }

        val pfd = openOutputFile()
        if (pfd == null) {
            projection.stop()
            cleanupAndExit()
            return
        }

        val surface = NativeRecorder.nativeStart(
            fd = pfd.fd,
            width = width,
            height = height,
            bitrate = bitrate,
            fps = fps,
            useHevc = useHevc
        )
        if (surface == null) {
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.stop()
            cleanupAndExit()
            return
        }

        projection.registerCallback(projectionCallback, mainHandler)

        val display = projection.createVirtualDisplay(
            "RustRecDisplay",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        if (display == null) {
            NativeRecorder.nativeStop()
            surface.release()
            pfd.close()
            deleteIncompleteOutput(outputUri, outputFile)
            projection.unregisterCallback(projectionCallback)
            projection.stop()
            cleanupAndExit()
            return
        }

        mediaProjection = projection
        virtualDisplay = display
        inputSurface = surface
        outputPfd = pfd
        stopping.set(false)

        if (showFloatingStop && Settings.canDrawOverlays(this)) {
            attachFloatingStopButton()
        }

        notifyState(true)
    }

    private fun attachFloatingStopButton() {
        removeFloatingStopButton()
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).roundToInt()

            val pill = TextView(this).apply {
                text = "■ STOP"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(22).toFloat()
                    setColor(Color.parseColor("#D9DC2626"))
                    setStroke(dp(1), Color.parseColor("#80FFFFFF"))
                }
                elevation = dp(6).toFloat()
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(14)
                y = dp(140)
            }

            // Draggable static pill (0% CPU when idle; single tap stops recording)
            var startX = 0
            var startY = 0
            var downRawX = 0f
            var downRawY = 0f
            var moved = false
            val slop = dp(10)

            pill.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).roundToInt()
                        val dy = (event.rawY - downRawY).roundToInt()
                        if (abs(dx) > slop || abs(dy) > slop) {
                            moved = true
                        }
                        if (moved) {
                            // Gravity.END means x is distance from right edge
                            params.x = (startX - dx).coerceAtLeast(0)
                            params.y = (startY + dy).coerceAtLeast(dp(24))
                            try {
                                wm.updateViewLayout(pill, params)
                            } catch (_: Throwable) {
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            stopRecordingAsync()
                        }
                        true
                    }
                    else -> false
                }
            }

            wm.addView(pill, params)
            floatingStopView = pill
        } catch (_: Throwable) {
            floatingStopView = null
        }
    }

    private fun removeFloatingStopButton() {
        val view = floatingStopView ?: return
        floatingStopView = null
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    private fun stopRecordingAsync() {
        if (!stopping.compareAndSet(false, true)) return

        mainHandler.post { removeFloatingStopButton() }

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

        Thread({
            var savedOk = false
            try {
                display?.release()
                savedOk = NativeRecorder.nativeStop()
            } finally {
                try { surface?.release() } catch (_: Throwable) {}
                try { pfd?.close() } catch (_: Throwable) {}

                val playableUri: Uri? = if (savedOk) {
                    finalizeOutputFile(uri)
                    uri ?: file?.let { Uri.fromFile(it) }
                } else {
                    deleteIncompleteOutput(uri, file)
                    null
                }

                try {
                    projection?.unregisterCallback(projectionCallback)
                    projection?.stop()
                } catch (_: Throwable) {}

                mainHandler.post {
                    if (playableUri != null) {
                        showSavedNotification(playableUri, name)
                        Toast.makeText(
                            this@RecordService,
                            "Saved: $name",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    cleanupAndExit()
                }
            }
        }, "rustrec-stop").start()
    }

    private fun cleanupAndExit() {
        removeFloatingStopButton()
        notifyState(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notifyState(recording: Boolean) {
        Prefs.setRecording(this, recording)
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_IS_RECORDING, recording)
        )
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
        val stopIntent = Intent(this, RecordService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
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
            "■ Stop Recording",
            stopPi
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_rec)
            .setContentTitle("RustRec Recording")
            .setContentText("${width}x${height} @ ${fps}fps • Tap Stop to finish")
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
        super.onDestroy()
    }
}
