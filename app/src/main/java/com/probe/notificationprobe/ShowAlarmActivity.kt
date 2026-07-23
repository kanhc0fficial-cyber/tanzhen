package com.probe.notificationprobe

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/**
 * setAlarmClock() 的 showIntent 目标 Activity。
 *
 * AlarmClockInfo 的 showIntent 是让系统/用户打开"查看闹钟详情"的界面，
 * 必须指向 Activity，不能和启动铃声服务的 operation 使用同一个 PendingIntent。
 */
class ShowAlarmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "闹钟探针已调度\n\n点击返回关闭"
            textSize = 20f
            setPadding(48, 48, 48, 48)
        }
        setContentView(tv)
        ProbeLogStore.log("SHOW_ALARM_ACTIVITY", "闹钟详情 Activity 打开")
    }
}
