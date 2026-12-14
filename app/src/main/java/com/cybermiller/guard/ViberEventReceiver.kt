package com.cybermiller.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives `com.viber.voip.liteapi.INCOMING` explicit broadcasts from the
 * custom Viber "api" build. The manifest declares
 * android:permission="com.viber.voip.permission.LITEAPI" (signature level), so
 * only packages signed with the same key as the Viber build can deliver here —
 * i.e. Viber itself.
 *
 * Works even when GuardService is not running. ViberMonitor owns one serial
 * worker for broadcasts and polling, so concurrent broadcasts cannot overtake
 * each other and advance the dedup checkpoint past an older message.
 */
class ViberEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val json = intent.getStringExtra("json") ?: return
        ViberMonitor.handleEventJson(context.applicationContext, json)
    }
}
