package com.probe.notificationprobe

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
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
 * 职责划分：
 * - Activity 只负责界面展示和用户操作（接听/拒绝/关闭）
 * - Service 拥有铃声和震动的生命周期
 * - Activity 被系统销毁时不能停止铃声（防止 HyperOS 回收 Activity 导致铃声中断）
 */
class FullScreenProbeActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NotificationProbe"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_NOTIFICATION_ID = "notificationId"
        const val EXTRA_RINGTONE_TYPE = "ringtone_type"

        const val RINGTONE_TYPE_CALL = 0
        const val RINGTONE_TYPE_ALARM = 1
    }

    private lateinit var binding: ActivityFullScreenProbeBinding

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

        binding.tvCallerName.text = title
        binding.tvCallStatus.text = body
        binding.tvTimestamp.text = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            .format(Date())

        val isLocked = isDeviceLocked()
        Log.i(TAG, "FULL_SCREEN_ACTIVITY_CREATE title=$title isLocked=$isLocked")
        ProbeLogStore.log("FULL_SCREEN_ACTIVITY_CREATE", "title=$title | isLocked=$isLocked")

        // 注意：不播放铃声、不启动震动 —— 这些由前台服务负责

        // 接听 —— 用户明确操作，停止铃声服务
        binding.fabAccept.setOnClickListener {
            Log.i(TAG, "USER_ACCEPT")
            ProbeLogStore.log("USER_ACTION", "✅ 接听/确认")
            stopRingingService()
            if (notifId >= 0) cancelNotification(notifId)
            finish()
        }

        // 拒绝 —— 用户明确操作，停止铃声服务
        binding.fabDecline.setOnClickListener {
            Log.i(TAG, "USER_DECLINE")
            ProbeLogStore.log("USER_ACTION", "❌ 拒绝/关闭")
            stopRingingService()
            if (notifId >= 0) cancelNotification(notifId)
            finish()
        }

        // 关闭按钮 —— 用户明确操作，停止铃声服务
        binding.btnDismissFullScreen.setOnClickListener {
            Log.i(TAG, "USER_DISMISS")
            ProbeLogStore.log("USER_ACTION", "关闭全屏")
            stopRingingService()
            if (notifId >= 0) cancelNotification(notifId)
            finish()
        }
    }

    /**
     * 只有用户明确点击按钮时才停止铃声服务。
     * Activity 被系统销毁时不能调用此方法。
     */
    private fun stopRingingService() {
        val intent = Intent(this, ProbeRingtoneService::class.java).apply {
            action = ProbeRingtoneService.ACTION_STOP
        }
        startService(intent)
    }

    private fun cancelNotification(notifId: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.cancel(notifId)
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isDeviceLocked
    }

    override fun onDestroy() {
        // 注意：不调用 stopRingingService()
        // Activity 被系统回收/销毁时不能停止铃声，否则 HyperOS 短暂创建 Activity 后回收
        // 会导致铃声服务也被关掉
        Log.i(TAG, "FULL_SCREEN_ACTIVITY_DESTROY")
        ProbeLogStore.log("FULL_SCREEN_ACTIVITY_DESTROY", "Activity 销毁（铃声服务继续运行）")
        super.onDestroy()
    }
}
