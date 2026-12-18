package com.teilen.app.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.crypto.PairingCrypto
import com.teilen.app.crypto.SecureKeyManager
import com.teilen.app.data.model.TrustedPeer
import com.teilen.app.data.storage.TrustedLanPeers
import com.teilen.app.lan.LanPeerManager
import com.teilen.app.network.NetworkBoundClient
import com.teilen.app.network.TeilenApi
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 1: BLE Nearby Discovery & Smart Transport Upgrade Controller.
 * Handles Bluetooth Low Energy advertising, GATT service hosting, scanning,
 * pairing handshake, and zero-touch transport upgrade (Direct LAN or Cloud).
 */
@SuppressLint("MissingPermission")
object BlePairingManager {

    private const val TAG = "BlePairingManager"

    // ------------------------------------------------------------- Protocol Constants
    val TEILEN_SERVICE_UUID: UUID = UUID.fromString("7e11e001-8a4c-4b92-9f31-000000000001")
    val PAIR_REQUEST_UUID: UUID = UUID.fromString("7e11e002-8a4c-4b92-9f31-000000000001")
    val PAIR_RESPONSE_UUID: UUID = UUID.fromString("7e11e003-8a4c-4b92-9f31-000000000001")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val GATT_MTU = 512
    const val PROTOCOL_VERSION: Byte = 0x01
    const val PLATFORM_ANDROID: Byte = 0x01
    const val PLATFORM_LINUX: Byte = 0x02
    const val PLATFORM_WEB: Byte = 0x03

    // ------------------------------------------------------------- Models
    data class BleNearbyPeer(
        val device: BluetoothDevice,
        val deviceName: String,
        val platform: String,
        val address: String,
        val rssi: Int,
        val lastSeen: Long = System.currentTimeMillis()
    )

    data class IncomingBlePairRequest(
        val requestId: String,
        val deviceName: String,
        val platform: String,
        val clientFingerprint: String,
        val lanIp: String?,
        val lanPort: Int?,
        val wifiBssidHash: String? = null,
        val online: Boolean,
        val connectedDevice: BluetoothDevice
    )

    // ------------------------------------------------------------- State
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private val discoveredPeers = ConcurrentHashMap<String, BleNearbyPeer>()
    private var onPeersUpdatedListener: ((List<BleNearbyPeer>) -> Unit)? = null
    private var onIncomingRequestListener: ((IncomingBlePairRequest, (Boolean, JSONObject?) -> Unit) -> Unit)? = null

    private var activeClientGatt: BluetoothGatt? = null
    private var isAdvertising = false
    private var isScanning = false

    // ------------------------------------------------------------- Permissions Check
    fun hasPermissions(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scan = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            val adv = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            val conn = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            return scan && adv && conn
        } else {
            val bt = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
            val admin = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADMIN) == PackageManager.PERMISSION_GRANTED
            val loc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            return bt && admin && loc
        }
    }

    fun getRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        return bm.adapter?.isEnabled == true
    }

    // ------------------------------------------------------------- Start Lifecycle
    @Synchronized
    fun start(
        context: Context,
        onPeersUpdated: (List<BleNearbyPeer>) -> Unit,
        onIncomingRequest: (IncomingBlePairRequest, (Boolean, JSONObject?) -> Unit) -> Unit
    ) {
        if (!hasPermissions(context) || !isBluetoothEnabled(context)) {
            Log.w(TAG, "Bluetooth permissions missing or Bluetooth is disabled")
            return
        }

        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        bluetoothManager = bm
        bluetoothAdapter = bm.adapter ?: return

        this.onPeersUpdatedListener = onPeersUpdated
        this.onIncomingRequestListener = onIncomingRequest

        discoveredPeers.clear()
        startGattServer(context)
        startAdvertising(context)
        startScanning(context)
    }

    @Synchronized
    fun stop(context: Context? = null) {
        stopScanning()
        stopAdvertising()
        stopGattServer()
        activeClientGatt?.let {
            try {
                it.disconnect()
                it.close()
            } catch (_: Exception) {}
        }
        activeClientGatt = null
        discoveredPeers.clear()
        onPeersUpdatedListener = null
        onIncomingRequestListener = null
    }

    // ------------------------------------------------------------- Receiver: GATT Server
    private fun startGattServer(context: Context) {
        if (gattServer != null) return
        val bm = bluetoothManager ?: return

        val serverCallback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                Log.d(TAG, "GATT Server connection state change: device=${device.address}, status=$status, newState=$newState")
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }

                if (characteristic.uuid == PAIR_REQUEST_UUID && value != null) {
                    try {
                        val jsonStr = String(value, StandardCharsets.UTF_8)
                        Log.i(TAG, "Received BLE PAIR_REQUEST: $jsonStr")
                        val json = JSONObject(jsonStr)

                        val req = IncomingBlePairRequest(
                            requestId = json.optString("requestId", UUID.randomUUID().toString()),
                            deviceName = json.optString("deviceName", "Nearby Device"),
                            platform = json.optString("platform", "Android"),
                            clientFingerprint = json.optString("clientFingerprint", ""),
                            lanIp = json.optString("lanIp").takeIf { it.isNotBlank() },
                            lanPort = json.optInt("lanPort", 0).takeIf { it > 0 },
                            wifiBssidHash = json.optString("wifiBssidHash").takeIf { it.isNotBlank() },
                            online = json.optBoolean("online", false),
                            connectedDevice = device
                        )

                        mainHandler.post {
                            onIncomingRequestListener?.invoke(req) { approved, responseData ->
                                sendPairResponse(device, req.requestId, approved, responseData)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error handling BLE PAIR_REQUEST", e)
                        sendPairResponse(device, UUID.randomUUID().toString(), approved = false, null)
                    }
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                Log.d(TAG, "PAIR_RESPONSE notification sent to ${device.address}: status=$status")
            }
        }

        try {
            val srv = bm.openGattServer(context, serverCallback) ?: return
            val service = BluetoothGattService(TEILEN_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val pairRequestChar = BluetoothGattCharacteristic(
                PAIR_REQUEST_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )

            val pairResponseChar = BluetoothGattCharacteristic(
                PAIR_RESPONSE_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )

            val cccd = BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ
            )
            pairResponseChar.addDescriptor(cccd)

            service.addCharacteristic(pairRequestChar)
            service.addCharacteristic(pairResponseChar)

            srv.addService(service)
            gattServer = srv
            Log.i(TAG, "GATT Server started for TEILEN_SERVICE_UUID")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start GATT server", e)
        }
    }

    private fun sendPairResponse(device: BluetoothDevice, requestId: String, approved: Boolean, payload: JSONObject?) {
        val srv = gattServer ?: return
        val service = srv.getService(TEILEN_SERVICE_UUID) ?: return
        val charRes = service.getCharacteristic(PAIR_RESPONSE_UUID) ?: return

        val out = JSONObject()
        out.put("requestId", requestId)
        if (approved) {
            out.put("status", "accepted")
            if (payload != null) {
                val keys = payload.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    out.put(k, payload.get(k))
                }
            }
        } else {
            out.put("status", "rejected")
        }

        val bytes = out.toString().toByteArray(StandardCharsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            srv.notifyCharacteristicChanged(device, charRes, false, bytes)
        } else {
            @Suppress("DEPRECATION")
            charRes.value = bytes
            @Suppress("DEPRECATION")
            srv.notifyCharacteristicChanged(device, charRes, false)
        }
        Log.i(TAG, "Notified PAIR_RESPONSE to ${device.address}: ${out.optString("status")}")
    }

    private fun stopGattServer() {
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {}
        gattServer = null
    }

    // ------------------------------------------------------------- Receiver: BLE Advertising
    private fun startAdvertising(context: Context) {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isMultipleAdvertisementSupported) {
            Log.w(TAG, "BLE advertising is not supported on this device")
            return
        }
        val adv = adapter.bluetoothLeAdvertiser ?: return
        advertiser = adv

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android" }
        val truncatedName = devName.toByteArray(StandardCharsets.UTF_8).take(11).toByteArray()
        val serviceData = byteArrayOf(PROTOCOL_VERSION, PLATFORM_ANDROID) + truncatedName

        val pUuid = ParcelUuid(TEILEN_SERVICE_UUID)

        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(pUuid)
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(pUuid, serviceData)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.i(TAG, "BLE Advertising started for $devName")
                isAdvertising = true
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "BLE Advertising start failed: $errorCode")
                isAdvertising = false
            }
        }

        try {
            adv.startAdvertising(settings, advData, scanResponse, callback)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BLE advertising", e)
        }
    }

    private fun stopAdvertising() {
        if (!isAdvertising) return
        try {
            advertiser?.stopAdvertising(object : AdvertiseCallback() {})
        } catch (_: Exception) {}
        advertiser = null
        isAdvertising = false
    }

    // ------------------------------------------------------------- Initiator: BLE Scanning
    private fun startScanning(context: Context) {
        val adapter = bluetoothAdapter ?: return
        val sc = adapter.bluetoothLeScanner ?: return
        scanner = sc

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(TEILEN_SERVICE_UUID))
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handleScanResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "BLE Scan failed: $errorCode")
            }
        }

        try {
            sc.startScan(listOf(filter), settings, callback)
            isScanning = true
            Log.i(TAG, "BLE Scan started for TEILEN_SERVICE_UUID")
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BLE scanner", e)
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val record = result.scanRecord

        var platformStr = "Nearby Device"
        var parsedName: String? = null

        val pUuid = ParcelUuid(TEILEN_SERVICE_UUID)
        val sData = record?.getServiceData(pUuid)
        if (sData != null && sData.size >= 2) {
            val platByte = sData[1]
            platformStr = when (platByte) {
                PLATFORM_ANDROID -> "Android"
                PLATFORM_LINUX -> "Linux"
                PLATFORM_WEB -> "Web/Desktop"
                else -> "Nearby Device"
            }
            if (sData.size > 2) {
                parsedName = String(sData.copyOfRange(2, sData.size), StandardCharsets.UTF_8).trim()
            }
        }

        val finalName = parsedName?.takeIf { it.isNotBlank() }
            ?: record?.deviceName?.takeIf { it.isNotBlank() }
            ?: device.name?.takeIf { it.isNotBlank() }
            ?: "Teilen ($platformStr)"

        val peer = BleNearbyPeer(
            device = device,
            deviceName = finalName,
            platform = platformStr,
            address = device.address,
            rssi = result.rssi,
            lastSeen = System.currentTimeMillis()
        )

        discoveredPeers[device.address] = peer
        mainHandler.post {
            onPeersUpdatedListener?.invoke(discoveredPeers.values.toList())
        }
    }

    private fun stopScanning() {
        if (!isScanning) return
        try {
            scanner?.stopScan(object : ScanCallback() {})
        } catch (_: Exception) {}
        scanner = null
        isScanning = false
    }

    // ------------------------------------------------------------- Initiator: Handshake & Transport Upgrade
    fun initiatePairing(
        context: Context,
        peer: BleNearbyPeer,
        onStatus: (String) -> Unit,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val devName = listOfNotNull(Build.MANUFACTURER, Build.MODEL).joinToString(" ").ifBlank { "Android Device" }
        val fp = Session.clientFingerprint(context)
        val localWifiIp = getLocalWifiIpAddress()
        val wifiBssidHash = com.teilen.app.service.PairingSessionService.getWifiBssidHash(context)
        val isOnline = Session.isPaired(context) || NetworkBoundClient.getWifiNetwork() != null
        val reqId = UUID.randomUUID().toString()

        val reqJson = JSONObject().apply {
            put("requestId", reqId)
            put("deviceName", devName)
            put("platform", "Android")
            put("clientFingerprint", fp)
            if (!localWifiIp.isNullOrBlank()) {
                put("lanIp", localWifiIp)
                put("lanPort", 45890)
            }
            if (wifiBssidHash.isNotBlank()) {
                put("wifiBssidHash", wifiBssidHash)
            }
            put("online", isOnline)
        }

        val completed = AtomicBoolean(false)
        fun finish(ok: Boolean, msg: String?) {
            if (completed.compareAndSet(false, true)) {
                activeClientGatt?.let {
                    try {
                        it.disconnect()
                        it.close()
                    } catch (_: Exception) {}
                }
                activeClientGatt = null
                mainHandler.post { onComplete(ok, msg) }
            }
        }

        // 45s safety timeout
        mainHandler.postDelayed({
            if (!completed.get()) {
                finish(false, "Pairing handshake timed out after 45s")
            }
        }, 45_000L)

        onStatus("Connecting to ${peer.deviceName} via BLE…")

        val clientCallback = object : BluetoothGattCallback() {
            private var pairResponseChar: BluetoothGattCharacteristic? = null

            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.i(TAG, "GATT Client connected to ${peer.address}, requesting MTU 512")
                    mainHandler.post { onStatus("Requesting BLE MTU 512…") }
                    gatt.requestMtu(GATT_MTU)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.d(TAG, "GATT Client disconnected from ${peer.address}")
                    if (!completed.get()) {
                        finish(false, "BLE connection lost")
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                Log.i(TAG, "GATT MTU updated to $mtu (status=$status), discovering services…")
                mainHandler.post { onStatus("Discovering services…") }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    finish(false, "Failed to discover GATT services ($status)")
                    return
                }

                val service = gatt.getService(TEILEN_SERVICE_UUID)
                if (service == null) {
                    finish(false, "Teilen BLE service not found on peer")
                    return
                }

                val reqChar = service.getCharacteristic(PAIR_REQUEST_UUID)
                val resChar = service.getCharacteristic(PAIR_RESPONSE_UUID)

                if (reqChar == null || resChar == null) {
                    finish(false, "Required BLE characteristics missing on peer")
                    return
                }

                pairResponseChar = resChar

                // Step 1: Enable notifications on PAIR_RESPONSE
                gatt.setCharacteristicNotification(resChar, true)
                val cccd = resChar.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                } else {
                    // Write request directly
                    writePairRequest(gatt, reqChar, reqJson)
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == CCCD_UUID) {
                    val service = gatt.getService(TEILEN_SERVICE_UUID) ?: return
                    val reqChar = service.getCharacteristic(PAIR_REQUEST_UUID) ?: return
                    writePairRequest(gatt, reqChar, reqJson)
                }
            }

            private fun writePairRequest(gatt: BluetoothGatt, reqChar: BluetoothGattCharacteristic, json: JSONObject) {
                mainHandler.post { onStatus("Waiting for approval on ${peer.deviceName}…") }
                val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(reqChar, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                } else {
                    @Suppress("DEPRECATION")
                    reqChar.value = bytes
                    @Suppress("DEPRECATION")
                    reqChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(reqChar)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (characteristic.uuid == PAIR_RESPONSE_UUID) {
                    @Suppress("DEPRECATION")
                    handleResponseBytes(characteristic.value)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == PAIR_RESPONSE_UUID) {
                    handleResponseBytes(value)
                }
            }

            private fun handleResponseBytes(bytes: ByteArray?) {
                if (bytes == null) return
                try {
                    val jsonStr = String(bytes, StandardCharsets.UTF_8)
                    Log.i(TAG, "Received BLE PAIR_RESPONSE: $jsonStr")
                    val json = JSONObject(jsonStr)
                    val status = json.optString("status")

                    if (status.equals("rejected", ignoreCase = true)) {
                        finish(false, "Pairing rejected by ${peer.deviceName}")
                        return
                    }

                    if (status.equals("accepted", ignoreCase = true)) {
                        // Free BLE radio immediately before network negotiation
                        activeClientGatt?.let {
                            runCatching {
                                it.disconnect()
                                it.close()
                            }
                        }
                        activeClientGatt = null
                        mainHandler.post { onStatus("Accepted! Setting up offline/cloud transport…") }
                        com.teilen.app.service.PairingSessionService.handleAcceptedBlePairing(
                            context = context,
                            peer = peer,
                            response = json,
                            onStatus = onStatus
                        ) { ok, message ->
                            finish(ok, message)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling BLE response", e)
                    finish(false, "Invalid response from peer: ${e.message}")
                }
            }
        }

        try {
            val gatt = peer.device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE)
            activeClientGatt = gatt
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect GATT to ${peer.address}", e)
            finish(false, "Failed to connect GATT: ${e.message}")
        }
    }

    fun startQuickDiscoveryPulse(context: Context, durationMs: Long = 6000L) {
        if (!hasPermissions(context) || !isBluetoothEnabled(context)) return
        if (isScanning) return
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        bluetoothManager = bm
        bluetoothAdapter = bm.adapter ?: return
        startScanning(context)
        mainHandler.postDelayed({
            if (onPeersUpdatedListener == null) {
                stopScanning()
            }
        }, durationMs)
    }

    private fun getLocalWifiIpAddress(): String? {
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
}
