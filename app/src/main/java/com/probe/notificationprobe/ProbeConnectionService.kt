package com.probe.notificationprobe

import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause

/** Telecom 在 addNewIncomingCall 后绑定此系统管理服务。 */
class ProbeConnectionService : ConnectionService() {
    @Suppress("DEPRECATION")
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: android.telecom.PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val callId = request.extras.getString(TelecomAccountManager.EXTRA_CALL_ID) ?: "missing-call-id"
        val callerName = request.extras.getString(TelecomAccountManager.EXTRA_CALLER_NAME) ?: "未知来电"
        val callerAddress = request.extras.getParcelable<android.net.Uri>(
            TelecomAccountManager.EXTRA_CALLER_ADDRESS,
        )
        ProbeLogStore.log("L5_ON_CREATE_INCOMING_CONNECTION", "callId=$callId")
        return ProbeConnection(applicationContext, callId, callerName, callerAddress).apply {
            if (acceptedByRegistry) {
                setRinging()
            } else {
                setDisconnected(DisconnectCause(DisconnectCause.CANCELED, "来电已取消或过期"))
                destroy()
            }
        }
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: android.telecom.PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        ProbeLogStore.log("L5_INCOMING_CONNECTION_FAILED", "${request.extras.getString(TelecomAccountManager.EXTRA_CALL_ID)}")
        super.onCreateIncomingConnectionFailed(connectionManagerPhoneAccount, request)
    }
}
