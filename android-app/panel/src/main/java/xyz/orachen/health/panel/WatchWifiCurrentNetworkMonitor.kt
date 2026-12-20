package xyz.orachen.health.panel

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Arrays
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import xyz.orachen.health.panel.watch.WatchWifiNetwork
import xyz.orachen.health.panel.watch.WatchWifiReadStatus
import xyz.orachen.health.panel.watch.WatchWifiRootReader

/**
 * Watches real Wi-Fi transport arrivals while the user enables "连接新 Wi-Fi 时同步".
 * It never persists SSIDs or credentials and never requests Location access. When ColorOS hides
 * the current SSID from ordinary apps, manual in-memory selection remains available.
 */
internal class WatchWifiCurrentNetworkMonitor(
    context: Context,
) {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hp-wifi-current").apply { isDaemon = true }
    }
    private val registered = AtomicBoolean(false)
    private var previousFingerprint: String? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val capabilities = runCatching { connectivity?.getNetworkCapabilities(network) }
                .getOrNull()
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return
            val ssid = currentSsid(capabilities)
            if (ssid.isNullOrBlank()) return
            worker.execute { syncNewNetwork(ssid) }
        }
    }

    @Synchronized
    fun start() {
        if (!enabled() || connectivity == null) {
            stop()
            return
        }
        if (!registered.compareAndSet(false, true)) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivity.registerNetworkCallback(request, callback)
        } catch (_: RuntimeException) {
            registered.set(false)
        }
    }

    @Synchronized
    fun reload() {
        stop()
        start()
    }

    @Synchronized
    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        runCatching { connectivity?.unregisterNetworkCallback(callback) }
    }

    private fun enabled(): Boolean =
        WatchFeaturePreferences.read(app).optBoolean("wifi_sync", false)

    private fun currentSsid(capabilities: NetworkCapabilities?): String? {
        val fromCapabilities = capabilities?.transportInfo as? WifiInfo
        val raw = fromCapabilities?.ssid
            ?: runCatching { wifi?.connectionInfo?.ssid }.getOrNull()
            ?: return null
        val value = raw.removeSurrounding("\"")
        if (value.isBlank() || value == WifiManager.UNKNOWN_SSID ||
            value.contains("unknown ssid", ignoreCase = true)
        ) {
            return null
        }
        return value
    }

    private fun syncNewNetwork(ssid: String) {
        if (!enabled() || WatchDevicePreferences.device(app) == null) return
        val read = WatchWifiRootReader.readSavedNetworks()
        if (read.status != WatchWifiReadStatus.OK) return
        val network = read.networks
            .filter {
                it.supportedByProtocol &&
                    it.ssid == ssid
            }
            .maxWithOrNull(
                compareBy<WatchWifiNetwork> { it.password.isNotEmpty() }
                    .thenBy { it.lastConnectedMs },
            ) ?: return
        val fingerprint = fingerprint(network)
        if (fingerprint == previousFingerprint) return
        previousFingerprint = fingerprint
        if (WatchWifiSyncQueue.enqueueAll(listOf(network)) > 0) {
            WatchAutoSyncService.syncNow(app)
        }
    }

    private fun fingerprint(network: WatchWifiNetwork): String {
        val device = WatchDevicePreferences.device(app)?.address.orEmpty()
        val material = (
            device + "\u0000" + network.ssid + "\u0000" + network.password +
                "\u0000" + network.encodeType
            ).toByteArray(StandardCharsets.UTF_8)
        return try {
            MessageDigest.getInstance("SHA-256").digest(material)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } finally {
            Arrays.fill(material, 0)
        }
    }
}
