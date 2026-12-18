package com.teilen.app.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.teilen.app.core.AppContextHolder
import com.teilen.app.data.model.LanPeer
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.network.NetworkBoundClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Request
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.LinkedList
import java.util.Queue
import java.util.concurrent.ConcurrentHashMap

/**
 * Native Android mDNS ZeroConf Discovery Engine using NsdManager + MulticastLock.
 * Discovers nearby Teilen Desktop peers broadcasting _teilen._tcp.local., probes reachability,
 * and maintains a live list of reachable peers on the local Wi-Fi / LAN.
 */
object LanPeerManager {

    private const val TAG = "LanPeerManager"
    private const val SERVICE_TYPE = "_teilen._tcp."

    private val mainHandler = Handler(Looper.getMainLooper())
    private val peerMap = ConcurrentHashMap<String, LanPeer>()
    private val _peersFlow = MutableStateFlow<List<LanPeer>>(emptyList())
    val peersFlow: StateFlow<List<LanPeer>> = _peersFlow.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var isDiscovering = false

    // Resolution queue to avoid NsdManager.FAILURE_ALREADY_ACTIVE
    private val resolveQueue: Queue<NsdServiceInfo> = LinkedList()
    private var isResolving = false

    var onPairedPeerDiscovered: ((LanPeer) -> Unit)? = null
    var onPeersUpdated: ((List<LanPeer>) -> Unit)? = null

    @Synchronized
    fun startDiscovery(context: Context) {
        if (isDiscovering) return

        NetworkBoundClient.init(context)

        // Acquire MulticastLock safely
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (multicastLock == null && wm != null) {
                multicastLock = wm.createMulticastLock("teilen_mdns_lock").apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.acquire()
            Log.i(TAG, "MulticastLock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire MulticastLock: ${e.message}")
        }

        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = nsd

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscovering = true
                Log.i(TAG, "mDNS Service discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.i(TAG, "mDNS Service found: ${service.serviceName} (${service.serviceType})")
                enqueueResolve(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.i(TAG, "mDNS Service lost: ${service.serviceName}")
                peerMap.values.removeIf { it.deviceName == service.serviceName }
                publishPeers()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
                Log.i(TAG, "mDNS Service discovery stopped: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "mDNS Start discovery failed: $errorCode")
                isDiscovering = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "mDNS Stop discovery failed: $errorCode")
                isDiscovering = false
            }
        }

        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed initiating nsd discoverServices", e)
        }
    }

    @Synchronized
    fun stopDiscovery() {
        if (!isDiscovering) return
        try {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping discovery", e)
        }
        discoveryListener = null
        isDiscovering = false

        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
            Log.i(TAG, "MulticastLock released")
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MulticastLock", e)
        }
    }

    @Synchronized
    private fun enqueueResolve(service: NsdServiceInfo) {
        resolveQueue.offer(service)
        processNextResolve()
    }

    @Synchronized
    private fun processNextResolve() {
        if (isResolving) return
        val next = resolveQueue.poll() ?: return
        isResolving = true

        try {
            nsdManager?.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: code $errorCode")
                    isResolving = false
                    mainHandler.post { processNextResolve() }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress
                    val port = serviceInfo.port
                    Log.i(TAG, "Resolved mDNS service: ${serviceInfo.serviceName} at $host:$port")

                    if (!host.isNullOrBlank() && port > 0) {
                        Thread {
                            probeAndRegisterPeer(serviceInfo, host, port)
                        }.start()
                    }

                    isResolving = false
                    mainHandler.post { processNextResolve() }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Exception calling resolveService", e)
            isResolving = false
            mainHandler.post { processNextResolve() }
        }
    }

    private fun probeAndRegisterPeer(serviceInfo: NsdServiceInfo, host: String, port: Int) {
        var parsedNodeId: String? = null
        var parsedName: String? = null
        var parsedPlatform: String? = null
        var parsedFp: String? = null
        var parsedUserCode: String? = null

        // Try reading TXT attributes from NsdServiceInfo
        try {
            val attributes = serviceInfo.attributes
            if (attributes != null) {
                attributes["nodeId"]?.let { parsedNodeId = String(it, StandardCharsets.UTF_8) }
                attributes["name"]?.let { parsedName = String(it, StandardCharsets.UTF_8) }
                attributes["platform"]?.let { parsedPlatform = String(it, StandardCharsets.UTF_8) }
                attributes["fp"]?.let { parsedFp = String(it, StandardCharsets.UTF_8) }
                attributes["userCode"]?.let { parsedUserCode = String(it, StandardCharsets.UTF_8) }
            }
        } catch (ignored: Exception) {
        }

        // Fast probe HTTP GET http://host:port/api/lan/info (1.5 second timeout)
        try {
            val url = "http://$host:$port/api/lan/info"
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()

            // Using LAN-bound client with fast timeout
            val clientBuilder = okhttp3.OkHttpClient.Builder()
                .connectTimeout(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
            val wifi = NetworkBoundClient.getWifiNetwork()
            if (wifi != null) {
                clientBuilder.socketFactory(wifi.socketFactory)
            }
            val client = clientBuilder.build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful && response.body != null) {
                    val json = JSONObject(response.body!!.string())
                    val nid = json.optString("nodeId").takeIf { it.isNotBlank() } ?: parsedNodeId ?: host
                    val name = json.optString("deviceName").takeIf { it.isNotBlank() } ?: parsedName ?: serviceInfo.serviceName
                    val plat = json.optString("platform").takeIf { it.isNotBlank() } ?: parsedPlatform ?: "LINUX"
                    val fp = json.optString("fingerprint").takeIf { it.isNotBlank() } ?: parsedFp ?: ""
                    val uCode = json.optString("userCode").takeIf { it.isNotBlank() } ?: parsedUserCode

                    val isPaired = AppContextHolder.get()?.let { TrustedLanPeers.isTrusted(it, nid) } ?: false

                    val peer = LanPeer(
                        nodeId = nid,
                        deviceName = name,
                        platform = plat,
                        hostAddress = host,
                        port = port,
                        fingerprint = fp,
                        isPaired = isPaired,
                        lastSeen = System.currentTimeMillis(),
                        userCode = uCode
                    )

                    peerMap[nid] = peer
                    publishPeers()

                    // If previously paired, notify listener for auto-handshake
                    if (isPaired) {
                        AppContextHolder.get()?.let { ctx ->
                            TrustedLanPeers.updateIp(ctx, nid, host)
                        }
                        mainHandler.post {
                            onPairedPeerDiscovered?.invoke(peer)
                        }
                    }
                    Log.i(TAG, "Peer registered: ${peer.deviceName} (${peer.hostAddress}:$port, paired=$isPaired)")
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Probe check failed for $host:$port: ${e.message}")
        }
    }

    private fun publishPeers() {
        val cutoff = System.currentTimeMillis() - 60_000
        peerMap.values.removeIf { it.lastSeen < cutoff }
        val list = peerMap.values.toList()
        _peersFlow.value = list
        mainHandler.post {
            onPeersUpdated?.invoke(list)
        }
    }

    fun getActivePairedPeer(context: Context): LanPeer? {
        val trustedList = TrustedLanPeers.getAll(context)
        if (trustedList.isEmpty()) return null

        val cutoff = System.currentTimeMillis() - 60_000
        peerMap.values.removeIf { it.lastSeen < cutoff }

        // Only return peers that are live and currently discovered in peerMap!
        return peerMap.values.firstOrNull { peer ->
            trustedList.any { it.nodeId.equals(peer.nodeId, ignoreCase = true) }
        }
    }

    fun markPeerUnreachable(hostOrNodeId: String) {
        val cleanHost = hostOrNodeId.removePrefix("http://").removePrefix("https://").substringBefore(':').substringBefore('/')
        val removed = peerMap.values.removeIf {
            it.nodeId.equals(hostOrNodeId, ignoreCase = true) ||
            it.hostAddress.equals(cleanHost, ignoreCase = true) ||
            cleanHost.contains(it.hostAddress)
        }
        if (removed) {
            Log.i(TAG, "Marked peer unreachable: $hostOrNodeId")
            publishPeers()
        }
    }

    fun markPeerPaired(nodeId: String) {
        val existing = peerMap[nodeId] ?: return
        peerMap[nodeId] = existing.copy(isPaired = true)
        publishPeers()
    }
}
