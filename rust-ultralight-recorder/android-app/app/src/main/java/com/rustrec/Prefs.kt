package com.rustrec

import android.content.Context
import android.os.Process
import java.io.File

object Prefs {
    private const val NAME = "rustrec_cfg"
    private const val KEY_SHORT_SIDE = "short_side"
    private const val KEY_FPS = "fps"
    private const val KEY_BITRATE_MBPS = "bitrate_mbps"
    private const val KEY_HEVC = "use_hevc"
    private const val KEY_FLOATING_STOP = "floating_stop"
    private const val PID_FILE = "rec.pid"

    fun getShortSide(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_SHORT_SIDE, 720)

    fun setShortSide(ctx: Context, value: Int) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_SHORT_SIDE, value).apply()
    }

    fun getFps(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_FPS, 60)

    fun setFps(ctx: Context, value: Int) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_FPS, value).apply()
    }

    fun getBitrateMbps(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_BITRATE_MBPS, 12)

    fun setBitrateMbps(ctx: Context, value: Int) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_BITRATE_MBPS, value).apply()
    }

    fun getUseHevc(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_HEVC, true)

    fun setUseHevc(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_HEVC, value).apply()
    }

    fun getFloatingStop(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_FLOATING_STOP, true)

    fun setFloatingStop(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_FLOATING_STOP, value).apply()
    }

    // Cross-process safe recording state via PID marker in app cacheDir (works across UI & :rec)
    fun setRecording(ctx: Context, active: Boolean) {
        val marker = File(ctx.cacheDir, PID_FILE)
        try {
            if (active) {
                marker.writeText(Process.myPid().toString())
            } else if (marker.exists()) {
                marker.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun isRecording(ctx: Context): Boolean {
        val marker = File(ctx.cacheDir, PID_FILE)
        if (!marker.exists()) return false
        return try {
            val pid = marker.readText().trim().toIntOrNull() ?: 0
            if (pid > 0 && File("/proc/$pid").exists()) {
                true
            } else {
                marker.delete()
                false
            }
        } catch (_: Throwable) {
            false
        }
    }
}
