package com.probe.notificationprobe

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * 主界面 —— 四层隔离测试按钮。
 *
 * 四层隔离测试：
 * ① 息屏 Alarm：Receiver 只写日志
 * ② 前台服务：只发通知
 * ③ 音频播放：ToneGenerator
 * ④ 全屏界面：fullScreenIntent + 响铃 + 震动
 *
 * 每层只测一件事，按顺序通过后再测下一层。
 * 点击按钮后按 Home 并锁屏，30 秒后触发。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var probeManager: NotificationProbeManager
    private lateinit var tvLog: TextView
    private lateinit var tvPermissionStatus: TextView

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshStatus()
        if (granted) Toast.makeText(this, "通知权限已授予", Toast.LENGTH_SHORT).show()
        else Toast.makeText(this, "通知权限被拒绝", Toast.LENGTH_SHORT).show()
    }

    @SuppressLint("BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        probeManager = NotificationProbeManager(this)

        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvLog = findViewById(R.id.tvLog)

        // 绑定按钮
        findViewById<Button>(R.id.btnTest1Receiver).setOnClickListener {
            probeManager.scheduleProbe(ProbeAlarmReceiver.PROBE_LEVEL_RECEIVER_ONLY)
            Toast.makeText(this, "① 已调度：30秒后触发（只写日志）", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnTest2Fgs).setOnClickListener {
            if (!checkPermissions()) return@setOnClickListener
            probeManager.scheduleProbe(ProbeAlarmReceiver.PROBE_LEVEL_NOTIFICATION)
            Toast.makeText(this, "② 已调度：30秒后触发（只发通知）", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnTest3Audio).setOnClickListener {
            if (!checkPermissions()) return@setOnClickListener
            probeManager.scheduleProbe(ProbeAlarmReceiver.PROBE_LEVEL_AUDIO)
            Toast.makeText(this, "③ 已调度：30秒后触发（通知+音频）", Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnTest4FullScreen).setOnClickListener {
            if (!checkPermissions()) return@setOnClickListener
            probeManager.scheduleProbe(ProbeAlarmReceiver.PROBE_LEVEL_FULL_SCREEN)
            Toast.makeText(this, "④ 已调度：30秒后触发（全屏+响铃+震动）", Toast.LENGTH_LONG).show()
        }

        // 刷新状态
        findViewById<Button>(R.id.btnRefreshStatus).setOnClickListener { refreshStatus() }

        // 打开设置
        findViewById<Button>(R.id.btnOpenSettings).setOnClickListener {
            openAppSettings()
        }

        // 清空日志
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            ProbeLogStore.clear()
            refreshLog()
        }

        // 请求通知权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !probeManager.areNotificationsEnabled()) {
            requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        // 忽略电池优化
        requestIgnoreBatteryOptimization()

        // 日志变更回调
        ProbeLogStore.onLogChanged = { runOnUiThread { refreshLog() } }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshLog()
    }

    private fun refreshStatus() {
        val notifOk = probeManager.areNotificationsEnabled()
        val exactAlarmOk = probeManager.canScheduleExactAlarms()
        val fullScreenOk = probeManager.canUseFullScreenIntent()

        val statusText = buildString {
            append(if (notifOk) "✅ 通知权限" else "❌ 通知权限")
            append(if (exactAlarmOk) "  ✅ 精确闹钟" else "  ❌ 精确闹钟")
            append(if (fullScreenOk) "  ✅ 全屏通知" else "  ❌ 全屏通知")
        }
        tvPermissionStatus.text = statusText
    }

    private fun refreshLog() {
        tvLog.text = ProbeLogStore.getAllLogs()
    }

    private fun checkPermissions(): Boolean {
        if (!probeManager.areNotificationsEnabled()) {
            Toast.makeText(this, "❌ 请先授予通知权限", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!probeManager.canScheduleExactAlarms()) {
            Toast.makeText(this, "❌ 请先授予精确闹钟权限", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!probeManager.canUseFullScreenIntent()) {
            Toast.makeText(this, "❌ 请先授予全屏通知权限", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun openAppSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开设置: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        } catch (_: Exception) {}
    }
}
