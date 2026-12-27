package com.rustrec

import android.content.Context

object Prefs {
    const val ORIENTATION_AUTO = 0
    const val ORIENTATION_LANDSCAPE = 1
    const val ORIENTATION_PORTRAIT = 2

    private const val NAME = "rustrec_cfg"
    private const val KEY_SHORT_SIDE = "short_side"
    private const val KEY_FPS = "fps"
    private const val KEY_BITRATE_MBPS = "bitrate_mbps"
    private const val KEY_HEVC = "use_hevc"
    private const val KEY_ORIENTATION = "orientation_mode"
    private const val KEY_INTERNAL_AUDIO = "internal_audio"
    private const val KEY_FLOATING_STOP = "floating_stop"
    private const val KEY_LAST_MSG = "last_msg"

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
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_HEVC, false)

    fun setUseHevc(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_HEVC, value).apply()
    }

    fun getOrientationMode(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_ORIENTATION, ORIENTATION_AUTO)

    fun setOrientationMode(ctx: Context, mode: Int) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_ORIENTATION, mode).apply()
    }

    fun getInternalAudio(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_INTERNAL_AUDIO, true)

    fun setInternalAudio(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_INTERNAL_AUDIO, value).apply()
    }

    fun getFloatingStop(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_FLOATING_STOP, true)

    fun setFloatingStop(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_FLOATING_STOP, value).apply()
    }

    fun getLastMessage(ctx: Context): String =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(KEY_LAST_MSG, "") ?: ""

    fun setLastMessage(ctx: Context, msg: String) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(KEY_LAST_MSG, msg).apply()
    }
}
