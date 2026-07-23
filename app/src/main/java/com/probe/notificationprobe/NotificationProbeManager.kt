package com.probe.notificationprobe

import android.app.AlarmManager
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
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person

/**
 * 通知探针管理器 —— 封装 4 种通知测试模式。
 *
 * 模式①：普通高优先级横幅（即时）
 * 模式②：CallStyle 来电通知（即时）
 * 模式③：CallStyle + fullScreenIntent 全屏来电（ELAPSED_REALTIME_WAKEUP 直接启动前台服务）
 * 模式④：真正的 AlarmClock 闹钟式全屏（setAlarmClock + RTC_WAKEUP）
 *
 * 模式③④架构：
 * AlarmManager → PendingIntent.getForegroundService() → 前台服务 → 铃声+通知+fullScreenIntent
 * 不经过 BroadcastReceiver，消除 WakeLock 交接空档。
 */
class NotificationProbeManager(private val context: Context) {

    companion object {
        private const val TAG = "NotificationProbe"

        // Channel ID
        const val CHANNEL_HIGH = "probe_high"
        const val CHANNEL_CALL = "probe_call"
        const val CHANNEL_ALARM = "probe_alarm"

        // 通知 ID
        const val NOTIF_ID_NORMAL = 1001
        const val NOTIF_ID_CALL = 1003
        const val NOTIF_ID_FULL_SCREEN_CALL = 1004
        const val NOTIF_ID_ALARM_FULL = 1005

        // AlarmManager RequestCode
        private const val RC_ALARM_CALL = 300
        private const val RC_ALARM_ALARM = 301

        // 探针类型标识
        const val PROBE_TYPE_FULL_SCREEN_CALL = "full_screen_call"
        const val PROBE_TYPE_ALARM_FULL = "alarm_full"
    }

    private val nm: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        createChannels()
    }

    // ========================== Channel 创建 ==========================

    private fun createChannels() {
        val channels = listOf(
            NotificationChannel(
                CHANNEL_HIGH,
                "探针-高优先级",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build()
                )
            },
            NotificationChannel(
                CHANNEL_CALL,
                "探针-来电",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                setSound(null, null) // 铃声由前台服务独立播放
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            },
            NotificationChannel(
                CHANNEL_ALARM,
                "探针-闹钟",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                setSound(null, null) // 铃声由前台服务独立播放
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
        )
        channels.forEach { nm.createNotificationChannel(it) }
    }

    // ========================== ① 普通高优先级横幅（即时） ==========================

    fun sendNormalNotification() {
        val notification = NotificationCompat.Builder(context, CHANNEL_HIGH)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("探针测试 - 高优先级横幅")
            .setContentText("IMPORTANCE_HIGH 横幅通知 | ${System.currentTimeMillis()}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIF_ID_NORMAL, notification)
        ProbeLogStore.logProbeEvent(
            probeType = "① 普通高优先级横幅",
            notifyTime = System.currentTimeMillis(),
            extra = mapOf(
                "Channel" to CHANNEL_HIGH,
                "Priority" to "HIGH",
                "通知ID" to "$NOTIF_ID_NORMAL"
            )
        )
    }

    // ========================== ② CallStyle 来电通知（即时） ==========================

    fun sendCallStyleNotification() {
        val caller = Person.Builder()
            .setName("探针来电")
            .setImportant(true)
            .build()

        val fullScreenIntent = Intent(context, FullScreenProbeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(FullScreenProbeActivity.EXTRA_TITLE, "探针来电")
            putExtra(FullScreenProbeActivity.EXTRA_BODY, "CallStyle 即时测试")
            putExtra(FullScreenProbeActivity.EXTRA_NOTIFICATION_ID, NOTIF_ID_CALL)
            putExtra(FullScreenProbeActivity.EXTRA_RINGTONE_TYPE, FullScreenProbeActivity.RINGTONE_TYPE_CALL)
        }
        val fullScreenPI = PendingIntent.getActivity(
            context, 102, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptPI = buildActionPI(ProbeActionReceiver.ACTION_ACCEPT, NOTIF_ID_CALL, 100)
        val declinePI = buildActionPI(ProbeActionReceiver.ACTION_DECLINE, NOTIF_ID_CALL, 101)

        val callStyle = NotificationCompat.CallStyle.forIncomingCall(caller, declinePI, acceptPI)

        val notification = NotificationCompat.Builder(context, CHANNEL_CALL)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("探针来电测试")
            .setContentText("CallStyle 来电通知（即时）| ${System.currentTimeMillis()}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setStyle(callStyle)
            .addPerson(caller)
            .setOngoing(true)
            .setFullScreenIntent(fullScreenPI, true)
            .build()

        // 即时模式：启动铃声服务（非前台模式）
        startRingtoneService(ProbeRingtoneService.TYPE_RINGTONE)

        try {
            nm.notify(NOTIF_ID_CALL, notification)
            ProbeLogStore.logProbeEvent(
                probeType = "② CallStyle 来电通知（即时）",
                notifyTime = System.currentTimeMillis(),
                extra = mapOf(
                    "Channel" to CHANNEL_CALL,
                    "CallStyle" to "IncomingCall",
                    "fullScreenIntent" to "已设置",
                    "通知ID" to "$NOTIF_ID_CALL"
                )
            )
        } catch (e: Exception) {
            ProbeLogStore.log("Test②", "❌ 通知提交失败: ${e.message}")
        }
    }

    // ========================== ③④ AlarmManager 延迟调度 ==========================

    /**
     * 调度全屏探针（核心锁屏测试）。
     *
     * 模式③：ELAPSED_REALTIME_WAKEUP + setExactAndAllowWhileIdle + getForegroundService()
     *   → AlarmManager 直接启动前台服务，不经过 BroadcastReceiver，消除 WakeLock 交接空档。
     *
     * 模式④：真正的 setAlarmClock() + RTC_WAKEUP + getForegroundService()
     *   → 使用系统闹钟 API，隐含 RTC_WAKEUP，系统在闹钟前做唤醒准备。
     */
    fun scheduleFullScreenProbe(probeType: String, delayMillis: Long = 30_000L) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // Intent 直接指向 ProbeRingtoneService（不经过 Receiver）
        val serviceIntent = Intent(context, ProbeRingtoneService::class.java).apply {
            action = ProbeRingtoneService.ACTION_START_FOREGROUND
            putExtra(ProbeRingtoneService.EXTRA_PROBE_TYPE, probeType)
            putExtra(ProbeRingtoneService.EXTRA_SCHEDULED_TIME, System.currentTimeMillis() + delayMillis)
        }

        val requestCode = when (probeType) {
            PROBE_TYPE_FULL_SCREEN_CALL -> RC_ALARM_CALL
            else -> RC_ALARM_ALARM
        }

        // getForegroundService()：创建一个等价于 startForegroundService() 的 PendingIntent
        val pi = PendingIntent.getForegroundService(
            context, requestCode, serviceIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (probeType == PROBE_TYPE_ALARM_FULL) {
            // 模式④：真正的系统闹钟 setAlarmClock()
            val triggerTimeRtc = System.currentTimeMillis() + delayMillis
            val alarmClockInfo = AlarmManager.AlarmClockInfo(triggerTimeRtc, pi)
            alarmManager.setAlarmClock(alarmClockInfo, pi)

            Log.i(TAG, "ALARM_SCHEDULED type=$probeType API=setAlarmClock rtc=$triggerTimeRtc")
            ProbeLogStore.logProbeEvent(
                probeType = "④ 闹钟全屏(已调度 setAlarmClock)",
                scheduledTime = triggerTimeRtc,
                extra = mapOf(
                    "延迟" to "${delayMillis / 1000}秒",
                    "API" to "setAlarmClock + RTC_WAKEUP + getForegroundService",
                    "rtcTrigger" to "$triggerTimeRtc",
                    "提示" to "请按Home并锁屏，等待触发"
                )
            )
        } else {
            // 模式③：ELAPSED_REALTIME_WAKEUP + setExactAndAllowWhileIdle
            val triggerTime = SystemClock.elapsedRealtime() + delayMillis
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerTime,
                pi
            )

            Log.i(TAG, "ALARM_SCHEDULED type=$probeType API=setExactAndAllowWhileIdle trigger=$triggerTime")
            ProbeLogStore.logProbeEvent(
                probeType = "③ 全屏来电(已调度 ELAPSED_REALTIME_WAKEUP)",
                scheduledTime = System.currentTimeMillis() + delayMillis,
                extra = mapOf(
                    "延迟" to "${delayMillis / 1000}秒",
                    "API" to "ELAPSED_REALTIME_WAKEUP + setExactAndAllowWhileIdle + getForegroundService",
                    "triggerTime" to "$triggerTime",
                    "提示" to "请按Home并锁屏，等待触发"
                )
            )
        }
    }

    // ========================== 辅助方法 ==========================

    private fun buildActionPI(action: String, notifId: Int, requestCode: Int): PendingIntent {
        val intent = Intent(context, ProbeActionReceiver::class.java).apply {
            this.action = action
            putExtra(ProbeActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun startRingtoneService(ringtoneType: Int, autoStopMs: Long = 30_000L) {
        val intent = Intent(context, ProbeRingtoneService::class.java).apply {
            this.action = ProbeRingtoneService.ACTION_START
            putExtra(ProbeRingtoneService.EXTRA_RINGTONE_TYPE, ringtoneType)
            putExtra(ProbeRingtoneService.EXTRA_VIBRATE, true)
            putExtra(ProbeRingtoneService.EXTRA_AUTO_STOP_MS, autoStopMs)
        }
        context.startService(intent)
    }

    // ========================== 权限检查 ==========================

    fun areNotificationsEnabled(): Boolean = nm.areNotificationsEnabled()

    fun canUseFullScreenIntent(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm.canUseFullScreenIntent()
        } else true
    }

    fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.canScheduleExactAlarms()
        } else true
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    // ========================== 打开设置 ==========================

    fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openAppDetailSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun cancelNotification(notificationId: Int) {
        nm.cancel(notificationId)
    }
}
