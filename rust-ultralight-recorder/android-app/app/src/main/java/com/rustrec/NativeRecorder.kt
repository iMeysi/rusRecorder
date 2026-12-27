package com.rustrec

import android.view.Surface

object NativeRecorder {
    init {
        System.loadLibrary("rust_screen_recorder")
    }

    external fun nativeStart(
        fd: Int,
        width: Int,
        height: Int,
        bitrate: Int,
        fps: Int,
        useHevc: Boolean,
        audioFd: Int,
        audioSampleRate: Int,
        audioChannels: Int,
        audioBitrate: Int
    ): Surface?

    external fun nativeStop(): Int
}
