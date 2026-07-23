package com.probe.notificationprobe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat

/**
 * 前台探针服务 —— 按 probeLevel 分级执行。
 *
 * 四层隔离测试：
 * - Level 1：不进入本服务（Receiver 只写日志）
 * - Level 2：startForeground + 发通知
 * - Level 3：Level 2 + ToneGenerator 播放 DTMF 音频
 * - Level 4：Level 3 + fullScreenIntent + 震动
 *
 * 启动顺序：
 * 1. ProbeLogStore.init()（幂等，防冷启动）
 * 2. 获取 PARTIAL_WAKE_LOCK
 * 3. startForeground()（必须在 5 秒内）
 * 4. 按 level 执行后续操作
 *
 * 最外层 try/catch(Throwable) 捕获所有异常，写入日志后 stopSelf。
 */
class ProbeRingtoneService : Service() {

    companion object {
        private const val TAG = "NotificationProbe"

        const val ACTION_START_FOREGROUND = "com.probe.notificationprobe.ACTION_START_FOREGROUND"
        const val ACTION_STOP = "com.probe.notificationprobe.ACTION_RINGTONE_STOP"

        const val EXTRA_PROBE_LEVEL = "probe_level"
        const val EXTRA_SCHEDULED_TIME = "scheduled_time"

        const val NOTIF_ID = 2001
        const val CHANNEL_ID = "incoming_ring"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var toneGenerator: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Service 在生命周期最早阶段获取自有 WakeLock
        acquireCpuWakeLock()
        Log.i(TAG, "SERVICE_ON_CREATE pid=${Process.myPid()}")
        ProbeLogStore.log("SERVICE_ON_CREATE", "pid=${Process.myPid()} | wakeLockHeld=${wakeLock?.isHeld}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val probeLevel = intent?.getIntExtra(EXTRA_PROBE_LEVEL, 2) ?: 2
        val scheduledTime = intent?.getLongExtra(EXTRA_SCHEDULED_TIME, 0L) ?: 0L
        val actualDelay = if (scheduledTime > 0) System.currentTimeMillis() - scheduledTime else -1L

        Log.i(TAG, "SERVICE_ON_START_COMMAND level=$probeLevel actualDelay=${actualDelay}ms")
        ProbeLogStore.log("SERVICE_ON_START_COMMAND",
            "level=$probeLevel | actualDelay=${actualDelay}ms | pid=${Process.myPid()}")

        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "SERVICE_STOP requested")
            stopSelf()
            return START_NOT_STICKY
        }

        // 最外层 try/catch：捕获 startForeground、音频、通知等所有异常
        try {
            startForegroundWithLevel(probeLevel)
        } catch (t: Throwable) {
            Log.e(TAG, "RING_START_FATAL", t)
            ProbeLogStore.log("RING_START_FATAL",
                "${t.javaClass.simpleName}: ${t.message}\n${t.stackTraceToString().take(500)}")
            stopSelf()
        }

        return START_NOT_STICKY
    }

    /**
     * 按 probeLevel 分级执行。
     */
    private fun startForegroundWithLevel(probeLevel: Int) {
        // 1. 创建通知渠道
        createNotificationChannel()

        // 2. 进入前台状态（必须在 5 秒内）
        val initialNotification = buildForegroundNotification("Level $probeLevel 运行中")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIF_ID, initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            ServiceCompat.startForeground(this, NOTIF_ID, initialNotification, 0)
        }

        Log.i(TAG, "START_FOREGROUND_DONE level=$probeLevel")
        ProbeLogStore.log("START_FOREGROUND_DONE", "level=$probeLevel | 前台服务已就绪")

        // 3. 按 level 执行后续操作
        when (probeLevel) {
            2 -> {
                // Level 2：只发通知，不播放音频
                Log.i(TAG, "LEVEL_2_DONE notification only")
                ProbeLogStore.log("LEVEL_2_DONE", "模式② 完成：前台通知已发布，无音频")
                scheduleAutoStop(30_000L)
            }
            3 -> {
                // Level 3：通知 + ToneGenerator 音频
                startToneAudio()
                scheduleAutoStop(30_000L)
            }
            4 -> {
                // Level 4：通知 + 音频 + 震动 + fullScreenIntent
                startToneAudio()
                startVibration()
                postFullScreenNotification()
                scheduleAutoStop(60_000L)
            }
        }
    }

    // ========================== 通知渠道 ==========================

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "探针铃声",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildForegroundNotification(text: String): Notification {
        val stopIntent = Intent(this, ProbeActionReceiver::class.java).apply {
            action = ProbeActionReceiver.ACTION_DECLINE
            putExtra(ProbeActionReceiver.EXTRA_NOTIFICATION_ID, NOTIF_ID)
        }
        val stopPI = PendingIntent.getBroadcast(
            this, 500, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("通知探针")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stopPI)
            .build()
    }

    // ========================== 音频（ToneGenerator） ==========================

    private fun startToneAudio() {
        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, 80)
            toneGenerator?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 30_000)
            Log.i(TAG, "PLAYER_STARTED ToneGenerator TONE_CDMA_ALERT_CALL_GUARD")
            ProbeLogStore.log("PLAYER_STARTED", "ToneGenerator stream=ALARM volume=80 tone=CALL_GUARD")
        } catch (t: Throwable) {
            Log.e(TAG, "PLAYER_ERROR", t)
            ProbeLogStore.log("PLAYER_ERROR", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ========================== 震动 ==========================

    private fun startVibration() {
        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }

            val pattern = longArrayOf(0, 500, 300, 500, 300, 500)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
            Log.i(TAG, "VIBRATION_STARTED")
            ProbeLogStore.log("VIBRATION_STARTED", "pattern=0,500,300,500,300,500 repeat=0")
        } catch (t: Throwable) {
            Log.e(TAG, "VIBRATION_FAILED", t)
            ProbeLogStore.log("VIBRATION_FAILED", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ========================== fullScreenIntent 通知 ==========================

    private fun postFullScreenNotification() {
        val fullScreenIntent = Intent(this, FullScreenProbeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(FullScreenProbeActivity.EXTRA_TITLE, "全屏探针")
            putExtra(FullScreenProbeActivity.EXTRA_BODY, "Level 4 fullScreenIntent")
            putExtra(FullScreenProbeActivity.EXTRA_NOTIFICATION_ID, NOTIF_ID)
        }
        val fullScreenPI = PendingIntent.getActivity(
            this, 600, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declinePI = PendingIntent.getBroadcast(
            this, 601,
            Intent(this, ProbeActionReceiver::class.java).apply {
                action = ProbeActionReceiver.ACTION_DECLINE
                putExtra(ProbeActionReceiver.EXTRA_NOTIFICATION_ID, NOTIF_ID)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptPI = PendingIntent.getBroadcast(
            this, 602,
            Intent(this, ProbeActionReceiver::class.java).apply {
                action = ProbeActionReceiver.ACTION_ACCEPT
                putExtra(ProbeActionReceiver.EXTRA_NOTIFICATION_ID, NOTIF_ID)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val caller = Person.Builder().setName("全屏探针").setImportant(true).build()
        val callStyle = NotificationCompat.CallStyle.forIncomingCall(caller, declinePI, acceptPI)

        val canFullScreen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.canUseFullScreenIntent()
        } else true

        val notification = NotificationCompat.Builder(this, NotificationProbeManager.CHANNEL_CALL)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("全屏来电探针")
            .setContentText("fullScreenIntent + 响铃 + 震动")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setStyle(callStyle)
            .addPerson(caller)
            .setOngoing(true)
            .setSound(null)
            .setFullScreenIntent(fullScreenPI, true)
            .build()

        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID + 1, notification)
            Log.i(TAG, "NOTIFICATION_POSTED fullScreen canFullScreen=$canFullScreen")
            ProbeLogStore.log("NOTIFICATION_POSTED", "fullScreen | canFullScreen=$canFullScreen | notifId=${NOTIF_ID + 1}")
        } catch (t: Throwable) {
            Log.e(TAG, "NOTIFICATION_POSTED_FAILED", t)
            ProbeLogStore.log("NOTIFICATION_POSTED_FAILED", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ========================== WakeLock ==========================

    private fun acquireCpuWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:Ringing"
        ).apply {
            setReferenceCounted(false)
            acquire(60_000L)
        }
        Log.i(TAG, "WAKE_LOCK_ACQUIRED PARTIAL_WAKE_LOCK 60s")
        ProbeLogStore.log("WAKE_LOCK_ACQUIRED", "PARTIAL_WAKE_LOCK | timeout=60s")
    }

    // ========================== 自动停止 ==========================

    private fun scheduleAutoStop(delayMs: Long) {
        handler.postDelayed({
            Log.i(TAG, "AUTO_STOP after ${delayMs}ms")
            ProbeLogStore.log("AUTO_STOP", "${delayMs}ms 超时自动停止")
            stopSelf()
        }, delayMs)
    }

    // ========================== 清理 ==========================

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)

        try {
            toneGenerator?.stopTone()
            toneGenerator?.release()
        } catch (_: Exception) {}
        toneGenerator = null

        vibrator?.cancel()
        vibrator = null

        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    override fun onDestroy() {
        cleanup()
        Log.i(TAG, "SERVICE_DESTROYED")
        ProbeLogStore.log("SERVICE_DESTROYED", "前台探针服务已销毁")
        super.onDestroy()
    }
}
