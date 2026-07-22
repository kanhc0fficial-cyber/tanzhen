package com.probe.notificationprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * AlarmManager 定时触发 → 启动前台铃声服务。
 *
 * Receiver 只做一件事：启动前台服务。
 * 由前台服务负责：铃声播放、震动、PARTIAL_WAKE_LOCK、发通知+fullScreenIntent。
 *
 * Android 允许由精确定时器触发的后台启动前台服务，这是明确的例外之一。
 */
class ProbeAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "NotificationProbe"
        const val EXTRA_PROBE_TYPE = "probe_type"
        const val EXTRA_SCHEDULED_TIME = "scheduled_time"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val receiverTime = System.currentTimeMillis()
        val scheduledTime = intent.getLongExtra(EXTRA_SCHEDULED_TIME, 0L)
        val probeType = intent.getStringExtra(EXTRA_PROBE_TYPE)
            ?: NotificationProbeManager.PROBE_TYPE_ALARM_FULL

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

        Log.i(TAG, "RECEIVER_FIRED probeType=$probeType interactive=${pm.isInteractive}")
        ProbeLogStore.log("RECEIVER_FIRED", "probeType=$probeType | interactive=${pm.isInteractive} | delay=${receiverTime - scheduledTime}ms")

        // Receiver 只做一件事：启动前台服务
        val serviceIntent = Intent(context, ProbeRingtoneService::class.java).apply {
            action = ProbeRingtoneService.ACTION_START_FOREGROUND
            putExtra(ProbeRingtoneService.EXTRA_PROBE_TYPE, probeType)
        }

        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(TAG, "RECEIVER_FIRED service start requested")
            ProbeLogStore.log("RECEIVER_FIRED", "前台服务启动请求已发送")
        } catch (e: Exception) {
            Log.e(TAG, "RECEIVER_FIRED failed to start service", e)
            ProbeLogStore.log("RECEIVER_FIRED", "❌ 启动前台服务失败: ${e.message}")
        }
    }
}
