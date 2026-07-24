package com.probe.notificationprobe

import android.content.Context

/** Persistent LAN/Tailscale endpoint used by the direct SmallWebRTC connection. */
object AiCallSettings {
    private const val PREFERENCES = "ai_call_settings"
    private const val KEY_ENDPOINT = "offer_endpoint"

    fun endpoint(context: Context): String =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(KEY_ENDPOINT, "")
            .orEmpty()
            .trim()

    fun saveEndpoint(context: Context, value: String) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENDPOINT, value.trim().trimEnd('/'))
            .apply()
    }

    fun hasValidEndpoint(context: Context): Boolean {
        val value = endpoint(context)
        return (value.startsWith("http://") || value.startsWith("https://")) &&
            value.endsWith("/api/offer")
    }
}
