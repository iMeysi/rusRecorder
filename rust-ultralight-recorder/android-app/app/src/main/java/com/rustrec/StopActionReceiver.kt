package com.rustrec

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Notification Stop button fires a Broadcast instead of startService(), which is exempt from
 * Android 12-16 / HyperOS background service start restrictions and stops recording instantaneously.
 */
class StopActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        RecordService.requestStop(context)
    }
}
