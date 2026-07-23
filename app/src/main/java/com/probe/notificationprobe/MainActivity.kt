package com.probe.notificationprobe

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.probe.notificationprobe.databinding.ActivityMainBinding

/**
 * 主页面 —— 4 种通知模式测试 + 权限状态面板 + 日志展示。
 *
 * 核心测试流程（模式③④）：
 * 用户点击"30秒后模拟来电" → AlarmManager 直接启动前台服务
 * → 前台服务播放铃声+震动 → 发布通知+fullScreenIntent → 点亮屏幕
 * → 显示全屏"接听/拒绝"页面 → 持续响铃和震动
 *
 * 锁屏时系统允许全屏 Intent 覆盖锁屏；
 * 手机已解锁正在使用时，通常只显示展开式悬浮通知（Android 预期行为）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var probeManager: NotificationProbeManager

    // Android 13+ 通知权限请求
    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        ProbeLogStore.log("Permission", "通知权限请求结果: ${if (granted) "允许" else "拒绝"}")
        refreshPermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        probeManager = NotificationProbeManager(this)

        // 初始化日志持久化（从磁盘加载历史日志）
        ProbeLogStore.init(this)

        setupButtons()
        setupPermissionRequest()
        setupLogRefresh()
        refreshPermissionStatus()

        ProbeLogStore.log("App", "应用启动 | SDK=${Build.VERSION.SDK_INT} | 设备=${Build.MANUFACTURER} ${Build.MODEL}")
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    // ========================== 按钮绑定 ==========================

    private fun setupButtons() {
        // 刷新状态
        binding.btnRefreshStatus.setOnClickListener {
            refreshPermissionStatus()
        }

        // 打开设置（弹出菜单选择）
        binding.btnOpenSettings.setOnClickListener { v ->
            showSettingsMenu(v)
        }

        // ① 普通高优先级横幅（即时）
        binding.btnTest1Normal.setOnClickListener {
            ProbeLogStore.log("Test①", "── 触发普通高优先级横幅 ──")
            probeManager.sendNormalNotification()
        }

        // ② CallStyle 来电通知（即时）
        binding.btnTest2Call.setOnClickListener {
            ProbeLogStore.log("Test②", "── 触发 CallStyle 来电通知 ──")
            probeManager.sendCallStyleNotification()
        }

        // ③ CallStyle + fullScreenIntent 全屏来电（30秒后触发）
        binding.btnTest3FullScreenCall.setOnClickListener {
            if (!checkPermissionsForFullScreenTest("③ 全屏来电")) return@setOnClickListener
            ProbeLogStore.log("Test③", "── 调度全屏来电 (30秒后) ──")
            probeManager.scheduleFullScreenProbe(
                NotificationProbeManager.PROBE_TYPE_FULL_SCREEN_CALL,
                30_000L
            )
        }

        // ④ AlarmClock + fullScreenIntent 闹钟式全屏（30秒后触发）
        binding.btnTest4AlarmFull.setOnClickListener {
            if (!checkPermissionsForFullScreenTest("④ 闹钟全屏")) return@setOnClickListener
            ProbeLogStore.log("Test④", "── 调度闹钟式全屏 (30秒后) ──")
            probeManager.scheduleFullScreenProbe(
                NotificationProbeManager.PROBE_TYPE_ALARM_FULL,
                30_000L
            )
        }

        // 清空日志
        binding.btnClearLog.setOnClickListener {
            ProbeLogStore.clear()
            binding.tvLog.text = "等待测试..."
        }
    }

    // ========================== 权限拦截检查 ==========================

    /**
     * 模式③④的前置权限检查。
     * 缺少权限时弹出对话框并直接跳转对应设置页面。
     * @return true=权限满足可以继续, false=已拦截
     */
    private fun checkPermissionsForFullScreenTest(testName: String): Boolean {
        // 1. 通知权限
        if (!probeManager.areNotificationsEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("需要通知权限")
                .setMessage("$testName 需要通知权限。\n是否打开通知设置？")
                .setPositiveButton("去设置") { _, _ -> probeManager.openNotificationSettings() }
                .setNegativeButton("取消", null)
                .show()
            return false
        }

        // 2. 精确闹钟权限（Android 12+）
        if (!probeManager.canScheduleExactAlarms()) {
            AlertDialog.Builder(this)
                .setTitle("需要精确闹钟权限")
                .setMessage("$testName 使用 AlarmManager 定时触发，需要「精确闹钟」权限。\n是否打开设置授权？")
                .setPositiveButton("去设置") { _, _ -> probeManager.openExactAlarmSettings() }
                .setNegativeButton("取消", null)
                .show()
            return false
        }

        // 3. 全屏通知权限（Android 14+）
        if (!probeManager.canUseFullScreenIntent()) {
            AlertDialog.Builder(this)
                .setTitle("需要全屏通知权限")
                .setMessage(
                    "$testName 需要「全屏通知」权限才能在锁屏时显示全屏界面。\n\n" +
                    "未授予时，系统会退化为锁屏上的展开式横幅，而不是真正打开全屏 Activity。\n\n" +
                    "是否立即授权？"
                )
                .setPositiveButton("去授权") { _, _ -> probeManager.openFullScreenIntentSettings() }
                .setNegativeButton("仍然测试") { _, _ ->
                    // 用户选择在没有全屏权限的情况下仍然测试（观察退化行为）
                    ProbeLogStore.log(testName, "⚠️ 全屏权限未授予，观察退化行为")
                    executeFullScreenTest(testName)
                }
                .show()
            return false
        }

        return true
    }

    private fun executeFullScreenTest(testName: String) {
        if (testName.contains("③")) {
            probeManager.scheduleFullScreenProbe(
                NotificationProbeManager.PROBE_TYPE_FULL_SCREEN_CALL, 30_000L
            )
        } else {
            probeManager.scheduleFullScreenProbe(
                NotificationProbeManager.PROBE_TYPE_ALARM_FULL, 30_000L
            )
        }
    }

    // ========================== 权限请求 ==========================

    private fun setupPermissionRequest() {
        // Android 13+ 请求通知权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // ========================== 权限状态面板 ==========================

    private fun refreshPermissionStatus() {
        val notifEnabled = probeManager.areNotificationsEnabled()
        val fullScreenOk = probeManager.canUseFullScreenIntent()
        val exactAlarmOk = probeManager.canScheduleExactAlarms()
        val batteryIgnored = probeManager.isIgnoringBatteryOptimizations()

        val status = buildString {
            appendLine("通知权限：${if (notifEnabled) "✅ 允许" else "❌ 拒绝"}")
            appendLine("全屏通知(canUseFullScreenIntent)：${if (fullScreenOk) "✅ 允许" else "❌ 拒绝"}${if (Build.VERSION.SDK_INT < 34) " (<Android14 默认允许)" else ""}")
            appendLine("精确闹钟(canScheduleExactAlarms)：${if (exactAlarmOk) "✅ 允许" else "❌ 拒绝"}${if (Build.VERSION.SDK_INT < 31) " (<Android12 默认允许)" else ""}")
            appendLine("锁屏通知：需手动确认(系统设置→通知→锁屏)")
            appendLine("电池优化：${if (batteryIgnored) "✅ 已忽略" else "⚠️ 未忽略(可能被限制)"}")
            appendLine("───────────────────")
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        }
        binding.tvPermissionStatus.text = status
    }

    // ========================== 设置菜单 ==========================

    private fun showSettingsMenu(anchor: android.view.View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "通知设置")
        popup.menu.add(0, 2, 1, "全屏通知权限")
        popup.menu.add(0, 3, 2, "精确闹钟权限")
        popup.menu.add(0, 4, 3, "电池优化设置")
        popup.menu.add(0, 5, 4, "应用详情页")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> probeManager.openNotificationSettings()
                2 -> probeManager.openFullScreenIntentSettings()
                3 -> probeManager.openExactAlarmSettings()
                4 -> probeManager.openBatteryOptimizationSettings()
                5 -> probeManager.openAppDetailSettings()
            }
            true
        }
        popup.show()
    }

    // ========================== 日志自动刷新 ==========================

    private fun setupLogRefresh() {
        ProbeLogStore.onLogChanged = {
            runOnUiThread {
                binding.tvLog.text = ProbeLogStore.getAllLogs()
                (binding.tvLog.parent.parent as? android.widget.ScrollView)?.post {
                    (binding.tvLog.parent.parent as? android.widget.ScrollView)
                        ?.fullScroll(android.view.View.FOCUS_DOWN)
                }
            }
        }
    }
}
