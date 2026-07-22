package com.probe.notificationprobe

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 探针日志存储 —— 内存中保留所有测试日志，供 MainActivity 实时刷新。
 *
 * 每条日志带时间戳，支持追加、清空、获取全部。
 */
object ProbeLogStore {

    private val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val logs = CopyOnWriteArrayList<String>()

    /** 回调：日志变更时通知 UI 刷新 */
    var onLogChanged: (() -> Unit)? = null

    /** 追加一条日志 */
    fun log(tag: String, message: String) {
        val ts = sdf.format(Date())
        val line = "[$ts] [$tag] $message"
        logs.add(line)
        onLogChanged?.invoke()
    }

    /** 追加一条带完整时间戳的日志 */
    fun logWithTimestamp(tag: String, event: String, extra: String = "") {
        val fullTs = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
        val line = buildString {
            append("[$fullTs] [$tag] $event")
            if (extra.isNotBlank()) append(" | $extra")
        }
        logs.add(line)
        onLogChanged?.invoke()
    }

    /** 获取所有日志文本 */
    fun getAllLogs(): String = logs.joinToString("\n")

    /** 清空日志 */
    fun clear() {
        logs.clear()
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
        val sdfFull = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("═══ $probeType ═══")
        scheduledTime?.let { sb.appendLine("  预定时间: ${sdfFull.format(Date(it))}") }
        receiverTime?.let { sb.appendLine("  Receiver 执行: ${sdfFull.format(Date(it))}") }
        notifyTime?.let { sb.appendLine("  通知提交: ${sdfFull.format(Date(it))}") }
        extra.forEach { (k, v) -> sb.appendLine("  $k: $v") }
        logs.add(sb.toString().trimEnd())
        onLogChanged?.invoke()
    }
}
