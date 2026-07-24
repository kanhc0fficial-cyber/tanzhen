package com.probe.notificationprobe

import android.app.Application
import android.util.Log

/**
 * 自定义 Application —— 在进程级 onCreate() 中初始化 ProbeLogStore。
 *
 * 确保无论是 MainActivity、BroadcastReceiver 还是 Service 冷启动，
 * ProbeLogStore 都已经初始化完毕，可以写入磁盘日志。
 */
class ProbeApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        ProbeLogStore.init(this)
        Log.i("NotificationProbe", "APPLICATION_ON_CREATE ProbeLogStore initialized")
        ProbeLogStore.log("APPLICATION_ON_CREATE", "进程启动，日志系统就绪")
    }

    companion object {
        @Volatile var instance: ProbeApplication? = null
            private set
    }
}
