package com.teilen.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.teilen.app.R
import com.teilen.app.ble.BlePairingManager
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.crypto.PairingCrypto
import com.teilen.app.crypto.SecureKeyManager
import com.teilen.app.data.model.EphemeralVaultItem
import com.teilen.app.data.model.LanPeer
import com.teilen.app.data.model.TrustedPeer
import com.teilen.app.data.storage.LocalEphemeralReaper
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.network.NetworkBoundClient
import com.teilen.app.network.TeilenApi
import com.teilen.app.ui.main.MainActivity
import com.teilen.app.ui.util.TeilenNotifications
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Service 1 (Android): PairingSessionService
 * Runs as a Foreground Service (foregroundServiceType="connectedDevice") that owns:
 * - BLE discovery & GATT pairing handshakes while the Pair modal is open
 * - Same-Wi-Fi BSSID comparison vs Local-Only Hotspot creation (host) / WifiNetworkSpecifier (client)
 * - Persistent offline link lifecycle with notification ("Offline LAN active with <deviceName>") + Disconnect action
 * - Teardown listeners (LocalOnlyHotspotCallback.onStopped & NetworkCallback.onLost)
 * - Optional configurable idle safety timeout before closing a Local-Only Hotspot
 */
@SuppressLint("MissingPermission")
class PairingSessionService : Service() {

    private var connectivityManager: ConnectivityManager? = null
    private var wifiManager: WifiManager? = null

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        TeilenNotifications.ensurePairingChannel(this)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_LINK_NOTIFICATION -> {
                val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: sessionState.peerDeviceName ?: "Device"
                promoteForeground(peerName)
                scheduleIdleCheck()
            }

            ACTION_JOIN_HOTSPOT -> {
                val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: ""
                val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "Nearby Device"
                val ssid = intent.getStringExtra(EXTRA_SSID)
                val passphrase = intent.getStringExtra(EXTRA_PASSPHRASE)
                val hostIp = intent.getStringExtra(EXTRA_LAN_IP) ?: "10.42.0.1"
                val port = intent.getIntExtra(EXTRA_LAN_PORT, 45890)
                val token = intent.getStringExtra(EXTRA_TOKEN)
                val fp = intent.getStringExtra(EXTRA_FINGERPRINT)

                promoteForeground(peerName)
                if (!ssid.isNullOrBlank()) {
                    joinPeerHotspotInternal(peerId, peerName, ssid, passphrase, hostIp, port, token, fp)
                }
            }

            ACTION_DISCONNECT_OFFLINE_LINK -> {
                disconnectOfflineLinkInternal()
            }

            ACTION_KEEP_ALIVE -> {
                idleWarningPosted = false
                recordOfflineTraffic()
                getSystemService(NotificationManager::class.java)?.cancel(TeilenNotifications.PAIRING_IDLE_WARNING_ID)
                val peerName = sessionState.peerDeviceName ?: "Device"
                promoteForeground(peerName)
            }
        }
        return START_STICKY
    }

    private fun promoteForeground(peerName: String) {
        val notification = buildActiveLinkNotification(peerName)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    TeilenNotifications.PAIRING_SESSION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(TeilenNotifications.PAIRING_SESSION_ID, notification)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "ConnectedDevice FGS permission missing, falling back: ${e.message}")
            runCatching { startForeground(TeilenNotifications.PAIRING_SESSION_ID, notification) }
        }
    }

    private fun buildActiveLinkNotification(peerName: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PairingSessionService::class.java).setAction(ACTION_DISCONNECT_OFFLINE_LINK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val detail = if (sessionState.mode == LinkMode.HOTSPOT && !sessionState.ssid.isNullOrBlank()) {
            "Hotspot ${sessionState.ssid} · ${sessionState.lanIp}:${sessionState.lanPort}"
        } else {
            "Local Wi-Fi · ${sessionState.lanIp}:${sessionState.lanPort}"
        }
        return TeilenNotifications.pairingBuilder(this)
            .setContentTitle("Offline LAN active with $peerName")
            .setContentText(detail)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_notification, "Disconnect", disconnectIntent)
            .build()
    }

    // --------------------------------------------------------- Client: WifiNetworkSpecifier (No NET_CAPABILITY_INTERNET)

    private fun joinPeerHotspotInternal(
        peerId: String,
        peerName: String,
        ssid: String,
        passphrase: String?,
        hostIp: String,
        port: Int,
        token: String?,
        fp: String?
    ) {
        val cm = connectivityManager ?: return
        unregisterClientNetworkCallback()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "WifiNetworkSpecifier requires Android 10 (API 29)+")
            return
        }

        val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!passphrase.isNullOrBlank()) {
            specBuilder.setWpa2Passphrase(passphrase)
        }

        // CRITICAL RULE: explicitly remove NET_CAPABILITY_INTERNET so Android keeps cellular data alive
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specBuilder.build())
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "WifiNetworkSpecifier connected to $ssid (network=$network)")
                // NEVER call bindProcessToNetwork(network)! Store per-endpoint + SocketFactory only.
                NetworkBoundClient.setDedicatedLocalNetwork(network)
                clientBoundNetwork = network
                updateState(
                    sessionState.copy(
                        active = true,
                        mode = LinkMode.HOTSPOT,
                        peerDeviceId = peerId,
                        peerDeviceName = peerName,
                        ssid = ssid,
                        lanIp = hostIp,
                        lanPort = port,
                        boundNetwork = network,
                        startedAtMs = System.currentTimeMillis()
                    )
                )
                recordOfflineTraffic()
                scheduleIdleCheck()
                promoteForeground(peerName)

                TransportRouterService.registerOfflineEndpoint(
                    context = applicationContext,
                    deviceId = peerId,
                    deviceName = peerName,
                    host = hostIp,
                    port = port,
                    boundNetwork = network,
                    lanToken = token,
                    clientFingerprint = fp,
                    isHotspotLink = true
                )
            }

            override fun onLost(network: Network) {
                Log.w(TAG, "WifiNetworkSpecifier network lost ($ssid)")
                if (clientBoundNetwork == network) {
                    NetworkBoundClient.setDedicatedLocalNetwork(null)
                    clientBoundNetwork = null
                }
                TransportRouterService.onOfflineEndpointLost(applicationContext, peerId)
                updateState(OfflineLinkState())
                stopForeground(STOP_FOREGROUND_REMOVE)
            }

            override fun onUnavailable() {
                Log.w(TAG, "WifiNetworkSpecifier connection unavailable for $ssid")
                pendingHotspotConnectResult?.invoke(false, "Could not join hotspot $ssid")
                pendingHotspotConnectResult = null
            }
        }

        clientNetworkCallback = callback
        try {
            cm.requestNetwork(request, callback)
        } catch (e: Exception) {
            Log.e(TAG, "requestNetwork failed for $ssid", e)
        }
    }

    // --------------------------------------------------------- Host: LocalOnlyHotspot + Embedded Receiver

    private fun startEmbeddedHttpReceiverIfNeeded(port: Int = DEFAULT_LAN_PORT) {
        if (embeddedServerSocket != null && !embeddedServerSocket!!.isClosed) return
        Thread {
            try {
                val ss = ServerSocket(port)
                embeddedServerSocket = ss
                Log.i(TAG, "Embedded offline HTTP receiver listening on port $port")
                while (!ss.isClosed) {
                    val client = ss.accept()
                    Thread { handleEmbeddedHttpClient(client) }.apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Embedded HTTP receiver stopped/skipped on port $port: ${e.message}")
            }
        }.apply { name = "teilen-embedded-lan-http"; isDaemon = true }.start()
    }

    private fun handleEmbeddedHttpClient(socket: Socket) {
        socket.use { s ->
            try {
                val input = BufferedInputStream(s.getInputStream())
                val headerBytes = ByteArrayOutputStream()
                var prev = -1
                var crlfCount = 0
                var b: Int
                while (input.read().also { b = it } != -1) {
                    headerBytes.write(b)
                    if (prev == '\r'.code && b == '\n'.code) {
                        crlfCount++
                        if (headerBytes.toString(StandardCharsets.UTF_8.name()).endsWith("\r\n\r\n")) {
                            break
                        }
                    }
                    prev = b
                }
                val rawHeader = headerBytes.toString(StandardCharsets.UTF_8.name())
                val lines = rawHeader.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty().split(" ")
                val method = requestLine.getOrNull(0) ?: "GET"
                val path = requestLine.getOrNull(1) ?: "/"

                val headers = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }
                val contentLen = headers["content-length"]?.toLongOrNull() ?: 0L

                val out = s.getOutputStream()
                if (method == "GET" && path.startsWith("/api/local/status")) {
                    val body = """{"status":"ok","mode":"android-hotspot"}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    out.write(resp.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    return
                }

                if (method == "POST" && path.startsWith("/api/items")) {
                    val buf = ByteArray(contentLen.coerceAtMost(2 * 1024 * 1024).toInt())
                    var read = 0
                    while (read < buf.size) {
                        val r = input.read(buf, read, buf.size - read)
                        if (r <= 0) break
                        read += r
                    }
                    val json = JSONObject(String(buf, 0, read, StandardCharsets.UTF_8))
                    val content = json.optString("content")
                    val type = json.optString("type", "TEXT")
                    val ttl = json.optLong("ttlSeconds", 3600L)
                    val msgId = json.optString("messageId").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

                    if (!TransportRouterService.hasSeenMessageId(msgId)) {
                        TransportRouterService.markMessageIdSeen(msgId)
                        val vaultDir = File(filesDir, "ephemeral_vault").apply { mkdirs() }
                        val itemFile = File(vaultDir, "${msgId}.txt")
                        itemFile.writeText(content)
                        val now = System.currentTimeMillis()
                        LocalEphemeralReaper.saveItem(
                            this,
                            EphemeralVaultItem(
                                id = msgId,
                                type = type,
                                fileName = content,
                                localFilePath = itemFile.absolutePath,
                                sizeBytes = content.toByteArray().size.toLong(),
                                createdAt = now,
                                expiresAt = now + ttl * 1000L
                            ),
                            ttlSeconds = ttl
                        )
                        recordOfflineTraffic()
                        sendBroadcast(Intent(TransferService.ACTION_ITEM_SHARED_HEADLESS).apply {
                            setPackage(packageName)
                            putExtra("ok", true)
                        })
                    }

                    val okBody = """{"id":"$msgId","messageId":"$msgId","status":"ok"}"""
                    val resp = "HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nContent-Length: ${okBody.length}\r\nConnection: close\r\n\r\n$okBody"
                    out.write(resp.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    return
                }

                if (method == "POST" && path.startsWith("/api/local/files/stream")) {
                    val rawName = headers["x-file-name"] ?: "shared-file"
                    val fileName = java.net.URLDecoder.decode(rawName, "UTF-8")
                    val msgId = headers["x-message-id"] ?: UUID.randomUUID().toString()
                    val ttl = headers["x-ttl-seconds"]?.toLongOrNull() ?: 3600L

                    val vaultDir = File(filesDir, "ephemeral_vault").apply { mkdirs() }
                    val target = File(vaultDir, "${msgId}_$fileName")
                    var copied = 0L
                    FileOutputStream(target).use { fos ->
                        val buffer = ByteArray(64 * 1024)
                        while (copied < contentLen) {
                            val toRead = minOf(buffer.size.toLong(), contentLen - copied).toInt()
                            val r = input.read(buffer, 0, toRead)
                            if (r <= 0) break
                            fos.write(buffer, 0, r)
                            copied += r
                        }
                    }

                    if (!TransportRouterService.hasSeenMessageId(msgId)) {
                        TransportRouterService.markMessageIdSeen(msgId)
                        val now = System.currentTimeMillis()
                        LocalEphemeralReaper.saveItem(
                            this,
                            EphemeralVaultItem(
                                id = msgId,
                                type = "FILE",
                                fileName = fileName,
                                localFilePath = target.absolutePath,
                                sizeBytes = copied,
                                createdAt = now,
                                expiresAt = now + ttl * 1000L
                            ),
                            ttlSeconds = ttl
                        )
                        recordOfflineTraffic()
                        sendBroadcast(Intent(TransferService.ACTION_ITEM_SHARED_HEADLESS).apply {
                            setPackage(packageName)
                            putExtra("ok", true)
                        })
                    }

                    val okBody = """{"id":"$msgId","messageId":"$msgId","sizeBytes":$copied}"""
                    val resp = "HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nContent-Length: ${okBody.length}\r\nConnection: close\r\n\r\n$okBody"
                    out.write(resp.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    return
                }

                val notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(notFound.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            } catch (e: Exception) {
                Log.d(TAG, "Embedded HTTP client error: ${e.message}")
            }
        }
    }

    private fun stopEmbeddedHttpReceiver() {
        runCatching { embeddedServerSocket?.close() }
        embeddedServerSocket = null
    }

    // --------------------------------------------------------- Idle Safety & Teardown

    private fun scheduleIdleCheck() {
        idleHandler.removeCallbacks(idleCheckRunnable)
        idleHandler.postDelayed(idleCheckRunnable, 60_000L)
    }

    private val idleCheckRunnable = object : Runnable {
        override fun run() {
            if (!sessionState.active || sessionState.mode != LinkMode.HOTSPOT) return
            val timeoutMins = getIdleTimeoutMinutes(this@PairingSessionService)
            if (timeoutMins > 0) {
                val lastActivity = maxOf(sessionState.startedAtMs, lastOfflineTrafficMs)
                val idleMs = System.currentTimeMillis() - lastActivity
                val thresholdMs = timeoutMins * 60_000L
                if (idleMs >= thresholdMs + 120_000L) {
                    Log.i(TAG, "Local hotspot idle threshold + grace expired ($timeoutMins min); tearing down.")
                    disconnectOfflineLinkInternal()
                    return
                } else if (idleMs >= thresholdMs && !idleWarningPosted) {
                    idleWarningPosted = true
                    postIdleTimeoutWarningNotification(timeoutMins)
                }
            }
            idleHandler.postDelayed(this, 60_000L)
        }
    }

    private fun postIdleTimeoutWarningNotification(minutes: Int) {
        val keepIntent = PendingIntent.getService(
            this, 2,
            Intent(this, PairingSessionService::class.java).setAction(ACTION_KEEP_ALIVE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 3,
            Intent(this, PairingSessionService::class.java).setAction(ACTION_DISCONNECT_OFFLINE_LINK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = TeilenNotifications.pairingBuilder(this)
            .setContentTitle("Offline hotspot idle for $minutes min")
            .setContentText("Closing in 2 min to save battery unless kept active.")
            .addAction(R.drawable.ic_notification, "Keep Active", keepIntent)
            .addAction(R.drawable.ic_notification, "Disconnect", stopIntent)
            .build()
        getSystemService(NotificationManager::class.java)
            ?.notify(TeilenNotifications.PAIRING_IDLE_WARNING_ID, n)
    }

    private fun unregisterClientNetworkCallback() {
        clientNetworkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        clientNetworkCallback = null
        clientBoundNetwork = null
        NetworkBoundClient.setDedicatedLocalNetwork(null)
    }

    private fun disconnectOfflineLinkInternal() {
        idleHandler.removeCallbacks(idleCheckRunnable)
        idleWarningPosted = false
        getSystemService(NotificationManager::class.java)?.cancel(TeilenNotifications.PAIRING_IDLE_WARNING_ID)

        val peerId = sessionState.peerDeviceId
        hotspotReservation?.close()
        hotspotReservation = null
        unregisterClientNetworkCallback()
        stopEmbeddedHttpReceiver()

        updateState(OfflineLinkState())
        TransportRouterService.onOfflineEndpointLost(applicationContext, peerId)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        idleHandler.removeCallbacks(idleCheckRunnable)
        hotspotReservation?.close()
        hotspotReservation = null
        unregisterClientNetworkCallback()
        stopEmbeddedHttpReceiver()
        serviceInstance = null
    }

    // --------------------------------------------------------- Static Facade

    enum class LinkMode { NONE, SAME_LAN, HOTSPOT }

    data class OfflineLinkState(
        val active: Boolean = false,
        val mode: LinkMode = LinkMode.NONE,
        val peerDeviceId: String? = null,
        val peerDeviceName: String? = null,
        val ssid: String? = null,
        val lanIp: String? = null,
        val lanPort: Int = DEFAULT_LAN_PORT,
        val boundNetwork: Network? = null,
        val startedAtMs: Long = 0L
    )

    companion object {
        private const val TAG = "PairingSessionService"
        private const val DEFAULT_LAN_PORT = 45890
        private const val PREFS = "teilen_pairing_session"
        private const val KEY_IDLE_TIMEOUT_MIN = "idle_timeout_minutes"

        const val ACTION_START_LINK_NOTIFICATION = "com.teilen.app.action.START_OFFLINE_LINK"
        const val ACTION_JOIN_HOTSPOT = "com.teilen.app.action.JOIN_HOTSPOT"
        const val ACTION_DISCONNECT_OFFLINE_LINK = "com.teilen.app.action.DISCONNECT_OFFLINE_LINK"
        const val ACTION_KEEP_ALIVE = "com.teilen.app.action.KEEP_HOTSPOT_ALIVE"

        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_SSID = "ssid"
        const val EXTRA_PASSPHRASE = "passphrase"
        const val EXTRA_LAN_IP = "lan_ip"
        const val EXTRA_LAN_PORT = "lan_port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_FINGERPRINT = "fingerprint"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val idleHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var serviceInstance: PairingSessionService? = null
        @Volatile
        private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
        @Volatile
        private var clientNetworkCallback: ConnectivityManager.NetworkCallback? = null
        @Volatile
        private var clientBoundNetwork: Network? = null
        @Volatile
        private var embeddedServerSocket: ServerSocket? = null
        @Volatile
        private var lastOfflineTrafficMs: Long = System.currentTimeMillis()
        @Volatile
        private var idleWarningPosted: Boolean = false
        @Volatile
        private var pendingHotspotConnectResult: ((Boolean, String?) -> Unit)? = null

        private val _stateFlow = MutableStateFlow(OfflineLinkState())
        val stateFlow: StateFlow<OfflineLinkState> = _stateFlow.asStateFlow()

        @Volatile
        private var sessionState = OfflineLinkState()

        private fun updateState(newState: OfflineLinkState) {
            sessionState = newState
            _stateFlow.value = newState
        }

        fun getState(): OfflineLinkState = sessionState

        fun recordOfflineTraffic() {
            lastOfflineTrafficMs = System.currentTimeMillis()
            idleWarningPosted = false
        }

        fun getIdleTimeoutMinutes(context: Context): Int =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_IDLE_TIMEOUT_MIN, 60)

        fun setIdleTimeoutMinutes(context: Context, minutes: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_IDLE_TIMEOUT_MIN, minutes.coerceAtLeast(0))
                .apply()
        }

        fun hasRequiredPermissions(context: Context): Boolean {
            if (!BlePairingManager.hasPermissions(context)) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                        PackageManager.PERMISSION_GRANTED
            }
            return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        }

        fun getRequiredPermissions(): Array<String> {
            val perms = BlePairingManager.getRequiredPermissions().toMutableList()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return perms.toTypedArray()
        }

        /**
         * Pair Modal Open Trigger:
         * Starts BLE Advertising + Scanning and mDNS/LAN discovery simultaneously while modal fetches OTP code.
         */
        fun onPairModalOpened(
            context: Context,
            onBlePeersUpdated: (List<BlePairingManager.BleNearbyPeer>) -> Unit,
            onIncomingBleRequest: (BlePairingManager.IncomingBlePairRequest, (Boolean, JSONObject?) -> Unit) -> Unit
        ) {
            TransportRouterService.init(context)
            LanPeerManager.startDiscovery(context)
            BlePairingManager.start(context, onBlePeersUpdated, onIncomingBleRequest)
        }

        /**
         * Pair Modal Close Trigger:
         * Stops BLE advertising & scanning immediately when modal closes, while keeping any
         * established local Wi-Fi / Hotspot / LAN link alive in [PairingSessionService].
         */
        fun onPairModalClosed(context: Context) {
            BlePairingManager.stop(context)
        }

        fun getWifiBssidHash(context: Context): String {
            return try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: return ""
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                val bssid = info?.bssid?.trim()?.uppercase()
                if (bssid.isNullOrBlank() || bssid == "02:00:00:00:00:00" || bssid == "00:00:00:00:00:00") {
                    ""
                } else {
                    sha256Prefix16(bssid)
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun sha256Prefix16(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(16)
        }

        fun isSameWifiOrSubnet(context: Context, peerWifiBssidHash: String?, peerLanIp: String?): Boolean {
            val localHash = getWifiBssidHash(context)
            if (localHash.isNotBlank() && !peerWifiBssidHash.isNullOrBlank()) {
                if (localHash.equals(peerWifiBssidHash.trim(), ignoreCase = true)) {
                    return true
                }
            }
            val localIp = getLocalWifiIpAddress()
            if (!localIp.isNullOrBlank() && !peerLanIp.isNullOrBlank()) {
                val p1 = subnet24(localIp)
                val p2 = subnet24(peerLanIp)
                if (p1 != null && p1 == p2) return true
            }
            return false
        }

        private fun subnet24(ipv4: String): String? {
            val parts = ipv4.trim().split(".")
            return if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else null
        }

        /**
         * Receiver-side negotiation after user taps Accept on incoming BLE pairing dialog:
         * - Same Wi-Fi -> responds SAME_LAN with lanIp + lanPort.
         * - Different networks -> starts Android LocalOnlyHotspot, embeds LAN receiver,
         *   holds reservation inside PairingSessionService, and returns {ssid, passphrase, lanIp, lanPort}.
         */
        fun negotiateAcceptanceResponse(
            context: Context,
            req: BlePairingManager.IncomingBlePairRequest,
            basePayload: JSONObject,
            onReady: (JSONObject) -> Unit
        ) {
            val localIp = getLocalWifiIpAddress()
            val peerId = req.clientFingerprint.ifBlank { "ble-${req.requestId}" }

            if (isSameWifiOrSubnet(context, req.wifiBssidHash, req.lanIp) && !localIp.isNullOrBlank()) {
                basePayload.put("transportMode", "SAME_LAN")
                basePayload.put("lanIp", localIp)
                basePayload.put("lanPort", DEFAULT_LAN_PORT)
                basePayload.put("deviceId", peerId)

                startForegroundLink(context, LinkMode.SAME_LAN, peerId, req.deviceName, null, localIp, DEFAULT_LAN_PORT)
                if (!req.lanIp.isNullOrBlank()) {
                    TransportRouterService.registerOfflineEndpoint(
                        context = context,
                        deviceId = peerId,
                        deviceName = req.deviceName,
                        host = req.lanIp,
                        port = req.lanPort ?: DEFAULT_LAN_PORT,
                        boundNetwork = NetworkBoundClient.getWifiNetwork(),
                        lanToken = basePayload.optString("token").takeIf { it.isNotBlank() },
                        clientFingerprint = req.clientFingerprint,
                        isHotspotLink = false
                    )
                }
                onReady(basePayload)
                return
            }

            // Different networks / no shared Wi-Fi -> Start Local-Only Hotspot
            startLocalOnlyHotspotHost(context, peerId, req.deviceName, req.clientFingerprint, basePayload.optString("token")) { ok, ssid, pass, apIp ->
                if (ok && !ssid.isNullOrBlank()) {
                    basePayload.put("transportMode", "HOTSPOT")
                    basePayload.put("ssid", ssid)
                    if (!pass.isNullOrBlank()) basePayload.put("passphrase", pass)
                    basePayload.put("lanIp", apIp ?: "192.168.43.1")
                    basePayload.put("lanPort", DEFAULT_LAN_PORT)
                    basePayload.put("deviceId", peerId)
                } else {
                    basePayload.put("transportMode", "CLOUD_FALLBACK")
                    if (!localIp.isNullOrBlank()) {
                        basePayload.put("lanIp", localIp)
                        basePayload.put("lanPort", DEFAULT_LAN_PORT)
                    }
                }
                onReady(basePayload)
            }
        }

        private fun startLocalOnlyHotspotHost(
            context: Context,
            peerId: String,
            peerName: String,
            fp: String?,
            token: String?,
            onResult: (ok: Boolean, ssid: String?, passphrase: String?, apIp: String?) -> Unit
        ) {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                onResult(false, null, null, null)
                return
            }

            hotspotReservation?.close()
            hotspotReservation = null

            try {
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        hotspotReservation = reservation
                        val (ssid, pass) = extractHotspotCredentials(reservation)
                        val apIp = findHotspotInterfaceIp() ?: "192.168.43.1"

                        val intent = Intent(context, PairingSessionService::class.java).apply {
                            action = ACTION_START_LINK_NOTIFICATION
                            putExtra(EXTRA_PEER_NAME, peerName)
                        }
                        context.startForegroundService(intent)

                        mainHandler.postDelayed({
                            serviceInstance?.startEmbeddedHttpReceiverIfNeeded(DEFAULT_LAN_PORT)
                        }, 150)

                        updateState(
                            OfflineLinkState(
                                active = true,
                                mode = LinkMode.HOTSPOT,
                                peerDeviceId = peerId,
                                peerDeviceName = peerName,
                                ssid = ssid,
                                lanIp = apIp,
                                lanPort = DEFAULT_LAN_PORT,
                                boundNetwork = null,
                                startedAtMs = System.currentTimeMillis()
                            )
                        )
                        recordOfflineTraffic()
                        Log.i(TAG, "LocalOnlyHotspot started: ssid=$ssid ip=$apIp")
                        onResult(true, ssid, pass, apIp)
                    }

                    override fun onStopped() {
                        Log.w(TAG, "LocalOnlyHotspotCallback.onStopped() fired by OS")
                        hotspotReservation = null
                        TransportRouterService.onOfflineEndpointLost(context.applicationContext, peerId)
                        updateState(OfflineLinkState())
                        runCatching { disconnectOfflineLink(context.applicationContext) }
                    }

                    override fun onFailed(reason: Int) {
                        Log.w(TAG, "LocalOnlyHotspot failed: reason=$reason")
                        onResult(false, null, null, null)
                    }
                }, mainHandler)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start LocalOnlyHotspot: ${e.message}")
                onResult(false, null, null, null)
            }
        }

        private fun extractHotspotCredentials(reservation: WifiManager.LocalOnlyHotspotReservation): Pair<String?, String?> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val softAp = reservation.softApConfiguration
                @Suppress("DEPRECATION")
                val ssid = softAp.ssid ?: reservation.wifiConfiguration?.SSID
                val pass = softAp.passphrase ?: @Suppress("DEPRECATION") reservation.wifiConfiguration?.preSharedKey
                return ssid to pass
            }
            @Suppress("DEPRECATION")
            val cfg: WifiConfiguration? = reservation.wifiConfiguration
            return cfg?.SSID to cfg?.preSharedKey
        }

        /**
         * Handles Initiator-side Smart Transport Upgrade after receiving BLE PAIR_RESPONSE "accepted".
         */
        fun handleAcceptedBlePairing(
            context: Context,
            peer: BlePairingManager.BleNearbyPeer,
            response: JSONObject,
            onStatus: (String) -> Unit,
            onDone: (Boolean, String?) -> Unit
        ) {
            val transportMode = response.optString("transportMode", "")
            val lanIp = response.optString("lanIp").takeIf { it.isNotBlank() }
            val lanPort = response.optInt("lanPort", DEFAULT_LAN_PORT).takeIf { it > 0 } ?: DEFAULT_LAN_PORT
            val ssid = response.optString("ssid").takeIf { it.isNotBlank() }
            val passphrase = response.optString("passphrase").takeIf { it.isNotBlank() }
            val pairingCode = response.optString("pairingCode").takeIf { it.isNotBlank() }
            val token = response.optString("token").takeIf { it.isNotBlank() }
            val userId = response.optString("userId").takeIf { it.isNotBlank() }
            val deviceId = response.optString("deviceId").takeIf { it.isNotBlank() }
                ?: "ble-${peer.address.replace(":", "")}"
            val masterKey = response.optString("masterKey").takeIf { it.isNotBlank() }

            // Case A: Peer hosted a Local-Only Hotspot / AP
            if (transportMode.equals("HOTSPOT", ignoreCase = true) && ssid != null) {
                mainHandler.post { onStatus("Joining offline hotspot $ssid…") }
                saveTrustedPeerAndMasterKey(context, deviceId, peer.deviceName, token, masterKey, userId, lanIp ?: "10.42.0.1", lanPort)

                val intent = Intent(context, PairingSessionService::class.java).apply {
                    action = ACTION_JOIN_HOTSPOT
                    putExtra(EXTRA_PEER_ID, deviceId)
                    putExtra(EXTRA_PEER_NAME, peer.deviceName)
                    putExtra(EXTRA_SSID, ssid)
                    if (passphrase != null) putExtra(EXTRA_PASSPHRASE, passphrase)
                    putExtra(EXTRA_LAN_IP, lanIp ?: "10.42.0.1")
                    putExtra(EXTRA_LAN_PORT, lanPort)
                    if (token != null) putExtra(EXTRA_TOKEN, token)
                    putExtra(EXTRA_FINGERPRINT, Session.clientFingerprint(context))
                }
                context.startForegroundService(intent)

                // Wait briefly for hotspot network callback OR complete pairing + allow cellular cloud concurrently
                Thread {
                    var connected = false
                    for (attempt in 0 until 25) {
                        if (clientBoundNetwork != null) {
                            connected = true
                            break
                        }
                        Thread.sleep(300)
                    }
                    if (connected) {
                        mainHandler.post {
                            onDone(true, "Offline Hotspot active with ${peer.deviceName} ($ssid)")
                        }
                    } else if (!pairingCode.isNullOrBlank()) {
                        // Cloud fallback if user cancelled system Wi-Fi prompt
                        performCloudPairingFallback(context, peer, deviceId, pairingCode, token, userId, masterKey, onDone)
                    } else {
                        mainHandler.post {
                            onDone(true, "Paired with ${peer.deviceName}")
                        }
                    }
                }.apply { name = "teilen-hotspot-join" }.start()
                return
            }

            // Case B: Direct Same-Wi-Fi LAN ping (1.5s timeout)
            val wifi = NetworkBoundClient.getWifiNetwork()
            if (lanIp != null && wifi != null) {
                Thread {
                    val reachable = TeilenApi.pingLanEndpoint(context, lanIp, lanPort, wifi, timeoutMs = 1500)
                    if (reachable) {
                        saveTrustedPeerAndMasterKey(context, deviceId, peer.deviceName, token, masterKey, userId, lanIp, lanPort)
                        startForegroundLink(context, LinkMode.SAME_LAN, deviceId, peer.deviceName, null, lanIp, lanPort)
                        TransportRouterService.registerOfflineEndpoint(
                            context = context,
                            deviceId = deviceId,
                            deviceName = peer.deviceName,
                            host = lanIp,
                            port = lanPort,
                            boundNetwork = wifi,
                            lanToken = token,
                            clientFingerprint = Session.clientFingerprint(context),
                            isHotspotLink = false
                        )
                        // Also complete online pairing if pairingCode returned and we have internet
                        if (!pairingCode.isNullOrBlank() && Session.token(context) != null) {
                            val mk = SecureKeyManager.getMasterKey(context)?.let { PairingCrypto.b64(it) }
                            val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
                            TeilenApi.pairWithCode(
                                Server.getCloudUrl(context),
                                token ?: Session.token(context).orEmpty(),
                                pairingCode,
                                mk,
                                devName,
                                Session.clientFingerprint(context)
                            ) { }
                        }
                        mainHandler.post {
                            onDone(true, "Offline LAN active with ${peer.deviceName}")
                        }
                        return@Thread
                    }
                    performCloudPairingFallback(context, peer, deviceId, pairingCode, token, userId, masterKey, onDone)
                }.apply { name = "teilen-lan-upgrade" }.start()
            } else {
                performCloudPairingFallback(context, peer, deviceId, pairingCode, token, userId, masterKey, onDone)
            }
        }

        private fun saveTrustedPeerAndMasterKey(
            context: Context,
            nodeId: String,
            deviceName: String,
            token: String?,
            masterKey: String?,
            userId: String?,
            ip: String,
            port: Int
        ) {
            val trusted = TrustedPeer(
                nodeId = nodeId,
                desktopName = deviceName,
                lanToken = token.orEmpty(),
                masterKey = masterKey,
                userId = userId,
                lastKnownIp = ip,
                port = port
            )
            TrustedLanPeers.save(context, trusted)
            LanPeerManager.markPeerPaired(nodeId)

            if (!masterKey.isNullOrBlank()) {
                runCatching {
                    val incoming = PairingCrypto.unb64(masterKey)
                    val current = SecureKeyManager.getMasterKey(context)
                    if (current != null && !current.contentEquals(incoming)) {
                        SecureKeyManager.addLegacyKey(context, current)
                    }
                    SecureKeyManager.setMasterKey(context, incoming)
                }
            }
        }

        private fun performCloudPairingFallback(
            context: Context,
            peer: BlePairingManager.BleNearbyPeer,
            deviceId: String,
            pairingCode: String?,
            token: String?,
            userId: String?,
            masterKey: String?,
            onDone: (Boolean, String?) -> Unit
        ) {
            val cloudUrl = Server.getCloudUrl(context)
            val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
            val mk = SecureKeyManager.getMasterKey(context)
            val mkB64 = mk?.let { PairingCrypto.b64(it) }
            val fp = Session.clientFingerprint(context)

            if (!pairingCode.isNullOrBlank()) {
                val tokenToUse = token ?: Session.token(context).orEmpty()
                TeilenApi.pairWithCode(cloudUrl, tokenToUse, pairingCode, mkB64, devName, fp) { result ->
                    result.onSuccess { pairResult ->
                        Session.save(context, pairResult.token, Session.phone(context), devName, pairResult.userId)
                        if (!pairResult.masterKey.isNullOrBlank()) {
                            runCatching {
                                val incoming = PairingCrypto.unb64(pairResult.masterKey)
                                val current = SecureKeyManager.getMasterKey(context)
                                if (current != null && !current.contentEquals(incoming)) {
                                    SecureKeyManager.addLegacyKey(context, current)
                                }
                                SecureKeyManager.setMasterKey(context, incoming)
                            }
                        }
                        TransportRouterService.markOnlineStatusConnected(context, deviceId, peer.deviceName)
                        onDone(true, "Paired seamlessly via Teilen Cloud")
                    }.onFailure { err ->
                        if (!token.isNullOrBlank()) {
                            Session.save(context, token, Session.phone(context), devName, userId)
                            onDone(true, "Paired via BLE Credential Exchange")
                        } else {
                            onDone(false, "Cloud pairing failed: ${err.message}")
                        }
                    }
                }
            } else if (!token.isNullOrBlank()) {
                Session.save(context, token, Session.phone(context), devName, userId)
                onDone(true, "Paired via BLE Credential Exchange")
            } else {
                onDone(false, "No reachable LAN or cloud pairing code returned by peer")
            }
        }

        private fun startForegroundLink(
            context: Context,
            mode: LinkMode,
            peerId: String,
            peerName: String,
            ssid: String?,
            lanIp: String,
            lanPort: Int
        ) {
            updateState(
                OfflineLinkState(
                    active = true,
                    mode = mode,
                    peerDeviceId = peerId,
                    peerDeviceName = peerName,
                    ssid = ssid,
                    lanIp = lanIp,
                    lanPort = lanPort,
                    boundNetwork = clientBoundNetwork ?: NetworkBoundClient.getWifiNetwork(),
                    startedAtMs = System.currentTimeMillis()
                )
            )
            recordOfflineTraffic()
            val intent = Intent(context, PairingSessionService::class.java).apply {
                action = ACTION_START_LINK_NOTIFICATION
                putExtra(EXTRA_PEER_NAME, peerName)
            }
            context.startForegroundService(intent)
        }

        fun activateSameLanSession(
            context: Context,
            peerId: String,
            peerName: String,
            lanIp: String,
            lanPort: Int
        ) {
            startForegroundLink(
                context = context,
                mode = LinkMode.SAME_LAN,
                peerId = peerId,
                peerName = peerName,
                ssid = null,
                lanIp = lanIp,
                lanPort = lanPort
            )
        }

        fun disconnectOfflineLink(context: Context) {
            val intent = Intent(context, PairingSessionService::class.java).apply {
                action = ACTION_DISCONNECT_OFFLINE_LINK
            }
            context.startService(intent)
        }

        /**
         * Triggered by TransportRouterService when ONLINE_CLOUD disconnects and no OFFLINE_LAN peer responded.
         * Triggers a short BLE discovery pulse / mDNS refresh to wake an idled local link.
         */
        fun attemptBleWakeUp(context: Context) {
            LanPeerManager.startDiscovery(context)
            if (BlePairingManager.hasPermissions(context) && BlePairingManager.isBluetoothEnabled(context)) {
                BlePairingManager.startQuickDiscoveryPulse(context)
            }
        }

        fun getLocalWifiIpAddress(): String? {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in interfaces) {
                    if (iface.isUp && (iface.name.contains("wlan", ignoreCase = true) || iface.name.contains("eth", ignoreCase = true))) {
                        for (addr in iface.inetAddresses) {
                            if (!addr.isLoopbackAddress && addr is Inet4Address) {
                                return addr.hostAddress
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            return null
        }

        private fun findHotspotInterfaceIp(): String? {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in interfaces) {
                    if (iface.isUp && (iface.name.contains("ap", ignoreCase = true) || iface.name.contains("wlan", ignoreCase = true))) {
                        for (addr in iface.inetAddresses) {
                            if (!addr.isLoopbackAddress && addr is Inet4Address) {
                                val host = addr.hostAddress ?: continue
                                if (host.startsWith("192.168.43.") || host.startsWith("192.168.49.") || host.startsWith("10.42.")) {
                                    return host
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
            return null
        }
    }
}
