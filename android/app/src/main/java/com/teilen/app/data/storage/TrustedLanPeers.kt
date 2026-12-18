package com.teilen.app.data.storage

import android.content.Context
import com.teilen.app.data.model.TrustedPeer
import org.json.JSONArray
import org.json.JSONObject

object TrustedLanPeers {

    private const val PREFS = "trusted_lan_peers"
    private const val KEY_PEERS = "peers_json"

    fun getAll(context: Context): List<TrustedPeer> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PEERS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<TrustedPeer>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val p = TrustedPeer.fromJson(obj)
                if (p.nodeId.isNotBlank()) list.add(p)
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun get(context: Context, nodeId: String): TrustedPeer? {
        return getAll(context).firstOrNull { it.nodeId.equals(nodeId, ignoreCase = true) }
    }

    fun isTrusted(context: Context, nodeId: String): Boolean {
        return get(context, nodeId) != null
    }

    fun save(context: Context, peer: TrustedPeer) {
        val current = getAll(context).toMutableList()
        current.removeAll { it.nodeId.equals(peer.nodeId, ignoreCase = true) }
        current.add(0, peer)
        persist(context, current)
    }

    fun updateIp(context: Context, nodeId: String, newIp: String) {
        val peer = get(context, nodeId) ?: return
        if (peer.lastKnownIp != newIp) {
            save(context, peer.copy(lastKnownIp = newIp))
        }
    }

    fun remove(context: Context, nodeId: String) {
        val current = getAll(context).toMutableList()
        current.removeAll { it.nodeId.equals(nodeId, ignoreCase = true) }
        persist(context, current)
    }

    private fun persist(context: Context, list: List<TrustedPeer>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PEERS, array.toString())
            .apply()
    }
}
