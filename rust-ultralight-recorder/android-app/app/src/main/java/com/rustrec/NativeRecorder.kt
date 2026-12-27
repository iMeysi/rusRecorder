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
        useHevc: Boolean
    ): Surface?

    external fun nativeSignalEos()

    external fun nativeFinishStop(): Int
}
