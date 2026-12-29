package com.lingmou.wificam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Prefs.init(context)
        if (Prefs.autoStart) {
            runCatching { StreamService.start(context) }
        }
    }
}
