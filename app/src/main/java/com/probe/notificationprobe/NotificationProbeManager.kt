package com.probe.notificationprobe

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * 通知探针管理器 —— 四种测试模式。
 *
 * 四层隔离测试（通过 AlarmManager 延时 30s 触发）：
 * - Level 1：Receiver 只写日志，不启动服务
 * - Level 2：Receiver → Service，只发通知
 * - Level 3：Receiver → Service + ToneGenerator 音频
 * - Level 4：Receiver → Service + 音频 + 震动 + fullScreenIntent
 *
 * 流程：AlarmManager → ProbeAlarmReceiver → ProbeRingtoneService
 */
class NotificationProbeManager(private val context: Context) {

    companion object {
        private const val TAG = "NotificationProbe"

        const val CHANNEL_HIGH = "channel_high"
        const val CHANNEL_CALL = "channel_call"
        const val CHANNEL_ALARM = "channel_alarm"

        private const val RC_ALARM_L1 = 2001
        private const val RC_ALARM_L2 = 2002
        private const val RC_ALARM_L3 = 2003
        private const val RC_ALARM_L4 = 2004
        private const val RC_SHOW_ALARM = 2005

        private const val DEFAULT_DELAY_MS = 30_000L
    }

    init {
        createNotificationChannels()
    }

    // ========================== 通知渠道创建 ==========================

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // 高优先级渠道（Level 2+）
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_HIGH, "探针通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "高优先级通知（响铃、震动）"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )

        // 来电渠道（Level 4 fullScreenIntent）
        val callSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CALL, "来电通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "来电式全屏通知（fullScreenIntent）"
                setSound(
                    callSound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )

        // 闹钟渠道
        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALARM, "闹钟通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "闹钟式全屏通知"
                setSound(
                    alarmSound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    // ========================== 四层调度 ==========================

    /**
     * 调度指定 level 的探针测试。
     *
     * @param level 1-4，对应四层隔离测试
     * @param delayMillis 延时毫秒数（默认 30s）
     */
    fun scheduleProbe(level: Int, delayMillis: Long = DEFAULT_DELAY_MS) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val scheduledTime = System.currentTimeMillis() + delayMillis

        // 取消同 level 的旧定时器
        cancelProbe(level, alarmManager)

        // Intent 指向 ProbeAlarmReceiver（不再用 getForegroundService）
        val receiverIntent = Intent(context, ProbeAlarmReceiver::class.java).apply {
            putExtra(ProbeAlarmReceiver.EXTRA_PROBE_LEVEL, level)
            putExtra(ProbeAlarmReceiver.EXTRA_SCHEDULED_TIME, scheduledTime)
        }

        val requestCode = when (level) {
            1 -> RC_ALARM_L1
            2 -> RC_ALARM_L2
            3 -> RC_ALARM_L3
            4 -> RC_ALARM_L4
            else -> RC_ALARM_L1
        }

        // 关键改动：用 getBroadcast() 恢复 Receiver 路径
        val pi = PendingIntent.getBroadcast(
            context, requestCode, receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (level == 4) {
            // Level 4：使用真正的 setAlarmClock()
            // showIntent 指向 ShowAlarmActivity（不能和 operation 用同一个 PendingIntent）
            val showIntent = PendingIntent.getActivity(
                context, RC_SHOW_ALARM,
                Intent(context, ShowAlarmActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerTimeRtc = scheduledTime
            val alarmClockInfo = AlarmManager.AlarmClockInfo(triggerTimeRtc, showIntent)
            alarmManager.setAlarmClock(alarmClockInfo, pi)
        } else {
            // Level 1-3：ELAPSED_REALTIME_WAKEUP + setExactAndAllowWhileIdle
            val triggerTime = SystemClock.elapsedRealtime() + delayMillis
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerTime, pi
            )
        }

        Log.i(TAG, "ALARM_SCHEDULED level=$level delay=${delayMillis}ms triggerAt=$scheduledTime")
        ProbeLogStore.log("ALARM_SCHEDULED", "level=$level | delay=${delayMillis}ms | triggerAt=$scheduledTime | method=${if (level == 4) "setAlarmClock" else "setExactAndAllowWhileIdle"}")
    }

    /**
     * 取消指定 level 的定时器。
     */
    fun cancelProbe(level: Int, alarmManager: AlarmManager? = null) {
        val am = alarmManager ?: context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val requestCode = when (level) {
            1 -> RC_ALARM_L1
            2 -> RC_ALARM_L2
            3 -> RC_ALARM_L3
            4 -> RC_ALARM_L4
            else -> RC_ALARM_L1
        }
        val intent = Intent(context, ProbeAlarmReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
    }

    // ========================== 权限检查 ==========================

    fun areNotificationsEnabled(): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    fun canUseFullScreenIntent(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.canUseFullScreenIntent()
        } else true
    }

    fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.canScheduleExactAlarms()
        } else true
    }
}
