package com.probe.notificationprobe

import android.net.Uri
import android.content.Context
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.os.Handler
import android.os.Looper

/** 系统电话界面的接听、拒接、挂断都会进入此对象。 */
class ProbeConnection(
    private val context: Context,
    private val callId: String,
    callerName: String,
    callerAddress: Uri?,
) : Connection() {
    private var ended = false
    val acceptedByRegistry: Boolean

    init {
        callerAddress?.let { setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
        setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
        // This is an app-managed network call, not a modem/PSTN call. Telecom must use
        // MODE_IN_COMMUNICATION so Android's audio policy permits WebRTC AudioRecord.
        setAudioModeIsVoip(true)
        acceptedByRegistry = RemoteCallRegistry.register(callId, this)
    }

    override fun onAnswer() {
        if (ended) return
        if (!AiCallSettings.hasValidEndpoint(context)) {
            ProbeLogStore.log("CALL_CONNECT_CONFIG_ERROR", "callId=$callId; endpoint is not configured")
            reportRemoteEvent("failed", "Pipecat 地址未配置")
            finish(DisconnectCause(DisconnectCause.ERROR, "请先配置电脑端 Pipecat 地址"))
            return
        }
        ProbeLogStore.log("L5_ON_ANSWER", "callId=$callId; starting Pipecat WebRTC")
        RemoteCallRegistry.markAnswered(callId)
        reportRemoteEvent("answer")
        setDialing()
        AiCallSessionService.start(context, callId, object : AiCallSessionService.SessionCallback {
            override fun onTransportConnected() {
                Handler(Looper.getMainLooper()).post {
                    if (!ended) {
                        ProbeLogStore.log("CALL_WEBRTC_TRANSPORT_CONNECTED", "callId=$callId")
                        reportRemoteEvent("connected")
                        setActive()
                    }
                }
            }

            override fun onFailed(reason: String) {
                Handler(Looper.getMainLooper()).post {
                    if (!ended) {
                        ProbeLogStore.log("CALL_WEBRTC_FAILED", "callId=$callId; $reason")
                        reportRemoteEvent("failed", reason)
                        finish(DisconnectCause(DisconnectCause.ERROR, reason))
                    }
                }
            }
        })
    }

    override fun onReject() {
        if (ended) return
        ProbeLogStore.log("L5_ON_REJECT", "callId=$callId; closing Pipecat")
        reportRemoteEvent("reject")
        finish(DisconnectCause(DisconnectCause.REJECTED))
    }

    override fun onDisconnect() {
        if (ended) return
        ProbeLogStore.log("L5_ON_DISCONNECT", "callId=$callId; closing Pipecat")
        reportRemoteEvent("hangup")
        finish(DisconnectCause(DisconnectCause.LOCAL))
    }

    override fun onCallAudioStateChanged(state: CallAudioState) {
        super.onCallAudioStateChanged(state)
        AiCallSessionService.setMicrophoneEnabled(context, callId, !state.isMuted)
    }

    fun disconnectFromRemote(reason: String) {
        Handler(Looper.getMainLooper()).post {
            if (!ended) {
                ProbeLogStore.log("CALL_REMOTE_END", "callId=$callId reason=$reason")
                finish(DisconnectCause(DisconnectCause.REMOTE, reason))
            }
        }
    }

    private fun reportRemoteEvent(type: String, reason: String? = null) {
        if (RemoteCallRegistry.isRemote(callId)) {
            RemoteCallControlService.sendCallEvent(type, callId, reason)
        }
    }

    private fun finish(cause: DisconnectCause) {
        if (ended) return
        ended = true
        AiCallSessionService.stop(context, callId)
        RemoteCallRegistry.unregister(callId, this)
        RemoteCallRegistry.forget(callId)
        setDisconnected(cause)
        destroy()
    }
}
