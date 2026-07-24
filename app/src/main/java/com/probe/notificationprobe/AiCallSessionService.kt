package com.probe.notificationprobe

import ai.pipecat.client.PipecatClientOptions
import ai.pipecat.client.PipecatEventCallbacks
import ai.pipecat.client.small_webrtc_transport.PipecatClientSmallWebRTC
import ai.pipecat.client.small_webrtc_transport.SmallWebRTCTransport
import ai.pipecat.client.small_webrtc_transport.SmallWebRTCTransportConnectParams
import ai.pipecat.client.types.APIRequest
import ai.pipecat.client.types.BotReadyData
import ai.pipecat.client.types.Value
import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

/**
 * Owns exactly one Pipecat connection for a Telecom call. It deliberately never invokes
 * SmallWebRTCTransport.updateMic(), because Android Telecom remains the audio-route owner.
 */
class AiCallSessionService : Service() {
    interface SessionCallback {
        fun onTransportConnected()
        fun onFailed(reason: String)
    }

    private var callId: String? = null
    private var client: PipecatClientSmallWebRTC? = null
    private var connected = false
    private var mediaReady = false
    private var microphoneEnabled = true
    private var connectRequestSettled = true
    private var stopRequested = false
    private var connectWatchdog: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession(intent.getStringExtra(EXTRA_CALL_ID).orEmpty())
            ACTION_STOP -> stopSession(intent.getStringExtra(EXTRA_CALL_ID))
            ACTION_SET_MIC -> {
                microphoneEnabled = intent.getBooleanExtra(EXTRA_MIC_ENABLED, true)
                if (mediaReady) client?.enableMic(microphoneEnabled)
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession(newCallId: String) {
        if (newCallId.isBlank() || callId == newCallId && client != null) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            callbacks.remove(newCallId)?.onFailed("未授予麦克风权限")
            stopSelf()
            return
        }
        callId = newCallId
        connectRequestSettled = false
        stopRequested = false
        startForeground(NOTIFICATION_ID, createNotification())
        connectWatchdog = Runnable {
            if (callId == newCallId && !connected) fail(newCallId, "WebRTC 连接超时")
        }.also { mainHandler.postDelayed(it, CONNECT_TIMEOUT_MS) }
        val callbacks = object : PipecatEventCallbacks() {
            override fun onConnected() {
                if (callId == newCallId && !stopRequested && !connected) {
                    connected = true
                    AiCallSessionService.callbacks[newCallId]?.onTransportConnected()
                    // WebRTC must not open AudioRecord while Telecom still considers this
                    // call ringing/dialing: Android will permanently silence that record track.
                    // Give Telecom's setActive() audio-mode transition a short settling window.
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (callId == newCallId && connected) {
                            mediaReady = true
                            client?.enableMic(microphoneEnabled)
                            ProbeLogStore.log("CALL_MIC_ENABLE_REQUESTED", "callId=$newCallId enabled=$microphoneEnabled")
                        }
                    }, TELECOM_AUDIO_SETTLE_MS)
                }
            }

            override fun onBotReady(data: BotReadyData) {
                ProbeLogStore.log("CALL_BOT_READY", "callId=$newCallId version=${data.version}")
            }

            override fun onBackendError(message: String) = fail(newCallId, message)

            override fun onDisconnected() {
                fail(newCallId, if (connected) "WebRTC 连接已断开" else "WebRTC 连接在就绪前断开")
            }
        }
        client = PipecatClientSmallWebRTC(
            SmallWebRTCTransport(applicationContext),
            PipecatClientOptions(callbacks = callbacks, enableMic = false, enableCam = false),
        )
        val endpoint = AiCallSettings.endpoint(this)
        val requestData = Value.Object(
            "callId" to Value.Str(newCallId),
            "agentSessionId" to Value.Str(RemoteCallRegistry.agentSessionId(newCallId) ?: newCallId),
        )
        client!!.connect(
            SmallWebRTCTransportConnectParams(
                webrtcRequestParams = APIRequest(
                    endpoint = endpoint,
                    requestData = requestData,
                    timeoutMs = API_REQUEST_TIMEOUT_MS,
                ),
            ),
        ).withCallback { result ->
            mainHandler.post {
                if (callId != newCallId) return@post
                connectRequestSettled = true
                connectWatchdog?.let(mainHandler::removeCallbacks)
                connectWatchdog = null
                ProbeLogStore.log(
                    "CALL_WEBRTC_REQUEST_SETTLED",
                    "callId=$newCallId ok=${result.ok} stopRequested=$stopRequested",
                )
                if (stopRequested) {
                    completeStop(newCallId)
                } else {
                    result.errorOrNull?.let { fail(newCallId, it.toString()) }
                }
            }
        }
        ProbeLogStore.log("CALL_WEBRTC_CONNECTING", "callId=$newCallId endpoint=$endpoint")
    }

    private fun fail(failedCallId: String, reason: String) {
        if (callId != failedCallId) return
        callbacks.remove(failedCallId)?.onFailed(reason)
        requestStop(failedCallId)
    }

    private fun stopSession(expectedCallId: String?) {
        if (expectedCallId != null && expectedCallId != callId) return
        requestStop(expectedCallId)
    }

    /**
     * Ends the Telecom-facing session immediately, but never destroys WebRTC while the SDK's
     * non-cancellable HTTP negotiation is still in flight. A late /api/offer response otherwise
     * races PeerConnection.setRemoteDescription() against disconnect() and crashes native WebRTC.
     */
    private fun requestStop(expectedCallId: String?) {
        val activeCallId = callId ?: return
        if (expectedCallId != null && expectedCallId != activeCallId) return
        if (stopRequested) return
        stopRequested = true
        connected = false
        mediaReady = false
        callbacks.remove(activeCallId)
        connectWatchdog?.let(mainHandler::removeCallbacks)
        connectWatchdog = null
        if (!connectRequestSettled) {
            ProbeLogStore.log("CALL_WEBRTC_DRAINING", "callId=$activeCallId waitingForConnectRequest=true")
            return
        }
        completeStop(activeCallId)
    }

    private fun completeStop(expectedCallId: String) {
        if (callId != expectedCallId || !connectRequestSettled) return
        client?.disconnect()
        client = null
        connected = false
        mediaReady = false
        microphoneEnabled = true
        callbacks.remove(expectedCallId)
        callId = null
        stopRequested = false
        mainHandler.removeCallbacksAndMessages(null)
        ProbeLogStore.log("CALL_WEBRTC_RELEASED", "callId=$expectedCallId")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        // requestStop() keeps this foreground service alive until connect() settles. If Android
        // destroys the process independently, native resources die with it; calling disconnect()
        // here while negotiation is pending would recreate the setRemoteDescription race.
        if (connectRequestSettled) {
            client?.disconnect()
            client = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("AI 通话已连接")
        .setContentText("正在通过本地 Pipecat WebRTC 传输音频")
        .setOngoing(true)
        .build()

    companion object {
        private const val CHANNEL_ID = "ai_call_session"
        private const val NOTIFICATION_ID = 5101
        private const val ACTION_START = "com.probe.notificationprobe.ai.START"
        private const val ACTION_STOP = "com.probe.notificationprobe.ai.STOP"
        private const val ACTION_SET_MIC = "com.probe.notificationprobe.ai.SET_MIC"
        private const val EXTRA_CALL_ID = "call_id"
        private const val EXTRA_MIC_ENABLED = "mic_enabled"
        private const val TELECOM_AUDIO_SETTLE_MS = 500L
        private const val API_REQUEST_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private val callbacks = ConcurrentHashMap<String, SessionCallback>()

        fun start(context: Context, callId: String, callback: SessionCallback) {
            callbacks[callId] = callback
            ensureChannel(context)
            ContextCompat.startForegroundService(context, Intent(context, AiCallSessionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CALL_ID, callId)
            })
        }

        fun stop(context: Context, callId: String) {
            if (!callbacks.containsKey(callId)) return
            context.startService(Intent(context, AiCallSessionService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_CALL_ID, callId)
            })
        }

        fun setMicrophoneEnabled(context: Context, callId: String, enabled: Boolean) {
            if (!callbacks.containsKey(callId)) return
            context.startService(Intent(context, AiCallSessionService::class.java).apply {
                action = ACTION_SET_MIC
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_MIC_ENABLED, enabled)
            })
        }

        private fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AI 通话", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }
}
