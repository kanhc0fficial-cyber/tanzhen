package com.probe.notificationprobe

import java.util.concurrent.ConcurrentHashMap

/** Bridges control messages and Telecom callbacks without a global call-state Boolean. */
object RemoteCallRegistry {
    private val remoteCallIds = ConcurrentHashMap.newKeySet<String>()
    private val ringingCallIds = ConcurrentHashMap.newKeySet<String>()
    private val agentSessionIds = ConcurrentHashMap<String, String>()
    private val cancelledCallIds = ConcurrentHashMap.newKeySet<String>()
    private val connections = ConcurrentHashMap<String, ProbeConnection>()

    fun markRemote(callId: String, agentSessionId: String) {
        remoteCallIds.add(callId)
        ringingCallIds.add(callId)
        agentSessionIds[callId] = agentSessionId
    }

    fun markAnswered(callId: String) {
        ringingCallIds.remove(callId)
    }

    fun expireIfRinging(callId: String, reason: String): Boolean {
        if (!ringingCallIds.remove(callId)) return false
        endFromComputer(callId, reason)
        return true
    }

    fun isRemote(callId: String): Boolean = remoteCallIds.contains(callId)

    fun agentSessionId(callId: String): String? = agentSessionIds[callId]

    fun activeRemoteCallIds(): Set<String> = connections.keys.filterTo(mutableSetOf()) {
        remoteCallIds.contains(it)
    }

    fun register(callId: String, connection: ProbeConnection): Boolean {
        if (cancelledCallIds.contains(callId)) return false
        connections[callId] = connection
        return true
    }

    fun unregister(callId: String, connection: ProbeConnection) {
        connections.remove(callId, connection)
    }

    fun endFromComputer(callId: String, reason: String) {
        if (!remoteCallIds.contains(callId)) return
        ringingCallIds.remove(callId)
        cancelledCallIds.add(callId)
        connections[callId]?.disconnectFromRemote(reason)
    }

    fun forget(callId: String) {
        connections.remove(callId)
        remoteCallIds.remove(callId)
        ringingCallIds.remove(callId)
        agentSessionIds.remove(callId)
        cancelledCallIds.remove(callId)
    }
}
