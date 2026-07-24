package com.probe.notificationprobe

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.widget.Button
import android.widget.EditText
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
    private lateinit var telecomAccountManager: TelecomAccountManager

    private val requestMicrophonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshStatus()
        Toast.makeText(this, if (granted) "麦克风权限已授予" else "麦克风权限被拒绝，无法接听 AI 通话", Toast.LENGTH_LONG).show()
    }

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
        telecomAccountManager = TelecomAccountManager(this)

        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvLog = findViewById(R.id.tvLog)
        val endpointInput = findViewById<EditText>(R.id.etPipecatEndpoint)
        val controlEndpointInput = findViewById<EditText>(R.id.etControlEndpoint)
        val controlTokenInput = findViewById<EditText>(R.id.etControlToken)
        endpointInput.setText(AiCallSettings.endpoint(this))
        controlEndpointInput.setText(AiCallSettings.controlEndpoint(this))
        controlTokenInput.setText(AiCallSettings.controlToken(this))
        findViewById<Button>(R.id.btnSavePipecatEndpoint).setOnClickListener {
            AiCallSettings.saveEndpoint(this, endpointInput.text.toString())
            val valid = AiCallSettings.hasValidEndpoint(this)
            Toast.makeText(this, if (valid) "电脑端地址已保存" else "地址须为 http(s)://主机:端口/api/offer", Toast.LENGTH_LONG).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btnSaveControlEndpoint).setOnClickListener {
            AiCallSettings.saveControl(this, controlEndpointInput.text.toString(), controlTokenInput.text.toString())
            val valid = AiCallSettings.hasValidControlEndpoint(this)
            Toast.makeText(this, if (valid) "远程控制地址已保存" else "地址须为 ws(s)://主机:端口/ws/android", Toast.LENGTH_LONG).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btnStartControlService).setOnClickListener {
            AiCallSettings.saveControl(this, controlEndpointInput.text.toString(), controlTokenInput.text.toString())
            if (!AiCallSettings.hasValidControlEndpoint(this)) {
                Toast.makeText(this, "请先填写有效的控制 WebSocket 地址", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            RemoteCallControlService.start(this)
            Toast.makeText(this, "远程来电前台服务已启动", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btnStopControlService).setOnClickListener {
            RemoteCallControlService.stop(this)
            Toast.makeText(this, "远程来电服务已停止", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnRegisterTelecomAccount).setOnClickListener {
            try {
                telecomAccountManager.registerPhoneAccount()
                refreshStatus()
                Toast.makeText(this, "Level 5 通话账户已注册；请在系统设置中启用", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                ProbeLogStore.log("L5_ACCOUNT_REGISTER_ERROR", "${e.javaClass.simpleName}: ${e.message}")
                Toast.makeText(this, "通话账户注册失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btnOpenPhoneAccounts).setOnClickListener { openPhoneAccountSettings() }
        findViewById<Button>(R.id.btnTest5Telecom).setOnClickListener {
            val status = telecomAccountManager.getAccountStatus()
            if (!status.registered || !status.enabled || status.incomingCallPermitted == false) {
                Toast.makeText(this, "请先注册并在系统通话账户设置中启用 Level 5 账户", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!probeManager.canScheduleExactAlarms()) {
                Toast.makeText(this, "请先授予精确闹钟权限，才能在锁屏后 30 秒触发", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            telecomAccountManager.scheduleLocalIncomingCall()
            Toast.makeText(this, "⑤ 已调度：30 秒后由系统 Telecom 报告来电", Toast.LENGTH_LONG).show()
        }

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
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestMicrophonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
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
        val telecomStatus = telecomAccountManager.getAccountStatus()
        val microphoneOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val endpointOk = AiCallSettings.hasValidEndpoint(this)
        val controlEndpointOk = AiCallSettings.hasValidControlEndpoint(this)

        val statusText = buildString {
            append(if (notifOk) "✅ 通知权限" else "❌ 通知权限")
            append(if (exactAlarmOk) "  ✅ 精确闹钟" else "  ❌ 精确闹钟")
            append(if (fullScreenOk) "  ✅ 全屏通知" else "  ❌ 全屏通知")
            append("\nLevel 5 账户已注册：${if (telecomStatus.registered) "是" else "否"}")
            append("  已启用：${if (telecomStatus.enabled) "是" else "否"}")
            append("  Telecom 允许新来电：${telecomStatus.incomingCallPermitted?.let { if (it) "是" else "否" } ?: "API < 31"}")
            append("\nAI 通话麦克风：${if (microphoneOk) "✅" else "❌"}  电脑端地址：${if (endpointOk) "✅" else "❌"}")
            append("  远程控制地址：${if (controlEndpointOk) "✅" else "❌"}")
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

    private fun openPhoneAccountSettings() {
        try {
            startActivity(Intent(TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开通话账户设置: ${e.message}", Toast.LENGTH_SHORT).show()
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
