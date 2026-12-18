package com.teilen.app.core

import android.content.Context
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.network.NetworkBoundClient

/**
 * Where the backend lives. The app ships with a URL and uses it unless the user deliberately
 * sets another one: a saved address only counts when it is a real choice, never when it is a
 * leftover from a previous install — otherwise a stale IP would silently win over the server the
 * app was built with, and pairing and sending would aim at a dead address.
 *
 * Kept in SharedPreferences because the address can change: a LAN IP from a real phone, or
 * 10.0.2.2 from the emulator. Anything the user types into the backend card and saves counts.
 */
object Server {

    /** the server the app was built against; what the backend card shows by default */
    const val DEFAULT_URL = "https://teileneg.duckdns.org/"

    private const val PREFS = "teilen"
    private const val KEY_URL = "server_url"
    private const val KEY_EXPLICIT = "server_url_explicit"

    fun isPrivateLan(urlOrHost: String): Boolean {
        val clean = urlOrHost.removePrefix("http://").removePrefix("https://").substringBefore(':').substringBefore('/')
        return clean.startsWith("192.168.") ||
               clean.startsWith("10.") ||
               clean.startsWith("127.") ||
               clean == "localhost" ||
               (clean.startsWith("172.") && clean.split('.').getOrNull(1)?.toIntOrNull() in 16..31)
    }

    /**
     * Resolves the configured cloud relay URL, guaranteed to be HTTPS if public.
     */
    fun getCloudUrl(context: Context? = null): String {
        if (context == null) return normalize(DEFAULT_URL)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_URL, null)?.takeIf { it.isNotBlank() }
        if (stored != null) {
            val norm = normalize(stored)
            if (!isPrivateLan(norm)) {
                return norm
            }
        }
        return normalize(DEFAULT_URL)
    }

    /**
     * The built-in URL, unless the user saved their own. A stored value only wins when the last
     * [set] deliberately chose it — i.e. it differs from the current default — so an old address
     * from a previous build is ignored and the app always starts on the URL it was built with.
     *
     * Dynamic LAN priority: If the device is on Wi-Fi/LAN and has an active paired LAN peer,
     * route directly to the peer (http://host:port) to ensure zero-cloud, 100% offline local transfers.
     */
    fun get(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_URL, null)?.takeIf { it.isNotBlank() }
        if (stored != null && prefs.getBoolean(KEY_EXPLICIT, false)) {
            val norm = normalize(stored)
            if (!isPrivateLan(norm) || NetworkBoundClient.getWifiNetwork() != null) {
                return norm
            }
        }

        // Dynamically prioritize active paired LAN peer ONLY when on Wi-Fi and actively reachable
        try {
            val wifi = NetworkBoundClient.getWifiNetwork()
            if (wifi != null) {
                val lanPeer = LanPeerManager.getActivePairedPeer(context)
                if (lanPeer != null && lanPeer.hostAddress.isNotBlank() && lanPeer.port > 0) {
                    return "http://${lanPeer.hostAddress}:${lanPeer.port}"
                }
            }
        } catch (_: Exception) {
        }

        return getCloudUrl(context)
    }

    /**
     * Saves a URL and marks whether it is the user's own choice. Saving the default itself, or a
     * leftover from an older install, does not count as a choice — the built-in URL stays in force.
     */
    fun set(context: Context, url: String) {
        val normalized = normalize(url)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, normalized)
            .putBoolean(KEY_EXPLICIT, normalized.isNotEmpty() && normalized != normalize(DEFAULT_URL))
            .apply()
    }

    fun normalize(url: String): String {
        var trimmed = url.trim().trimEnd('/')
        if (trimmed.isBlank()) {
            return normalize(DEFAULT_URL)
        }
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed = if (isPrivateLan(trimmed)) {
                "http://$trimmed"
            } else {
                "https://$trimmed"
            }
        }
        if (trimmed.startsWith("http://", ignoreCase = true)) {
            val withoutScheme = trimmed.substring(7)
            if (!isPrivateLan(withoutScheme)) {
                trimmed = "https://$withoutScheme"
            }
        }
        return trimmed.trimEnd('/')
    }

    /** extracts the clean host/domain name for user-facing pills and banners */
    fun hostOrDomain(context: Context): String {
        val url = get(context)
        return try {
            val uri = java.net.URI(url)
            uri.host ?: url.removePrefix("https://").removePrefix("http://").trimEnd('/')
        } catch (e: Exception) {
            url.removePrefix("https://").removePrefix("http://").trimEnd('/')
        }
    }

    /** label for the time-to-live picker: seconds -> "30 min" */
    fun label(seconds: Long): String = when {
        seconds % 3600 == 0L -> "${seconds / 3600} h"
        seconds % 60 == 0L -> "${seconds / 60} min"
        else -> "$seconds s"
    }
}