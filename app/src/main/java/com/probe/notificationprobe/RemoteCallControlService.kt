package com.probe.notificationprobe

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min

/** Persistent, low-frequency control channel. Audio never travels over this socket. */
class RemoteCallControlService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()
    private var socket: WebSocket? = null
    private var reconnectAttempt = 0
    private var stopping = false
    private val pendingEvents = ConcurrentLinkedQueue<String>()

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        startForeground(NOTIFICATION_ID, notification("正在连接电脑来电服务…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopControl()
            ACTION_EVENT -> sendEvent(intent.getStringExtra(EXTRA_PAYLOAD).orEmpty())
            else -> restartConnection()
        }
        return START_STICKY
    }

    private fun connect() {
        if (stopping || socket != null) return
        val endpoint = AiCallSettings.controlEndpoint(this)
        if (!AiCallSettings.hasValidControlEndpoint(this)) {
            updateNotification("控制地址未配置")
            return
        }
        val request = Request.Builder().url(endpoint).apply {
            AiCallSettings.controlToken(this@RemoteCallControlService).takeIf { it.isNotEmpty() }
                ?.let { header("X-Control-Token", it) }
        }.build()
        socket = client.newWebSocket(request, listener)
        ProbeLogStore.log("CONTROL_CONNECTING", "endpoint=$endpoint")
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (socket !== webSocket) {
                webSocket.cancel()
                return
            }
            reconnectAttempt = 0
            webSocket.send(
                JSONObject()
                    .put("type", "hello")
                    .put("activeCallIds", JSONArray(RemoteCallRegistry.activeRemoteCallIds().toList()))
                    .toString(),
            )
            while (true) webSocket.send(pendingEvents.poll() ?: break)
            updateNotification("远程 AI 来电已就绪")
            ProbeLogStore.log("CONTROL_CONNECTED", response.message)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                handleMessage(JSONObject(text))
            } catch (e: Exception) {
                ProbeLogStore.log("CONTROL_BAD_MESSAGE", "${e.javaClass.simpleName}: ${e.message}")
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected(webSocket, "$code $reason")
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            disconnected(webSocket, t.message ?: t.javaClass.simpleName)
    }

    @Synchronized
    private fun disconnected(webSocket: WebSocket, reason: String) {
        if (socket !== webSocket) return
        socket = null
        if (stopping) return
        ProbeLogStore.log("CONTROL_DISCONNECTED", reason)
        updateNotification("控制连接断开，正在重连…")
        val delay = min(60_000L, 1_000L shl min(reconnectAttempt++, 6))
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delay)
    }

    private val reconnectRunnable = Runnable { connect() }

    private fun restartConnection() {
        stopping = false
        handler.removeCallbacks(reconnectRunnable)
        socket?.cancel()
        socket = null
        reconnectAttempt = 0
        connect()
    }

    private fun handleMessage(message: JSONObject) {
        val type = message.optString("type")
        val callId = message.optString("callId")
        when (type) {
            "incoming_call" -> handleIncomingCall(
                callId,
                message.optString("callerName", "AI 助手"),
                message.optLong("expiresAt", 0L),
                message.optString("agentSessionId"),
            )
            "call_cancelled", "call_ended" -> {
                if (callId.isNotBlank()) RemoteCallRegistry.endFromComputer(callId, message.optString("reason", type))
            }
        }
    }

    private fun handleIncomingCall(callId: String, callerName: String, expiresAt: Long, agentSessionId: String) {
        val nowSeconds = System.currentTimeMillis() / 1000L
        if (!isUuid(callId) || agentSessionId.isBlank() || agentSessionId.length > 128 ||
            expiresAt <= nowSeconds || expiresAt > nowSeconds + MAX_FUTURE_SECONDS) {
            ProbeLogStore.log("CONTROL_CALL_REJECTED", "invalid or expired callId=$callId expiresAt=$expiresAt")
            return
        }
        if (!rememberOnce(callId)) {
            ProbeLogStore.log("CONTROL_CALL_DUPLICATE", "callId=$callId")
            return
        }
        RemoteCallRegistry.markRemote(callId, agentSessionId)
        TelecomAccountManager(this).reportIncomingCall(callId, callerName.take(80), "tel:ai", System.currentTimeMillis())
        handler.postDelayed({
            if (RemoteCallRegistry.expireIfRinging(callId, "expired")) {
                sendCallEvent("hangup", callId, "expired")
            }
        }, (expiresAt - nowSeconds) * 1000L)
        ProbeLogStore.log("CONTROL_INCOMING_CALL", "callId=$callId expiresAt=$expiresAt")
    }

    private fun isUuid(value: String): Boolean = try {
        UUID.fromString(value).toString() == value.lowercase()
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun rememberOnce(callId: String): Boolean {
        val preferences = getSharedPreferences(SEEN_PREFERENCES, MODE_PRIVATE)
        val seen = preferences.getStringSet(KEY_SEEN_IDS, emptySet()).orEmpty().toMutableSet()
        if (!seen.add(callId)) return false
        while (seen.size > MAX_SEEN_IDS) seen.remove(seen.first())
        preferences.edit().putStringSet(KEY_SEEN_IDS, seen).apply()
        return true
    }

    private fun sendEvent(payload: String) {
        if (payload.isBlank() || socket?.send(payload) == true) return
        while (pendingEvents.size >= MAX_PENDING_EVENTS) pendingEvents.poll()
        pendingEvents.add(payload)
        ProbeLogStore.log("CONTROL_EVENT_QUEUED", payload)
        connect()
    }

    private fun stopControl() {
        stopping = true
        handler.removeCallbacksAndMessages(null)
        socket?.close(1000, "stopped by user")
        socket = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        socket?.cancel()
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("AI 远程来电服务")
        .setContentText(text)
        .setOngoing(true)
        .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val CHANNEL_ID = "remote_call_control"
        private const val NOTIFICATION_ID = 5201
        private const val ACTION_START = "com.probe.notificationprobe.control.START"
        private const val ACTION_STOP = "com.probe.notificationprobe.control.STOP"
        private const val ACTION_EVENT = "com.probe.notificationprobe.control.EVENT"
        private const val EXTRA_PAYLOAD = "payload"
        private const val SEEN_PREFERENCES = "remote_call_seen"
        private const val KEY_SEEN_IDS = "seen_ids"
        private const val MAX_SEEN_IDS = 200
        private const val MAX_PENDING_EVENTS = 50
        private const val MAX_FUTURE_SECONDS = 300L

        fun start(context: Context) {
            ensureChannel(context)
            ContextCompat.startForegroundService(context, Intent(context, RemoteCallControlService::class.java).apply {
                action = ACTION_START
            })
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RemoteCallControlService::class.java).apply { action = ACTION_STOP })
        }

        fun sendCallEvent(type: String, callId: String, reason: String? = null) {
            val context = ProbeApplication.instance ?: return
            val payload = JSONObject().put("type", type).put("callId", callId).apply {
                reason?.let { put("reason", it) }
            }.toString()
            context.startService(Intent(context, RemoteCallControlService::class.java).apply {
                action = ACTION_EVENT
                putExtra(EXTRA_PAYLOAD, payload)
            })
        }

        private fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "AI 远程来电", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }
}
