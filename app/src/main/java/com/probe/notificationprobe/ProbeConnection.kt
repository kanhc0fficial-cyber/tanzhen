package com.probe.notificationprobe

import android.net.Uri
import android.content.Context
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.TelecomManager

/** 系统电话界面的接听、拒接、挂断都会进入此对象。 */
class ProbeConnection(
    private val context: Context,
    private val callId: String,
    callerName: String,
    callerAddress: Uri?,
) : Connection() {

    init {
        callerAddress?.let { setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
        setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
        // This is an app-managed network call, not a modem/PSTN call. Telecom must use
        // MODE_IN_COMMUNICATION so Android's audio policy permits WebRTC AudioRecord.
        setAudioModeIsVoip(true)
    }

    override fun onAnswer() {
        if (!AiCallSettings.hasValidEndpoint(context)) {
            ProbeLogStore.log("CALL_CONNECT_CONFIG_ERROR", "callId=$callId; endpoint is not configured")
            setDisconnected(DisconnectCause(DisconnectCause.ERROR, "请先配置电脑端 Pipecat 地址"))
            destroy()
            return
        }
        ProbeLogStore.log("L5_ON_ANSWER", "callId=$callId; starting Pipecat WebRTC")
        setDialing()
        AiCallSessionService.start(context, callId, object : AiCallSessionService.SessionCallback {
            override fun onConnected() {
                ProbeLogStore.log("CALL_WEBRTC_CONNECTED", "callId=$callId")
                setActive()
            }

            override fun onFailed(reason: String) {
                ProbeLogStore.log("CALL_WEBRTC_FAILED", "callId=$callId; $reason")
                setDisconnected(DisconnectCause(DisconnectCause.ERROR, reason))
                destroy()
            }
        })
    }

    override fun onReject() {
        ProbeLogStore.log("L5_ON_REJECT", "callId=$callId; closing Pipecat")
        AiCallSessionService.stop(context, callId)
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
    }

    override fun onDisconnect() {
        ProbeLogStore.log("L5_ON_DISCONNECT", "callId=$callId; closing Pipecat")
        AiCallSessionService.stop(context, callId)
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
    }

    override fun onCallAudioStateChanged(state: CallAudioState) {
        super.onCallAudioStateChanged(state)
        AiCallSessionService.setMicrophoneEnabled(context, callId, !state.isMuted)
    }
}
