package com.teilen.app.data.storage

import android.content.Context
import com.teilen.app.data.model.PausedLanTransfer
import org.json.JSONArray

/**
 * Persists >30 MB Direct LAN transfers that paused due to offline link loss
 * so they can be resumed from their exact byte offset upon reconnection.
 */
object PausedTransferStore {

    private const val PREFS = "teilen_paused_transfers"
    private const val KEY_LIST = "paused_list"

    @Synchronized
    fun save(context: Context, item: PausedLanTransfer) {
        val current = getAll(context).toMutableList()
        current.removeAll { it.uploadId == item.uploadId || it.messageId == item.messageId }
        current.add(0, item)
        persist(context, current)
    }

    @Synchronized
    fun getAll(context: Context): List<PausedLanTransfer> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { PausedLanTransfer.fromJson(it) }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun remove(context: Context, uploadIdOrMessageId: String) {
        val current = getAll(context).toMutableList()
        val changed = current.removeAll {
            it.uploadId == uploadIdOrMessageId || it.messageId == uploadIdOrMessageId
        }
        if (changed) {
            persist(context, current)
        }
    }

    private fun persist(context: Context, list: List<PausedLanTransfer>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIST, arr.toString())
            .apply()
    }
}
