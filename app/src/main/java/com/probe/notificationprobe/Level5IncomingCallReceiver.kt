package com.probe.notificationprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** AlarmManager 的 Level 5 独立接收器。 */
class Level5IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val callId = intent.getStringExtra(TelecomAccountManager.EXTRA_CALL_ID) ?: return
        val name = intent.getStringExtra(TelecomAccountManager.EXTRA_CALLER_NAME) ?: "未知来电"
        val address = intent.getStringExtra(TelecomAccountManager.EXTRA_CALLER_ADDRESS) ?: "tel:unknown"
        val scheduledTime = intent.getLongExtra(TelecomAccountManager.EXTRA_SCHEDULED_TIME, 0L)
        ProbeLogStore.log("L5_RECEIVER", "callId=$callId")
        TelecomAccountManager(context).reportIncomingCall(callId, name, address, scheduledTime)
    }
}
