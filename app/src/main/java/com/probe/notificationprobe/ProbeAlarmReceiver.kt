package com.probe.notificationprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * AlarmManager 定时触发 → WakeLock 桥接 → 启动前台服务。
 *
 * 职责：
 * 1. 获取桥接 WakeLock（15 秒超时）
 * 2. 记录 RECEIVER_FIRED 日志（含实际延迟毫秒数）
 * 3. 对于 PROBE_LEVEL_RECEIVER_ONLY，只写日志不启动服务
 * 4. 对于其他 level，调用 startForegroundService()
 *
 * WakeLock 交接链：
 * AlarmManager 系统锁 → Receiver 桥接锁(15s) → Service 自有锁(60s)
 */
class ProbeAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "NotificationProbe"
        const val EXTRA_PROBE_LEVEL = "probe_level"
        const val EXTRA_SCHEDULED_TIME = "scheduled_time"

        const val PROBE_LEVEL_RECEIVER_ONLY = 1
        const val PROBE_LEVEL_NOTIFICATION = 2
        const val PROBE_LEVEL_AUDIO = 3
        const val PROBE_LEVEL_FULL_SCREEN = 4
    }

    override fun onReceive(context: Context, intent: Intent) {
        val receiverTime = System.currentTimeMillis()
        val scheduledTime = intent.getLongExtra(EXTRA_SCHEDULED_TIME, 0L)
        val probeLevel = intent.getIntExtra(EXTRA_PROBE_LEVEL, PROBE_LEVEL_RECEIVER_ONLY)
        val delay = if (scheduledTime > 0) receiverTime - scheduledTime else -1L

        // 获取桥接 WakeLock：保证 CPU 持续唤醒直到 Service 取得自己的锁
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val bridgeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${context.packageName}:AlarmBridge"
        )
        bridgeLock.acquire(15_000L)

        Log.i(TAG, "RECEIVER_FIRED level=$probeLevel delay=${delay}ms interactive=${pm.isInteractive} pid=${Process.myPid()}")
        ProbeLogStore.log("RECEIVER_FIRED",
            "level=$probeLevel | delay=${delay}ms | interactive=${pm.isInteractive} | pid=${Process.myPid()}")

        try {
            if (probeLevel == PROBE_LEVEL_RECEIVER_ONLY) {
                // 模式①：只写日志，验证 AlarmManager 是否准时触发
                Log.i(TAG, "RECEIVER_ONLY_DONE")
                ProbeLogStore.log("RECEIVER_ONLY_DONE", "模式① 完成：Alarm 已触发，日志已写入")
                bridgeLock.release()
                return
            }

            // 模式②③④：启动前台服务
            val serviceIntent = Intent(context, ProbeRingtoneService::class.java).apply {
                action = ProbeRingtoneService.ACTION_START_FOREGROUND
                putExtra(ProbeRingtoneService.EXTRA_PROBE_LEVEL, probeLevel)
                putExtra(ProbeRingtoneService.EXTRA_SCHEDULED_TIME, scheduledTime)
            }

            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(TAG, "RECEIVER_FIRED service start requested, bridge lock active")
            ProbeLogStore.log("RECEIVER_FIRED", "前台服务启动请求已发送（桥接锁仍持有）")

        } catch (t: Throwable) {
            Log.e(TAG, "RECEIVER_FATAL", t)
            ProbeLogStore.log("RECEIVER_FATAL", "${t.javaClass.name}: ${t.message}")
            if (bridgeLock.isHeld) bridgeLock.release()
        }
        // 注意：桥接锁不在这里释放，由 Service 取得自己的锁后自然超时释放
        // 对于 level 1 已在上面 release；对于 level 2-4 留给 Service
    }
}
