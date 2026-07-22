package com.probe.notificationprobe

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.probe.notificationprobe.databinding.ActivityFullScreenProbeBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全屏来电/闹钟 Activity —— 锁屏上直接显示。
 *
 * 配置：showWhenLocked=true + turnScreenOn=true（Manifest + 代码双重保障）
 *
 * 当设备处于锁屏状态时，系统会在此 Activity 被启动时点亮屏幕并显示全屏界面。
 * 当设备处于解锁使用中时，系统可能仅显示悬浮通知（这是 Android 预期行为）。
 *
 * 铃声类型：
 * - RINGTONE_TYPE_CALL：来电铃声（TYPE_RINGTONE）
 * - RINGTONE_TYPE_ALARM：闹钟铃声（TYPE_ALARM）
 */
class FullScreenProbeActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_NOTIFICATION_ID = "notificationId"
        const val EXTRA_RINGTONE_TYPE = "ringtone_type"

        const val RINGTONE_TYPE_CALL = 0
        const val RINGTONE_TYPE_ALARM = 1
    }

    private lateinit var binding: ActivityFullScreenProbeBinding
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 确保窗口属性正确（代码层面双重保障）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            km.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityFullScreenProbeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val title = intent.getStringExtra(EXTRA_TITLE) ?: "探针来电"
        val body = intent.getStringExtra(EXTRA_BODY) ?: ""
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val ringtoneType = intent.getIntExtra(EXTRA_RINGTONE_TYPE, RINGTONE_TYPE_CALL)

        binding.tvCallerName.text = title
        binding.tvCallStatus.text = body
        binding.tvTimestamp.text = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            .format(Date())

        val isLocked = isDeviceLocked()
        ProbeLogStore.log("FullScreen", "Activity 启动 | title=$title | isLocked=$isLocked | ringtoneType=$ringtoneType")

        // 播放铃声（根据类型选择来电铃声或闹钟铃声）
        startRingtone(ringtoneType)

        // 震动
        startVibration()

        // 接听
        binding.fabAccept.setOnClickListener {
            ProbeLogStore.log("FullScreen", "✅ 接听/确认")
            stopAll()
            finish()
        }

        // 拒绝
        binding.fabDecline.setOnClickListener {
            ProbeLogStore.log("FullScreen", "❌ 拒绝/关闭")
            stopAll()
            if (notifId >= 0) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.cancel(notifId)
            }
            finish()
        }

        // 关闭按钮
        binding.btnDismissFullScreen.setOnClickListener {
            ProbeLogStore.log("FullScreen", "关闭全屏")
            stopAll()
            if (notifId >= 0) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.cancel(notifId)
            }
            finish()
        }
    }

    private fun startRingtone(ringtoneType: Int) {
        try {
            val uri = when (ringtoneType) {
                RINGTONE_TYPE_ALARM -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                else -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            }

            val audioUsage = when (ringtoneType) {
                RINGTONE_TYPE_ALARM -> AudioAttributes.USAGE_ALARM
                else -> AudioAttributes.USAGE_NOTIFICATION_RINGTONE
            }

            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(audioUsage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@FullScreenProbeActivity, uri)
                isLooping = true
                prepare()
                start()
            }
            ProbeLogStore.log("FullScreen", "铃声播放开始 (type=${if (ringtoneType == RINGTONE_TYPE_ALARM) "闹钟" else "来电"})")
        } catch (e: Exception) {
            ProbeLogStore.log("FullScreen", "铃声播放失败: ${e.message}")
        }
    }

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
            ProbeLogStore.log("FullScreen", "震动开始 (循环)")
        } catch (e: Exception) {
            ProbeLogStore.log("FullScreen", "震动启动失败: ${e.message}")
        }
    }

    private fun stopAll() {
        // 停止铃声服务（如果之前由 Receiver 启动了）
        val stopIntent = Intent(this, ProbeRingtoneService::class.java).apply {
            action = ProbeRingtoneService.ACTION_STOP
        }
        startService(stopIntent)

        // 停止本 Activity 的 MediaPlayer
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
            mediaPlayer = null
        } catch (_: Exception) {}

        vibrator?.cancel()
        vibrator = null
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isDeviceLocked
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
        ProbeLogStore.log("FullScreen", "Activity 销毁")
    }
}
