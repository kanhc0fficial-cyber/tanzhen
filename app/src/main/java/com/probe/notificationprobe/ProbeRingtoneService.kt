package com.probe.notificationprobe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person

/**
 * 前台铃声服务 (mediaPlayback 类型) —— 息屏锁屏下保证铃声持续播放。
 *
 * 架构职责：
 * 1. 立即 startForeground() —— 进入前台状态
 * 2. 获取 PARTIAL_WAKE_LOCK —— 保持 CPU 运行（屏幕关闭时仍有效）
 * 3. 请求音频焦点
 * 4. 启动 MediaPlayer 播放铃声
 * 5. 启动震动
 * 6. 发布带 fullScreenIntent 的通知 —— 负责点亮屏幕和弹出全屏界面
 *
 * Android 14+ 要求前台服务必须声明匹配的 foregroundServiceType。
 * mediaPlayback 是来电/闹钟场景的正确类型。
 */
class ProbeRingtoneService : Service() {

    companion object {
        private const val TAG = "NotificationProbe"

        // Actions
        const val ACTION_START_FOREGROUND = "com.probe.notificationprobe.ACTION_START_FOREGROUND"
        const val ACTION_START = "com.probe.notificationprobe.ACTION_RINGTONE_START"
        const val ACTION_STOP = "com.probe.notificationprobe.ACTION_RINGTONE_STOP"

        // Extras
        const val EXTRA_PROBE_TYPE = "probe_type"
        const val EXTRA_SCHEDULED_TIME = "scheduled_time"
        const val EXTRA_RINGTONE_TYPE = "ringtone_type"
        const val EXTRA_VIBRATE = "vibrate"
        const val EXTRA_AUTO_STOP_MS = "auto_stop_ms"

        // 铃声类型
        const val TYPE_NOTIFICATION = 0
        const val TYPE_RINGTONE = 1
        const val TYPE_ALARM = 2

        // 通知
        const val NOTIF_ID = 2001
        const val CHANNEL_ID = "incoming_ring"

        @Volatile
        var isRunning = false
            private set
    }

    private var player: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "SERVICE_STOP requested")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_FOREGROUND -> {
                val probeType = intent.getStringExtra(EXTRA_PROBE_TYPE)
                    ?: NotificationProbeManager.PROBE_TYPE_ALARM_FULL
                startForegroundWithRinging(probeType)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                // 即时模式（模式②）
                val ringtoneType = intent.getIntExtra(EXTRA_RINGTONE_TYPE, TYPE_RINGTONE)
                val shouldVibrate = intent.getBooleanExtra(EXTRA_VIBRATE, true)
                val autoStopMs = intent.getLongExtra(EXTRA_AUTO_STOP_MS, 30_000L)
                startPlayback(ringtoneType, shouldVibrate, autoStopMs)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    /**
     * 前台模式启动（从 AlarmManager → Receiver 触发）。
     * 顺序：startForeground → acquireWakeLock → requestAudioFocus → startPlayer → postNotification
     */
    private fun startForegroundWithRinging(probeType: String) {
        isRunning = true
        Log.i(TAG, "SERVICE_CREATED probeType=$probeType")
        ProbeLogStore.log("SERVICE_ON_START_COMMAND", "probeType=$probeType")

        // 1. 立即进入前台状态（必须在 5 秒内调用）
        createNotificationChannel()
        val initialNotification = buildForegroundNotification("正在响铃...")
        startForeground(NOTIF_ID, initialNotification)
        Log.i(TAG, "START_FOREGROUND_DONE")
        ProbeLogStore.log("START_FOREGROUND_DONE", "前台服务已就绪")

        // 2. 获取 PARTIAL_WAKE_LOCK（保持 CPU 运行，屏幕由 Activity 的 setTurnScreenOn 负责）
        acquireCpuWakeLock()

        // 3. 确定铃声类型
        val isCallType = probeType == NotificationProbeManager.PROBE_TYPE_FULL_SCREEN_CALL
        val ringtoneType = if (isCallType) TYPE_RINGTONE else TYPE_ALARM
        val notifId = if (isCallType) {
            NotificationProbeManager.NOTIF_ID_FULL_SCREEN_CALL
        } else {
            NotificationProbeManager.NOTIF_ID_ALARM_FULL
        }

        // 4. 请求音频焦点
        requestAudioFocus(ringtoneType)

        // 5. 启动播放器
        startPlayer(ringtoneType)

        // 6. 启动震动
        startVibration()

        // 7. 发布带 fullScreenIntent 的通知（负责点亮屏幕和弹出全屏界面）
        postFullScreenNotification(probeType, notifId)

        // 8. 60 秒自动停止
        handler.postDelayed({
            Log.i(TAG, "AUTO_STOP after 60s")
            ProbeLogStore.log("AUTO_STOP", "60秒超时自动停止")
            stopSelf()
        }, 60_000L)
    }

    // ========================== 前台通知 ==========================

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "来电铃声",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setSound(null, null) // 铃声由服务独立播放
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
            .setContentTitle("通知探针 - 正在响铃")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_LOW) // 前台服务通知本身不需要打扰
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stopPI)
            .build()
    }

    // ========================== 带 fullScreenIntent 的通知 ==========================

    private fun postFullScreenNotification(probeType: String, notifId: Int) {
        val isCallType = probeType == NotificationProbeManager.PROBE_TYPE_FULL_SCREEN_CALL
        val channelId = if (isCallType) NotificationProbeManager.CHANNEL_CALL else NotificationProbeManager.CHANNEL_ALARM
        val title = if (isCallType) "全屏来电探针" else "闹钟全屏探针"
        val body = if (isCallType) "CallStyle + fullScreenIntent" else "AlarmClock + fullScreenIntent"

        // fullScreenIntent → FullScreenProbeActivity（系统负责在锁屏/息屏时点亮屏幕）
        val fullScreenIntent = Intent(this, FullScreenProbeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(FullScreenProbeActivity.EXTRA_TITLE, title)
            putExtra(FullScreenProbeActivity.EXTRA_BODY, body)
            putExtra(FullScreenProbeActivity.EXTRA_NOTIFICATION_ID, notifId)
            putExtra(
                FullScreenProbeActivity.EXTRA_RINGTONE_TYPE,
                if (isCallType) FullScreenProbeActivity.RINGTONE_TYPE_CALL
                else FullScreenProbeActivity.RINGTONE_TYPE_ALARM
            )
        }
        val fullScreenPI = PendingIntent.getActivity(
            this, 200 + notifId, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 接听/拒绝按钮
        val acceptPI = buildActionPI(ProbeActionReceiver.ACTION_ACCEPT, notifId, 301)
        val declinePI = buildActionPI(ProbeActionReceiver.ACTION_DECLINE, notifId, 302)

        val canFullScreen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.canUseFullScreenIntent()
        } else true

        val builder = if (isCallType) {
            val caller = Person.Builder().setName(title).setImportant(true).build()
            val callStyle = NotificationCompat.CallStyle.forIncomingCall(caller, declinePI, acceptPI)
            NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle(title)
                .setContentText("$body | ${System.currentTimeMillis()}")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setStyle(callStyle)
                .addPerson(caller)
                .setOngoing(true)
                .setSound(null) // 铃声由服务独立播放
                .setFullScreenIntent(fullScreenPI, true)
        } else {
            NotificationCompat.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText("$body | ${System.currentTimeMillis()}")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setOngoing(true)
                .setSound(null)
                .setFullScreenIntent(fullScreenPI, true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", declinePI)
        }

        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(notifId, builder.build())
            Log.i(TAG, "NOTIFICATION_POSTED notifId=$notifId canFullScreen=$canFullScreen")
            ProbeLogStore.log("NOTIFICATION_POSTED", "notifId=$notifId | canFullScreen=$canFullScreen")
        } catch (e: Exception) {
            Log.e(TAG, "NOTIFICATION_POSTED failed", e)
            ProbeLogStore.log("NOTIFICATION_POSTED", "❌ 失败: ${e.message}")
        }
    }

    private fun buildActionPI(action: String, notifId: Int, requestCode: Int): PendingIntent {
        val intent = Intent(this, ProbeActionReceiver::class.java).apply {
            this.action = action
            putExtra(ProbeActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
        }
        return PendingIntent.getBroadcast(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // ========================== WakeLock ==========================

    private fun acquireCpuWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:Ringing"
        ).apply {
            setReferenceCounted(false)
            acquire(60_000L) // 60 秒超时保护
        }
        Log.i(TAG, "WAKE_LOCK_ACQUIRED PARTIAL_WAKE_LOCK")
    }

    // ========================== 音频焦点 ==========================

    private fun requestAudioFocus(ringtoneType: Int) {
        val attributes = AudioAttributes.Builder()
            .setUsage(
                if (ringtoneType == TYPE_ALARM) AudioAttributes.USAGE_ALARM
                else AudioAttributes.USAGE_NOTIFICATION_RINGTONE
            )
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()

            val result = audioManager.requestAudioFocus(audioFocusRequest!!)
            Log.i(TAG, "AUDIO_FOCUS_RESULT: $result")
            ProbeLogStore.log("AUDIO_FOCUS", "result=${if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "GRANTED" else "DENIED"}")
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                if (ringtoneType == TYPE_ALARM) AudioManager.STREAM_ALARM else AudioManager.STREAM_RING,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            )
        }
    }

    // ========================== 播放器 ==========================

    private fun startPlayer(ringtoneType: Int) {
        try {
            val uri = when (ringtoneType) {
                TYPE_RINGTONE -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                TYPE_ALARM -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                else -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            } ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            val audioUsage = when (ringtoneType) {
                TYPE_ALARM -> AudioAttributes.USAGE_ALARM
                TYPE_RINGTONE -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                else -> AudioAttributes.USAGE_NOTIFICATION
            }

            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(audioUsage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@ProbeRingtoneService, uri)
                isLooping = true
                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "PLAYER_ERROR what=$what extra=$extra")
                    ProbeLogStore.log("PLAYER_ERROR", "what=$what extra=$extra")
                    stopSelf()
                    true
                }
                prepare()
                start()
            }

            Log.i(TAG, "PLAYER_STARTED type=$ringtoneType looping=true")
            ProbeLogStore.log("PLAYER_STARTED", "type=${if (ringtoneType == TYPE_ALARM) "alarm" else "ringtone"} looping=true")
        } catch (e: Exception) {
            Log.e(TAG, "PLAYER_STARTED failed", e)
            ProbeLogStore.log("PLAYER_STARTED", "❌ 失败: ${e.message}")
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
        } catch (e: Exception) {
            Log.e(TAG, "VIBRATION_FAILED", e)
        }
    }

    // ========================== 即时模式（模式②） ==========================

    private fun startPlayback(ringtoneType: Int, shouldVibrate: Boolean, autoStopMs: Long) {
        isRunning = true
        requestAudioFocus(ringtoneType)
        startPlayer(ringtoneType)
        if (shouldVibrate) startVibration()

        if (autoStopMs > 0) {
            handler.postDelayed({
                Log.i(TAG, "AUTO_STOP after ${autoStopMs}ms")
                stopSelf()
            }, autoStopMs)
        }
    }

    // ========================== 清理 ==========================

    private fun cleanup() {
        handler.removeCallbacksAndMessages(null)

        player?.run {
            try {
                if (isPlaying) stop()
            } catch (_: Exception) {}
            release()
        }
        player = null

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
        audioFocusRequest = null

        vibrator?.cancel()
        vibrator = null

        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    override fun onDestroy() {
        isRunning = false
        cleanup()
        Log.i(TAG, "SERVICE_DESTROYED")
        ProbeLogStore.log("SERVICE_DESTROYED", "前台铃声服务已销毁")
        super.onDestroy()
    }
}
