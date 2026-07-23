package com.probe.notificationprobe

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 探针日志存储 —— 内存 + 文件双重持久化。
 *
 * 内存日志：供 MainActivity 实时刷新显示
 * 文件日志：进程被系统冷启动后仍可追溯之前的事件
 *
 * 关键事件会写入磁盘：
 * ALARM_SCHEDULED / SERVICE_ON_CREATE / SERVICE_ON_START_COMMAND
 * START_FOREGROUND_DONE / WAKE_LOCK_ACQUIRED / AUDIO_FOCUS_RESULT
 * PLAYER_STARTED / PLAYER_ERROR / FULL_SCREEN_ACTIVITY_CREATE
 * FULL_SCREEN_ACTIVITY_DESTROY / SERVICE_DESTROYED
 */
object ProbeLogStore {

    private const val TAG = "NotificationProbe"
    private const val LOG_FILE_NAME = "probe_log.txt"
    private const val MAX_FILE_SIZE = 512 * 1024 // 512KB

    private val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val sdfFull = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val logs = CopyOnWriteArrayList<String>()

    private var logFile: File? = null

    /** 回调：日志变更时通知 UI 刷新 */
    var onLogChanged: (() -> Unit)? = null

    /** 初始化，传入 Application Context（幂等：重复调用不重复加载） */
    fun init(context: Context) {
        if (logFile != null) return // 已初始化，跳过
        logFile = File(context.filesDir, LOG_FILE_NAME)
        // 启动时加载磁盘日志到内存
        loadFromDisk()
    }

    /** 追加一条日志（内存 + 磁盘） */
    fun log(tag: String, message: String) {
        val ts = sdf.format(Date())
        val line = "[$ts] [$tag] $message"
        logs.add(line)
        appendToDisk(line)
        onLogChanged?.invoke()
    }

    /** 追加一条带完整时间戳的日志 */
    fun logWithTimestamp(tag: String, event: String, extra: String = "") {
        val fullTs = sdfFull.format(Date())
        val line = buildString {
            append("[$fullTs] [$tag] $event")
            if (extra.isNotBlank()) append(" | $extra")
        }
        logs.add(line)
        appendToDisk(line)
        onLogChanged?.invoke()
    }

    /** 获取所有日志文本 */
    fun getAllLogs(): String = logs.joinToString("\n")

    /** 清空日志（内存 + 磁盘） */
    fun clear() {
        logs.clear()
        logFile?.writeText("")
        onLogChanged?.invoke()
    }

    /** 记录通知触发的关键时间点 */
    fun logProbeEvent(
        probeType: String,
        scheduledTime: Long? = null,
        receiverTime: Long? = null,
        notifyTime: Long? = null,
        extra: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.appendLine("═══ $probeType ═══")
        scheduledTime?.let { sb.appendLine("  预定时间: ${sdfFull.format(Date(it))}") }
        receiverTime?.let { sb.appendLine("  Receiver 执行: ${sdfFull.format(Date(it))}") }
        notifyTime?.let { sb.appendLine("  通知提交: ${sdfFull.format(Date(it))}") }
        extra.forEach { (k, v) -> sb.appendLine("  $k: $v") }
        val entry = sb.toString().trimEnd()
        logs.add(entry)
        appendToDisk(entry)
        onLogChanged?.invoke()
    }

    // ========================== 磁盘持久化 ==========================

    private fun appendToDisk(line: String) {
        try {
            logFile?.let { file ->
                // 文件过大时截断前半部分
                if (file.exists() && file.length() > MAX_FILE_SIZE) {
                    val content = file.readText()
                    val half = content.length / 2
                    val newContent = content.substring(half)
                    file.writeText(newContent)
                }
                file.appendText("$line\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write log to disk: ${e.message}")
        }
    }

    private fun loadFromDisk() {
        try {
            logFile?.let { file ->
                if (file.exists()) {
                    val content = file.readText()
                    if (content.isNotBlank()) {
                        logs.add("─── 磁盘历史日志 ───")
                        content.lines().filter { it.isNotBlank() }.forEach { line ->
                            logs.add(line)
                        }
                        logs.add("─── 以上为历史日志 ───")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load log from disk: ${e.message}")
        }
    }
}
