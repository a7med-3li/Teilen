package com.teilen.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.data.model.FeedItem
import com.teilen.app.data.model.LanEndpoint
import com.teilen.app.data.model.LanPeer
import com.teilen.app.data.model.PausedLanTransfer
import com.teilen.app.data.model.PeerChannels
import com.teilen.app.data.storage.OfflineOutbox
import com.teilen.app.data.storage.PausedTransferStore
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.network.NetworkBoundClient
import com.teilen.app.network.TeilenApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.FileInputStream
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Service 2 (Android): TransportRouterService
 * Owns the live peer registry ([PeerChannels]), offline-first channel selection,
 * concurrent multi-device fan-out, >30MB pause-and-resume, feed deduplication,
 * and automatic online-disconnection failover.
 */
object TransportRouterService {

    private const val TAG = "TransportRouterService"
    private const val PREFS = "teilen_transport_router"
    private const val KEY_PEERS = "peer_channels_json"
    private const val KEY_ROUTING_MODE = "routing_target_mode"
    private const val KEY_ACTIVE_TARGET_ID = "active_target_device_id"
    private const val MAX_SEEN_IDS = 1000

    enum class RoutingTargetMode {
        ALL_CONNECTED_DEVICES,
        ACTIVE_DEVICE_ONLY
    }

    data class TextRouteOutcome(
        val delivered: Boolean,
        val queuedToOutbox: Boolean,
        val channelSummary: String,
        val messageId: String,
        val error: String? = null
    )

    data class FileRouteOutcome(
        val ok: Boolean,
        val sentCount: Int,
        val totalCount: Int,
        val pausedLargeTransfer: Boolean = false,
        val routeLabel: String = "",
        val errorMessage: String? = null
    )

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val registry = ConcurrentHashMap<String, PeerChannels>()
    private val _peersFlow = MutableStateFlow<List<PeerChannels>>(emptyList())
    val peersFlow: StateFlow<List<PeerChannels>> = _peersFlow.asStateFlow()

    private val _cloudConnectedFlow = MutableStateFlow(true)
    val cloudConnectedFlow: StateFlow<Boolean> = _cloudConnectedFlow.asStateFlow()

    private val fanOutExecutor = Executors.newCachedThreadPool()

    // Bounded FIFO deduplication set keyed by deterministic messageId (UUID v4)
    private val seenMessageIds: MutableSet<String> =
        Collections.synchronizedSet(object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                if (size >= MAX_SEEN_IDS) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return super.add(element)
            }
        })

    @Volatile
    private var initialized = false
    @Volatile
    private var internetAvailable = true
    @Volatile
    private var cloudWebSocketConnected = false
    @Volatile
    private var isResumingPaused = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        NetworkBoundClient.init(context)
        loadPersistedRegistry(context)
        reconcileWithTrustedPeers(context)
        registerCloudConnectivityMonitor(context.applicationContext)
    }

    // --------------------------------------------------------- Settings & Mode

    fun getRoutingTargetMode(context: Context): RoutingTargetMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ROUTING_MODE, RoutingTargetMode.ALL_CONNECTED_DEVICES.name)
        return runCatching { RoutingTargetMode.valueOf(raw!!) }
            .getOrDefault(RoutingTargetMode.ALL_CONNECTED_DEVICES)
    }

    fun setRoutingTargetMode(context: Context, mode: RoutingTargetMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROUTING_MODE, mode.name)
            .apply()
    }

    fun getActiveTargetDeviceId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_TARGET_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun setActiveTargetDeviceId(context: Context, deviceId: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_TARGET_ID, deviceId)
            .apply()
    }

    // --------------------------------------------------------- Registry Updates

    fun getAllPeers(): List<PeerChannels> = registry.values.toList()

    fun getActiveOfflinePeers(): List<PeerChannels> =
        registry.values.filter { it.offlineEndpoint != null }

    fun getPrimaryOfflinePeer(): PeerChannels? =
        registry.values.firstOrNull { it.offlineEndpoint != null }

    fun registerOfflineEndpoint(
        context: Context,
        deviceId: String,
        deviceName: String,
        host: String,
        port: Int,
        boundNetwork: Network?,
        lanToken: String?,
        clientFingerprint: String?,
        isHotspotLink: Boolean = false
    ) {
        init(context)
        val key = resolveRegistryKey(deviceId, clientFingerprint)
        val endpoint = LanEndpoint(
            host = host,
            port = port,
            boundNetwork = boundNetwork,
            lastHeartbeatMs = System.currentTimeMillis(),
            lanToken = lanToken,
            clientFingerprint = clientFingerprint,
            isHotspotLink = isHotspotLink
        )
        val prev = registry[key]
        registry[key] = PeerChannels(
            deviceId = key,
            deviceName = deviceName.ifBlank { prev?.deviceName ?: "Teilen Peer" },
            offlineEndpoint = endpoint,
            onlineConnected = prev?.onlineConnected ?: Session.isPaired(context)
        )
        publishAndPersist(context)
        PairingSessionService.recordOfflineTraffic()
        OfflineOutbox.flushIfPossible(context)
        resumePausedLargeTransfers(context)
    }

    fun onLanPeerDiscovered(context: Context, peer: LanPeer, boundNetwork: Network? = NetworkBoundClient.getWifiNetwork()) {
        init(context)
        val trusted = TrustedLanPeers.get(context, peer.nodeId)
        val token = trusted?.lanToken?.takeIf { it.isNotBlank() } ?: Session.token(context)
        registerOfflineEndpoint(
            context = context,
            deviceId = peer.nodeId,
            deviceName = peer.deviceName,
            host = peer.hostAddress,
            port = peer.port,
            boundNetwork = boundNetwork,
            lanToken = token,
            clientFingerprint = peer.fingerprint.takeIf { it.isNotBlank() },
            isHotspotLink = false
        )
    }

    fun onOfflineEndpointLost(context: Context, deviceIdOrHost: String? = null) {
        if (deviceIdOrHost.isNullOrBlank()) {
            registry.replaceAll { _, existing -> existing.copy(offlineEndpoint = null) }
        } else {
            for ((key, existing) in registry) {
                val ep = existing.offlineEndpoint ?: continue
                if (key == deviceIdOrHost ||
                    ep.host == deviceIdOrHost ||
                    ep.clientFingerprint.equals(deviceIdOrHost, ignoreCase = true)
                ) {
                    registry[key] = existing.copy(offlineEndpoint = null)
                }
            }
        }
        publishAndPersist(context)
    }

    fun onOnlineDevicesRefreshed(context: Context, onlineDevices: List<TeilenApi.DeviceInfo>) {
        init(context)
        val onlineIds = mutableSetOf<String>()
        for (dev in onlineDevices) {
            if (dev.current) continue
            onlineIds.add(dev.id)
            val existing = registry[dev.id]
            registry[dev.id] = PeerChannels(
                deviceId = dev.id,
                deviceName = dev.name,
                offlineEndpoint = existing?.offlineEndpoint,
                onlineConnected = true
            )
        }
        for ((key, existing) in registry) {
            if (key !in onlineIds && !key.startsWith("ble-") && existing.offlineEndpoint == null) {
                registry[key] = existing.copy(onlineConnected = false)
            }
        }
        publishAndPersist(context)
    }

    fun markOnlineStatusConnected(context: Context, deviceId: String, deviceName: String) {
        init(context)
        val existing = registry[deviceId]
        registry[deviceId] = PeerChannels(
            deviceId = deviceId,
            deviceName = deviceName.ifBlank { existing?.deviceName ?: "Teilen Peer" },
            offlineEndpoint = existing?.offlineEndpoint,
            onlineConnected = true
        )
        publishAndPersist(context)
    }

    // --------------------------------------------------------- Online Monitoring & Failover

    fun onCloudWebSocketStateChanged(context: Context, connected: Boolean) {
        cloudWebSocketConnected = connected
        evaluateCloudHealth(context)
    }

    private fun registerCloudConnectivityMonitor(appContext: Context) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            internetAvailable = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            evaluateCloudHealth(appContext)

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    internetAvailable = true
                    evaluateCloudHealth(appContext)
                    OfflineOutbox.flushIfPossible(appContext)
                }

                override fun onLost(network: Network) {
                    val currentActive = cm.activeNetwork
                    val currentCaps = currentActive?.let { cm.getNetworkCapabilities(it) }
                    internetAvailable = currentCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                    if (!internetAvailable) {
                        handleCloudDisconnected(appContext)
                    }
                    evaluateCloudHealth(appContext)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering internet monitor: ${e.message}")
        }
    }

    private fun evaluateCloudHealth(context: Context) {
        val healthy = internetAvailable
        _cloudConnectedFlow.value = healthy
        if (!healthy) {
            handleCloudDisconnected(context)
        } else if (cloudWebSocketConnected) {
            OfflineOutbox.flushIfPossible(context)
        }
    }

    private fun handleCloudDisconnected(context: Context) {
        Log.w(TAG, "ONLINE_CLOUD degraded/disconnected; verifying OFFLINE_LAN failover...")
        for ((key, peer) in registry) {
            if (peer.onlineConnected) {
                registry[key] = peer.copy(onlineConnected = false)
            }
        }
        publishAndPersist(context)

        Thread {
            var anyLanAlive = false
            for ((key, peer) in registry) {
                val ep = peer.offlineEndpoint ?: continue
                if (TeilenApi.pingLanEndpoint(context, ep.host, ep.port, ep.boundNetwork, timeoutMs = 1500)) {
                    registry[key] = peer.copy(offlineEndpoint = ep.copy(lastHeartbeatMs = System.currentTimeMillis()))
                    anyLanAlive = true
                }
            }
            if (!anyLanAlive) {
                PairingSessionService.attemptBleWakeUp(context)
            } else {
                publishAndPersist(context)
                OfflineOutbox.flushIfPossible(context)
            }
        }.apply { name = "teilen-cloud-failover" }.start()
    }

    // --------------------------------------------------------- Deduplication

    fun markMessageIdSeen(messageId: String?) {
        if (!messageId.isNullOrBlank()) {
            seenMessageIds.add(messageId)
        }
    }

    fun hasSeenMessageId(messageId: String?): Boolean {
        return !messageId.isNullOrBlank() && seenMessageIds.contains(messageId)
    }

    fun deduplicateFeedItems(items: List<FeedItem>): List<FeedItem> {
        val seenKeys = LinkedHashSet<String>()
        val result = ArrayList<FeedItem>(items.size)
        for (item in items) {
            val key = item.messageId?.takeIf { it.isNotBlank() } ?: item.id
            if (seenKeys.add(key)) {
                seenMessageIds.add(key)
                result.add(item)
            }
        }
        return result
    }

    // --------------------------------------------------------- Routing: Text & Links

    fun routeTextAsync(
        context: Context,
        text: String,
        ttlSeconds: Long,
        sessionId: String? = Session.activeSessionId(context),
        messageId: String = UUID.randomUUID().toString(),
        onResult: (TextRouteOutcome) -> Unit
    ) {
        init(context)
        val isUrl = text.startsWith("http://", ignoreCase = true) ||
                text.startsWith("https://", ignoreCase = true) ||
                android.util.Patterns.WEB_URL.matcher(text.trim()).matches()
        val itemType = if (isUrl) "LINK" else "TEXT"

        Thread {
            val outcome = deliverTextBlocking(
                context = context,
                text = text,
                itemType = itemType,
                ttlSeconds = ttlSeconds,
                sessionId = sessionId,
                messageId = messageId,
                enqueueIfOffline = true
            )
            mainHandler.post { onResult(outcome) }
        }.apply { name = "teilen-route-text" }.start()
    }

    fun deliverTextBlocking(
        context: Context,
        text: String,
        itemType: String,
        ttlSeconds: Long,
        sessionId: String?,
        messageId: String = UUID.randomUUID().toString(),
        enqueueIfOffline: Boolean = true
    ): TextRouteOutcome {
        init(context)
        reconcileWithTrustedPeers(context)

        val selectedPeers = selectTargetPeers(context)
        val offlineTargets = selectedPeers.filter { it.offlineEndpoint != null }
        val needsOnlineCloud = when {
            selectedPeers.any { it.offlineEndpoint == null && it.onlineConnected } -> true
            offlineTargets.isEmpty() -> true
            else -> false
        }

        var lanDeliveredCount = 0
        var lanFailedCount = 0
        var lastError: String? = null
        val lanFutures = mutableListOf<Future<Pair<Boolean, String>>>()

        for (peer in offlineTargets) {
            val ep = peer.offlineEndpoint ?: continue
            lanFutures.add(fanOutExecutor.submit<Pair<Boolean, String>> {
                val lanToken = ep.lanToken ?: Session.token(context)
                val (ok, msg) = TeilenApi.sendTextLan(
                    context = context,
                    hostAddress = ep.host,
                    port = ep.port,
                    token = lanToken,
                    content = text,
                    ttlSeconds = ttlSeconds,
                    type = itemType,
                    sessionId = sessionId,
                    messageId = messageId,
                    boundNetwork = ep.boundNetwork
                )
                if (ok) {
                    registry[peer.deviceId] = peer.copy(
                        offlineEndpoint = ep.copy(lastHeartbeatMs = System.currentTimeMillis())
                    )
                    PairingSessionService.recordOfflineTraffic()
                } else {
                    if (msg == TeilenApi.UNPAIRED_MESSAGE) {
                        TrustedLanPeers.remove(context, peer.deviceId)
                    }
                    onOfflineEndpointLost(context, peer.deviceId)
                }
                ok to msg
            })
        }

        // Concurrently upload to ONLINE_CLOUD if we have online-only target peers (Fan-Out)
        var cloudFuture: Future<Pair<Boolean, String>>? = null
        if (needsOnlineCloud && !Session.token(context).isNullOrBlank()) {
            cloudFuture = fanOutExecutor.submit<Pair<Boolean, String>> {
                TeilenApi.sendBlockingResult(
                    baseUrl = Server.getCloudUrl(context),
                    token = Session.token(context),
                    content = text,
                    ttlSeconds = ttlSeconds,
                    type = itemType,
                    sessionId = sessionId,
                    messageId = messageId
                )
            }
        }

        for (f in lanFutures) {
            val (ok, msg) = runCatching { f.get(4, TimeUnit.SECONDS) }.getOrElse { false to (it.message ?: "timeout") }
            if (ok) lanDeliveredCount++ else {
                lanFailedCount++
                lastError = msg
            }
        }

        var cloudOk = false
        if (cloudFuture != null) {
            val (ok, msg) = runCatching { cloudFuture.get(8, TimeUnit.SECONDS) }.getOrElse { false to (it.message ?: "timeout") }
            cloudOk = ok
            if (!ok) lastError = msg
        }

        // Offline-first fallback: if dual-paired peer had LAN fail and cloud wasn't already tried, fall back to cloud with same messageId
        if (lanFailedCount > 0 && cloudFuture == null && !Session.token(context).isNullOrBlank()) {
            val (ok, msg) = TeilenApi.sendBlockingResult(
                baseUrl = Server.getCloudUrl(context),
                token = Session.token(context),
                content = text,
                ttlSeconds = ttlSeconds,
                type = itemType,
                sessionId = sessionId,
                messageId = messageId
            )
            cloudOk = ok
            if (!ok) lastError = msg
        }

        val delivered = lanDeliveredCount > 0 || cloudOk
        if (delivered) {
            markMessageIdSeen(messageId)
            val summary = buildString {
                if (lanDeliveredCount > 0 && cloudOk) append("⚡ LAN + Cloud Fan-Out")
                else if (lanDeliveredCount > 0) append("⚡ Direct LAN")
                else append("Encrypted Cloud Relay")
            }
            return TextRouteOutcome(
                delivered = true,
                queuedToOutbox = false,
                channelSummary = summary,
                messageId = messageId
            )
        }

        if (enqueueIfOffline) {
            OfflineOutbox.enqueue(context, text, itemType, ttlSeconds, messageId = messageId, sessionId = sessionId)
            return TextRouteOutcome(
                delivered = false,
                queuedToOutbox = true,
                channelSummary = "Offline Outbox",
                messageId = messageId,
                error = lastError
            )
        }

        return TextRouteOutcome(
            delivered = false,
            queuedToOutbox = false,
            channelSummary = "Unavailable",
            messageId = messageId,
            error = lastError
        )
    }

    // --------------------------------------------------------- Routing: Files

    fun routeUrisAsync(
        context: Context,
        uris: List<Uri>,
        ttlSeconds: Long,
        sessionId: String? = Session.activeSessionId(context),
        isCancelled: () -> Boolean = { false },
        onProgress: (index: Int, count: Int, written: Long, total: Long?, routeLabel: String) -> Unit,
        onDone: (FileRouteOutcome) -> Unit
    ) {
        val names = uris.map { TeilenApi.displayName(context, it) }
        val mimes = uris.map { context.contentResolver.getType(it) ?: "application/octet-stream" }
        val sizes = uris.map { TeilenApi.declaredSize(context, it) }
        val sources = uris.mapIndexed { idx, uri ->
            FileSource(
                name = names[idx],
                mime = mimes[idx],
                declaredSize = sizes[idx],
                uriString = uri.toString(),
                openStream = {
                    context.contentResolver.openInputStream(uri)
                        ?: throw java.io.FileNotFoundException("Cannot open ${names[idx]}")
                }
            )
        }
        routeFileSourcesAsync(context, sources, ttlSeconds, sessionId, isCancelled, onProgress, onDone)
    }

    fun routeFdsAsync(
        context: Context,
        fds: List<ParcelFileDescriptor>,
        names: List<String>,
        mimes: List<String>,
        sizes: List<Long?>,
        ttlSeconds: Long,
        sessionId: String? = Session.activeSessionId(context),
        uriStrings: List<String> = emptyList(),
        isCancelled: () -> Boolean = { false },
        onProgress: (index: Int, count: Int, written: Long, total: Long?, routeLabel: String) -> Unit,
        onDone: (FileRouteOutcome) -> Unit
    ) {
        val sources = fds.mapIndexed { idx, fd ->
            FileSource(
                name = names.getOrElse(idx) { "file_$idx" },
                mime = mimes.getOrElse(idx) { "application/octet-stream" },
                declaredSize = sizes.getOrNull(idx),
                uriString = uriStrings.getOrNull(idx),
                openStream = { FileInputStream(fd.fileDescriptor) }
            )
        }
        routeFileSourcesAsync(context, sources, ttlSeconds, sessionId, isCancelled, onProgress, onDone)
    }

    data class FileSource(
        val name: String,
        val mime: String,
        val declaredSize: Long?,
        val uriString: String?,
        val openStream: () -> InputStream
    )

    private fun routeFileSourcesAsync(
        context: Context,
        sources: List<FileSource>,
        ttlSeconds: Long,
        sessionId: String?,
        isCancelled: () -> Boolean,
        onProgress: (index: Int, count: Int, written: Long, total: Long?, routeLabel: String) -> Unit,
        onDone: (FileRouteOutcome) -> Unit
    ) {
        init(context)
        reconcileWithTrustedPeers(context)

        Thread {
            var sentCount = 0
            var pausedLarge = false
            var lastError: String? = null
            var lastLabel = ""
            val totalFiles = sources.size

            val targetPeers = selectTargetPeers(context)
            val offlinePeers = targetPeers.filter { it.offlineEndpoint != null }
            val hasOnlineOnlyPeers = targetPeers.any { it.offlineEndpoint == null && it.onlineConnected }

            for (i in 0 until totalFiles) {
                if (isCancelled()) break
                val src = sources[i]
                val msgId = UUID.randomUUID().toString()
                val size = src.declaredSize ?: -1L
                val isLargeFile = size > TeilenApi.MAX_UPLOAD_BYTES

                if (isLargeFile) {
                    // > 30 MB: Strict OFFLINE_LAN ONLY (Never fall back to Cloud; pause and keep byte offset)
                    val peer = offlinePeers.firstOrNull()
                    if (peer == null || peer.offlineEndpoint == null) {
                        pausedLarge = true
                        val pausedItem = PausedLanTransfer(
                            uploadId = UUID.randomUUID().toString(),
                            messageId = msgId,
                            targetDeviceId = "any",
                            targetDeviceName = "Nearby Peer",
                            fileName = src.name,
                            mimeType = src.mime,
                            uriString = src.uriString,
                            totalBytes = size,
                            bytesUploaded = 0L,
                            ttlSeconds = ttlSeconds,
                            sessionId = sessionId,
                            reason = "Offline link lost — reconnect to resume"
                        )
                        if (src.uriString != null) {
                            PausedTransferStore.save(context, pausedItem)
                        }
                        lastError = "Offline link lost — reconnect to resume"
                        break
                    }

                    val ep = peer.offlineEndpoint
                    val uploadId = UUID.randomUUID().toString()
                    lastLabel = "⚡ Direct LAN · ${peer.deviceName}"
                    val res = TeilenApi.uploadLanResumable(
                        context = context,
                        hostAddress = ep.host,
                        port = ep.port,
                        token = ep.lanToken ?: Session.token(context),
                        uploadId = uploadId,
                        messageId = msgId,
                        openStream = src.openStream,
                        displayName = src.name,
                        mime = src.mime,
                        totalSize = size,
                        startOffset = 0L,
                        ttlSeconds = ttlSeconds,
                        sessionId = sessionId,
                        boundNetwork = ep.boundNetwork,
                        isCancelled = isCancelled,
                        onProgress = { written, total ->
                            mainHandler.post { onProgress(i + 1, totalFiles, written, total, lastLabel) }
                        }
                    )

                    if (res.ok) {
                        sentCount++
                        markMessageIdSeen(msgId)
                        PairingSessionService.recordOfflineTraffic()
                    } else {
                        pausedLarge = true
                        onOfflineEndpointLost(context, peer.deviceId)
                        if (src.uriString != null) {
                            PausedTransferStore.save(
                                context,
                                PausedLanTransfer(
                                    uploadId = uploadId,
                                    messageId = msgId,
                                    targetDeviceId = peer.deviceId,
                                    targetDeviceName = peer.deviceName,
                                    fileName = src.name,
                                    mimeType = src.mime,
                                    uriString = src.uriString,
                                    totalBytes = size,
                                    bytesUploaded = res.bytesUploaded,
                                    ttlSeconds = ttlSeconds,
                                    sessionId = sessionId,
                                    reason = "Offline link lost — reconnect to resume (${TeilenApi.humanSize(res.bytesUploaded)} / ${TeilenApi.humanSize(size)})"
                                )
                            )
                        }
                        lastError = "Offline link lost — reconnect to resume"
                        break
                    }
                    continue
                }

                // Items <= 30 MB: Offline-First + Concurrent Fan-Out + Cloud Fallback
                var lanSent = false
                val lanFutures = mutableListOf<Future<Pair<Boolean, String>>>()

                for (peer in offlinePeers) {
                    val ep = peer.offlineEndpoint ?: continue
                    val routeStr = "⚡ LAN · ${peer.deviceName}"
                    lastLabel = routeStr
                    lanFutures.add(fanOutExecutor.submit<Pair<Boolean, String>> {
                        val (ok, msg) = TeilenApi.uploadSmallFileLanBlocking(
                            context = context,
                            hostAddress = ep.host,
                            port = ep.port,
                            token = ep.lanToken ?: Session.token(context),
                            sourceOpen = src.openStream,
                            displayName = src.name,
                            mime = src.mime,
                            declaredSize = src.declaredSize,
                            ttlSeconds = ttlSeconds,
                            sessionId = sessionId,
                            messageId = msgId,
                            boundNetwork = ep.boundNetwork,
                            onProgress = { written, total ->
                                mainHandler.post { onProgress(i + 1, totalFiles, written, total, routeStr) }
                            }
                        )
                        if (ok) {
                            PairingSessionService.recordOfflineTraffic()
                        } else {
                            onOfflineEndpointLost(context, peer.deviceId)
                        }
                        ok to msg
                    })
                }

                var cloudFuture: Future<Pair<Boolean, String>>? = null
                if ((hasOnlineOnlyPeers || offlinePeers.isEmpty()) && !Session.token(context).isNullOrBlank()) {
                    val cloudLabel = "Encrypted Cloud Relay"
                    if (offlinePeers.isEmpty()) lastLabel = cloudLabel
                    cloudFuture = fanOutExecutor.submit<Pair<Boolean, String>> {
                        TeilenApi.uploadStreamBlocking(
                            baseUrl = Server.getCloudUrl(context),
                            token = Session.token(context),
                            name = src.name,
                            mime = src.mime,
                            declaredSize = src.declaredSize,
                            ttlSeconds = ttlSeconds,
                            sessionId = sessionId,
                            messageId = msgId,
                            open = src.openStream,
                            onProgress = { written, total ->
                                if (offlinePeers.isEmpty()) {
                                    mainHandler.post { onProgress(i + 1, totalFiles, written, total, cloudLabel) }
                                }
                            }
                        )
                    }
                }

                for (f in lanFutures) {
                    val (ok, msg) = runCatching { f.get() }.getOrElse { false to (it.message ?: "error") }
                    if (ok) lanSent = true else lastError = msg
                }

                var cloudSent = false
                if (cloudFuture != null) {
                    val (ok, msg) = runCatching { cloudFuture.get() }.getOrElse { false to (it.message ?: "error") }
                    cloudSent = ok
                    if (!ok) lastError = msg
                }

                // Dual-paired fallback: LAN failed and cloud wasn't called yet -> auto fallback to Cloud
                if (!lanSent && cloudFuture == null && !Session.token(context).isNullOrBlank()) {
                    val cloudLabel = "Encrypted Cloud Relay"
                    lastLabel = cloudLabel
                    val (ok, msg) = TeilenApi.uploadStreamBlocking(
                        baseUrl = Server.getCloudUrl(context),
                        token = Session.token(context),
                        name = src.name,
                        mime = src.mime,
                        declaredSize = src.declaredSize,
                        ttlSeconds = ttlSeconds,
                        sessionId = sessionId,
                        messageId = msgId,
                        open = src.openStream,
                        onProgress = { written, total ->
                            mainHandler.post { onProgress(i + 1, totalFiles, written, total, cloudLabel) }
                        }
                    )
                    cloudSent = ok
                    if (!ok) lastError = msg
                }

                if (lanSent || cloudSent) {
                    sentCount++
                    markMessageIdSeen(msgId)
                    if (lanSent && cloudSent) lastLabel = "⚡ LAN + Cloud Fan-Out"
                }
            }

            mainHandler.post {
                onDone(
                    FileRouteOutcome(
                        ok = sentCount == totalFiles && !pausedLarge,
                        sentCount = sentCount,
                        totalCount = totalFiles,
                        pausedLargeTransfer = pausedLarge,
                        routeLabel = lastLabel,
                        errorMessage = lastError
                    )
                )
            }
        }.apply { name = "teilen-route-files" }.start()
    }

    fun resumePausedLargeTransfers(context: Context) {
        if (isResumingPaused) return
        val paused = PausedTransferStore.getAll(context)
        if (paused.isEmpty()) return
        val activePeer = getPrimaryOfflinePeer() ?: return
        val ep = activePeer.offlineEndpoint ?: return

        Thread {
            if (isResumingPaused) return@Thread
            isResumingPaused = true
            try {
                for (item in paused) {
                    val uriStr = item.uriString ?: continue
                    val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: continue
                    val token = ep.lanToken ?: Session.token(context)
                    val serverOffset = TeilenApi.queryLanUploadOffset(
                        context, ep.host, ep.port, token, item.uploadId, ep.boundNetwork
                    )
                    val startOffset = maxOf(0L, serverOffset.takeIf { it > 0 } ?: item.bytesUploaded)
                    val res = TeilenApi.uploadLanResumable(
                        context = context,
                        hostAddress = ep.host,
                        port = ep.port,
                        token = token,
                        uploadId = item.uploadId,
                        messageId = item.messageId,
                        openStream = {
                            context.contentResolver.openInputStream(uri)
                                ?: throw java.io.FileNotFoundException("Cannot reopen ${item.fileName}")
                        },
                        displayName = item.fileName,
                        mime = item.mimeType,
                        totalSize = item.totalBytes,
                        startOffset = startOffset,
                        ttlSeconds = item.ttlSeconds,
                        sessionId = item.sessionId,
                        boundNetwork = ep.boundNetwork,
                        onProgress = { _, _ -> }
                    )
                    if (res.ok) {
                        PausedTransferStore.remove(context, item.uploadId)
                        markMessageIdSeen(item.messageId)
                        PairingSessionService.recordOfflineTraffic()
                        Log.i(TAG, "Resumed and completed paused transfer: ${item.fileName}")
                    } else {
                        PausedTransferStore.save(context, item.copy(bytesUploaded = res.bytesUploaded))
                        break
                    }
                }
            } finally {
                isResumingPaused = false
            }
        }.apply { name = "teilen-resume-large" }.start()
    }

    // --------------------------------------------------------- Internals

    private fun selectTargetPeers(context: Context): List<PeerChannels> {
        val all = registry.values.toList()
        if (all.isEmpty()) return emptyList()

        return if (getRoutingTargetMode(context) == RoutingTargetMode.ACTIVE_DEVICE_ONLY) {
            val activeId = getActiveTargetDeviceId(context)
            val chosen = (if (activeId != null) all.firstOrNull { it.deviceId == activeId } else null)
                ?: all.firstOrNull { it.offlineEndpoint != null }
                ?: all.firstOrNull()
            listOfNotNull(chosen)
        } else {
            all
        }
    }

    private fun resolveRegistryKey(deviceId: String, fingerprint: String?): String {
        if (!fingerprint.isNullOrBlank()) {
            for ((k, pc) in registry) {
                if (pc.offlineEndpoint?.clientFingerprint.equals(fingerprint, ignoreCase = true)) {
                    return k
                }
            }
        }
        return deviceId
    }

    private fun reconcileWithTrustedPeers(context: Context) {
        val trustedList = TrustedLanPeers.getAll(context)
        val wifi = NetworkBoundClient.getWifiNetwork()
        val liveDiscovered = LanPeerManager.peersFlow.value

        for (lp in liveDiscovered) {
            if (lp.isPaired) {
                val trusted = trustedList.firstOrNull { it.nodeId == lp.nodeId }
                val existing = registry[lp.nodeId]
                if (wifi != null && existing?.offlineEndpoint == null) {
                    registry[lp.nodeId] = PeerChannels(
                        deviceId = lp.nodeId,
                        deviceName = lp.deviceName,
                        offlineEndpoint = LanEndpoint(
                            host = lp.hostAddress,
                            port = lp.port,
                            boundNetwork = wifi,
                            lastHeartbeatMs = lp.lastSeen,
                            lanToken = trusted?.lanToken,
                            clientFingerprint = lp.fingerprint
                        ),
                        onlineConnected = existing?.onlineConnected ?: Session.isPaired(context)
                    )
                }
            }
        }
        _peersFlow.value = registry.values.toList()
    }

    private fun publishAndPersist(context: Context) {
        val snapshot = registry.values.toList()
        _peersFlow.value = snapshot
        val array = JSONArray()
        snapshot.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PEERS, array.toString())
            .apply()
    }

    private fun loadPersistedRegistry(context: Context) {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PEERS, null) ?: return
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val pc = PeerChannels.fromJson(obj)
                if (pc.deviceId.isNotBlank()) {
                    // Do not resurrect stale hotspot-only endpoints across cold restarts without verifying link
                    val ep = pc.offlineEndpoint?.takeIf { !it.isHotspotLink }
                    registry[pc.deviceId] = pc.copy(offlineEndpoint = ep)
                }
            }
            _peersFlow.value = registry.values.toList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed loading persisted peer registry: ${e.message}")
        }
    }
}
