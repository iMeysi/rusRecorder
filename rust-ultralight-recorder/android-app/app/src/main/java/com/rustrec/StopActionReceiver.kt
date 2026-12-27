package com.rustrec

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class StopActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        RecordService.requestStop(context)
    }
}
