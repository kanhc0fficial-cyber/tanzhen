package com.probe.notificationprobe

import android.net.Uri
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.TelecomManager

/** 系统电话界面的接听、拒接、挂断都会进入此对象。 */
class ProbeConnection(
    private val callId: String,
    callerName: String,
    callerAddress: Uri?,
) : Connection() {

    init {
        callerAddress?.let { setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
        setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
    }

    override fun onAnswer() {
        ProbeLogStore.log("L5_ON_ANSWER", "callId=$callId; signaling pending (Level 5 network phase)")
        setActive()
    }

    override fun onReject() {
        ProbeLogStore.log("L5_ON_REJECT", "callId=$callId; signaling pending (Level 5 network phase)")
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
    }

    override fun onDisconnect() {
        ProbeLogStore.log("L5_ON_DISCONNECT", "callId=$callId; signaling pending (Level 5 network phase)")
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
    }
}
