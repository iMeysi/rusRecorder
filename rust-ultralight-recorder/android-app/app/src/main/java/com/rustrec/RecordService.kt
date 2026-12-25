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
import android.service.quicksettings.TileService
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
        const val EXTRA_IS_RECORDING = "is_recording"

        private const val CHANNEL_ID = "rustrec_channel"
        private const val NOTIF_ID = 1001
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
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

        createNotificationChannel()
        val notification = buildNotification(width, height, fps)

        // Android 14+ requires startForeground with mediaProjection type BEFORE getMediaProjection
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
            projection.stop()
            cleanupAndExit()
            return
        }

        // Android 14+ requires registering a callback BEFORE createVirtualDisplay
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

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

        notifyState(true)
    }

    private fun stopRecordingAsync() {
        if (!stopping.compareAndSet(false, true)) return

        val display = virtualDisplay
        val surface = inputSurface
        val pfd = outputPfd
        val uri = outputUri
        val projection = mediaProjection

        virtualDisplay = null
        inputSurface = null
        outputPfd = null
        outputUri = null
        mediaProjection = null

        // Run nativeStop off the main thread so the looper never stalls while flushing EOS
        Thread({
            try {
                display?.release()
                NativeRecorder.nativeStop()
            } finally {
                try { surface?.release() } catch (_: Throwable) {}
                try { pfd?.close() } catch (_: Throwable) {}
                finalizeOutputFile(uri)
                try {
                    projection?.unregisterCallback(projectionCallback)
                    projection?.stop()
                } catch (_: Throwable) {}

                Handler(Looper.getMainLooper()).post {
                    cleanupAndExit()
                }
            }
        }, "rustrec-stop").start()
    }

    private fun cleanupAndExit() {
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
            contentResolver.openFileDescriptor(uri, "rw")
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "RustRec")
            dir.mkdirs()
            val outFile = File(dir, name)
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

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Screen Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(width: Int, height: Int, fps: Int): Notification {
        val stopIntent = Intent(this, RecordService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            null,
            "Stop",
            stopPi
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_rec)
            .setContentTitle("RustRec Active")
            .setContentText("${width}x${height} @ ${fps}fps (Zero-Copy)")
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    override fun onDestroy() {
        if (mediaProjection != null) {
            stopRecordingAsync()
        }
        super.onDestroy()
    }
}
