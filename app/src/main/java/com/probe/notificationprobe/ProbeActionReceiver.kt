package com.probe.notificationprobe

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 处理通知内的按钮动作（接听、拒绝等）。
 */
class ProbeActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_ACCEPT = "com.probe.notificationprobe.ACTION_ACCEPT"
        const val ACTION_DECLINE = "com.probe.notificationprobe.ACTION_DECLINE"
        const val ACTION_DISMISS = "com.probe.notificationprobe.ACTION_DISMISS"

        const val EXTRA_NOTIFICATION_ID = "notification_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)

        ProbeLogStore.log("ActionReceiver", "收到动作: $action, notifId=$notifId")

        // 停止铃声服务的辅助函数
        fun stopRingtoneService(ctx: Context) {
            val stopIntent = Intent(ctx, ProbeRingtoneService::class.java).apply {
                this.action = ProbeRingtoneService.ACTION_STOP
            }
            ctx.startService(stopIntent)
        }

        when (action) {
            ACTION_ACCEPT -> {
                ProbeLogStore.log("ActionReceiver", "✅ 用户点击「接听」")
                stopRingtoneService(context)
                if (notifId >= 0) {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(notifId)
                }
            }
            ACTION_DECLINE -> {
                ProbeLogStore.log("ActionReceiver", "❌ 用户点击「拒绝」")
                stopRingtoneService(context)
                // 取消通知
                if (notifId >= 0) {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(notifId)
                }
            }
            ACTION_DISMISS -> {
                ProbeLogStore.log("ActionReceiver", "🗑 通知被划掉")
                stopRingtoneService(context)
            }
        }
    }
}
