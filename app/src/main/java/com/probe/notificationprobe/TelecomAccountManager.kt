package com.probe.notificationprobe

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.UUID

/** Level 5 的唯一 Telecom 入口；不依赖旧的通知、Activity 或 ToneGenerator。 */
class TelecomAccountManager(private val context: Context) {

    data class AccountStatus(
        val registered: Boolean,
        val enabled: Boolean,
        val incomingCallPermitted: Boolean?,
    )

    private val telecomManager = context.getSystemService(TelecomManager::class.java)

    val phoneAccountHandle = PhoneAccountHandle(
        ComponentName(context, ProbeConnectionService::class.java),
        ACCOUNT_ID,
    )

    fun registerPhoneAccount() {
        val account = PhoneAccount.builder(phoneAccountHandle, ACCOUNT_LABEL)
            .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
            .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL))
            .build()
        telecomManager.registerPhoneAccount(account)
        preferences.edit().putBoolean(KEY_ACCOUNT_REGISTERED, true).apply()
        ProbeLogStore.log("L5_ACCOUNT_REGISTERED", "handle=$phoneAccountHandle")
    }

    fun getAccountStatus(): AccountStatus {
        // 部分 HyperOS 版本会在账户尚未注册时，让 getPhoneAccount() 和
        // callCapablePhoneAccounts 抛出 READ_PHONE_NUMBERS SecurityException。
        // 本实验不读取电话号码，因此对自有账户查询逐项降级，不申请该敏感权限。
        val systemAccount = try {
            telecomManager.getPhoneAccount(phoneAccountHandle)
        } catch (e: SecurityException) {
            ProbeLogStore.log("L5_ACCOUNT_QUERY_RESTRICTED", e.message ?: "SecurityException")
            null
        }
        val registered = systemAccount != null || preferences.getBoolean(KEY_ACCOUNT_REGISTERED, false)
        val permitted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                telecomManager.isIncomingCallPermitted(phoneAccountHandle)
            } catch (e: SecurityException) {
                ProbeLogStore.log("L5_PERMISSION_QUERY_RESTRICTED", e.message ?: "SecurityException")
                false
            }
        } else {
            null
        }
        val enabled = systemAccount?.isEnabled ?: permitted ?: false
        return AccountStatus(registered, enabled, permitted)
    }

    private val preferences
        get() = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun scheduleLocalIncomingCall(delayMillis: Long = LOCAL_CALL_DELAY_MS) {
        val scheduledAt = System.currentTimeMillis() + delayMillis
        val callId = "local-${UUID.randomUUID()}"
        val intent = Intent(context, Level5IncomingCallReceiver::class.java).apply {
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_CALLER_NAME, "Level 5 本地模拟来电")
            putExtra(EXTRA_CALLER_ADDRESS, "tel:10086")
            putExtra(EXTRA_SCHEDULED_TIME, scheduledAt)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            LOCAL_CALL_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, scheduledAt, pendingIntent)
        ProbeLogStore.log("L5_LOCAL_CALL_SCHEDULED", "callId=$callId scheduledAt=$scheduledAt")
    }

    fun reportIncomingCall(callId: String, callerName: String, callerAddress: String, scheduledTime: Long) {
        val extras = Bundle().apply {
            putString(EXTRA_CALL_ID, callId)
            putString(EXTRA_CALLER_NAME, callerName)
            putParcelable(EXTRA_CALLER_ADDRESS, Uri.parse(callerAddress))
            putLong(EXTRA_SCHEDULED_TIME, scheduledTime)
        }
        try {
            telecomManager.addNewIncomingCall(phoneAccountHandle, extras)
            ProbeLogStore.log("L5_ADD_NEW_INCOMING_CALL", "callId=$callId")
        } catch (e: SecurityException) {
            ProbeLogStore.log("L5_INCOMING_CALL_SECURITY_EXCEPTION", "${e.message}")
        } catch (e: Exception) {
            ProbeLogStore.log("L5_INCOMING_CALL_ERROR", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    companion object {
        const val ACCOUNT_ID = "notification-probe-system-managed"
        private const val ACCOUNT_LABEL = "通知探针 Telecom 实验"
        const val EXTRA_CALL_ID = "com.probe.notificationprobe.extra.CALL_ID"
        const val EXTRA_CALLER_NAME = "com.probe.notificationprobe.extra.CALLER_NAME"
        const val EXTRA_CALLER_ADDRESS = "com.probe.notificationprobe.extra.CALLER_ADDRESS"
        const val EXTRA_SCHEDULED_TIME = "com.probe.notificationprobe.extra.SCHEDULED_TIME"
        private const val LOCAL_CALL_DELAY_MS = 30_000L
        private const val LOCAL_CALL_REQUEST_CODE = 5005
        private const val PREFERENCES_NAME = "level5_telecom"
        private const val KEY_ACCOUNT_REGISTERED = "account_registered"
    }
}
