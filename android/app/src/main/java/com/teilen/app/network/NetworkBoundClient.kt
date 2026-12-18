package com.teilen.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Non-disruptive dual-path networking helper.
 * Binds LAN sockets directly to the local Wi-Fi / Ethernet interface so that local 192.168.x.x
 * transfers and WebSocket connections work offline and uninterrupted without hijacking or dropping
 * the phone's default internet connection (e.g. mobile 4G/5G data).
 */
object NetworkBoundClient {

    private const val TAG = "NetworkBoundClient"

    @Volatile
    private var wifiNetwork: Network? = null

    @Volatile
    private var dedicatedLocalNetwork: Network? = null

    @Volatile
    private var isInitialized = false

    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Synchronized
    fun init(context: Context) {
        if (isInitialized) return
        isInitialized = true

        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return

        try {
            // Check active networks at startup
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm.activeNetwork?.let { active ->
                    val caps = cm.getNetworkCapabilities(active)
                    if (caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                        wifiNetwork = active
                    }
                }
            }

            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()

            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Wi-Fi network available: $network")
                    wifiNetwork = network
                }

                override fun onLost(network: Network) {
                    Log.i(TAG, "Wi-Fi network lost: $network")
                    if (wifiNetwork == network) {
                        wifiNetwork = null
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        wifiNetwork = network
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register Wi-Fi network callback", e)
        }
    }

    fun getWifiNetwork(): Network? = dedicatedLocalNetwork ?: wifiNetwork

    fun getDedicatedLocalNetwork(): Network? = dedicatedLocalNetwork

    /**
     * Stores an explicit local Wi-Fi [Network] obtained from WifiNetworkSpecifier without
     * ever calling ConnectivityManager.bindProcessToNetwork(), keeping cellular data alive for cloud.
     */
    fun setDedicatedLocalNetwork(network: Network?) {
        dedicatedLocalNetwork = network
        Log.i(TAG, "Dedicated local offline network updated: $network")
    }

    /**
     * Dedicated OkHttpClient bound to the local Wi-Fi interface.
     * When a local/Wi-Fi network is active, traffic routes directly to the local subnet (e.g. 192.168.x.x / 10.42.x.x)
     * even if that Wi-Fi link has zero internet access, leaving mobile data completely undisturbed.
     */
    fun getLanClient(context: Context, overrideNetwork: Network? = null): OkHttpClient {
        init(context)
        val network = overrideNetwork ?: dedicatedLocalNetwork ?: wifiNetwork
        return if (network != null) {
            OkHttpClient.Builder()
                .socketFactory(network.socketFactory)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        } else {
            defaultClient
        }
    }

    /**
     * Dedicated streaming OkHttpClient for Direct LAN file transfers (multi-GB supported).
     * writeTimeout is explicitly set to 0 (unlimited) so large transfers do not drop mid-stream.
     * readTimeout is also set to 0 (unlimited) while waiting for server to flush to disk.
     */
    fun getLanStreamingClient(context: Context, overrideNetwork: Network? = null): OkHttpClient {
        init(context)
        val network = overrideNetwork ?: dedicatedLocalNetwork ?: wifiNetwork
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        if (network != null) {
            builder.socketFactory(network.socketFactory)
        }
        return builder.build()
    }

    fun getCloudClient(): OkHttpClient = defaultClient
}
