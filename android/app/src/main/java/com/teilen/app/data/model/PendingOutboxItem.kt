package com.teilen.app.data.model

import org.json.JSONObject

/**
 * An item queued in the offline outbox waiting for network reconnection.
 */
data class PendingOutboxItem(
    val id: String,
    val text: String,
    val type: String,
    val ttlSeconds: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val sessionId: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("text", text)
        put("type", type)
        put("ttlSeconds", ttlSeconds)
        put("createdAt", createdAt)
        if (!sessionId.isNullOrBlank()) put("sessionId", sessionId)
    }

    companion object {
        fun fromJson(json: JSONObject): PendingOutboxItem = PendingOutboxItem(
            id = json.optString("id"),
            text = json.optString("text"),
            type = json.optString("type", "TEXT"),
            ttlSeconds = json.optLong("ttlSeconds", 3600L),
            createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            sessionId = json.optString("sessionId").takeIf { it.isNotBlank() }
        )
    }
}
