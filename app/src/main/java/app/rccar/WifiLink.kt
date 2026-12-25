package app.rccar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import java.io.Closeable
import java.net.Inet4Address

/**
 * Joins the car's WiFi from inside the app and pins all of the app's traffic to it.
 *
 * The original app just used whatever network the phone was on, so Android would happily drop the
 * car's internet-less WiFi or route traffic over mobile data. Here we explicitly *request* the car
 * network (WifiNetworkSpecifier, no INTERNET capability) and bind the process to it; the request
 * stays registered, so when the car reboots or goes out of range Android reconnects by itself.
 */
class WifiLink(context: Context, private val listener: Listener) {
    interface Listener {
        fun onCarNetwork(network: Network, localIp: String?, bssid: String?)
        fun onCarNetworkLost()
        fun onWifiStatus(text: String)
    }

    data class SavedCar(val ssid: String, val password: String?, val bssid: String?)

    private val ctx = context.applicationContext
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val wm = ctx.getSystemService(WifiManager::class.java)
    private val prefs = ctx.getSharedPreferences("car", Context.MODE_PRIVATE)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var current: Network? = null
    private val lowLatencyLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "rccar:drive")
        .apply { setReferenceCounted(false) }
    @Volatile var bssid: String? = null
        private set

    var saved: SavedCar?
        get() = prefs.getString("ssid", null)?.let { SavedCar(it, prefs.getString("pass", null), prefs.getString("bssid", null)) }
        set(v) {
            prefs.edit().apply {
                if (v == null) clear() else putString("ssid", v.ssid).putString("pass", v.password).putString("bssid", v.bssid)
            }.apply()
        }

    /** While on, Android keeps the WiFi radio out of power save, which otherwise delays and drops packets. */
    fun setLowLatency(on: Boolean) {
        try {
            if (on) {
                lowLatencyLock.acquire()
            } else if (lowLatencyLock.isHeld) {
                lowLatencyLock.release()
            }
        } catch (e: RuntimeException) {
            listener.onWifiStatus("Low-latency WiFi unavailable: ${e.message}")
        }
    }

    fun connect(car: SavedCar) {
        release()
        bssid = car.bssid
        listener.onWifiStatus("Joining \"${car.ssid}\"…")
        val spec = WifiNetworkSpecifier.Builder().setSsid(car.ssid).apply {
            if (!car.password.isNullOrEmpty()) setWpa2Passphrase(car.password)
        }.build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) = available(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = caps(caps)
                override fun onLost(network: Network) = lost(network)
                override fun onUnavailable() = unavailable(car)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = available(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = caps(caps)
                override fun onLost(network: Network) = lost(network)
                override fun onUnavailable() = unavailable(car)
            }
        }
        callback = cb
        cm.requestNetwork(req, cb)
    }

    private fun available(network: Network) {
        current = network
        cm.bindProcessToNetwork(network)
        val ip = cm.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress
        if (bssid == null) {
            @Suppress("DEPRECATION")
            bssid = wm.connectionInfo?.bssid?.takeIf { it != "02:00:00:00:00:00" }
        }
        listener.onWifiStatus("On car WiFi ($ip)")
        listener.onCarNetwork(network, ip, bssid)
    }

    private fun caps(caps: NetworkCapabilities) {
        if (Build.VERSION.SDK_INT >= 29) {
            (caps.transportInfo as? WifiInfo)?.bssid?.takeIf { it != "02:00:00:00:00:00" }?.let { bssid = it }
        }
    }

    private fun lost(network: Network) {
        if (network != current) return
        current = null
        cm.bindProcessToNetwork(null)
        listener.onWifiStatus("Car WiFi lost — waiting for it to come back…")
        listener.onCarNetworkLost()
    }

    private fun unavailable(car: SavedCar) {
        listener.onWifiStatus("Couldn't join \"${car.ssid}\". Is the car on? Tap WiFi to retry.")
        callback = null
    }

    fun release() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
        if (current != null) cm.bindProcessToNetwork(null)
        current = null
    }

    /** Calls [onResults] on the main thread whenever Android finishes a scan, until closed. */
    fun watchScanResults(onResults: () -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onResults()
        }
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter)
        }
        return Closeable { ctx.unregisterReceiver(receiver) }
    }

    /** Returns false if Android refused, usually because of its limit on how often apps may scan. */
    @Suppress("DEPRECATION")
    fun startScan() = runCatching { wm.startScan() }.getOrDefault(false)

    /** Nearby networks, likely car networks first. */
    fun scanResults(): List<ScanResult> {
        val all = try { wm.scanResults } catch (_: SecurityException) { emptyList() }
        return all.filter { ssidOf(it).isNotBlank() }
            .groupBy { ssidOf(it) }.map { (_, v) -> v.maxBy { it.level } }
            .sortedWith(compareByDescending<ScanResult> { looksLikeCar(ssidOf(it)) }.thenByDescending { it.level })
    }

    companion object {
        @Suppress("DEPRECATION")
        fun ssidOf(r: ScanResult): String =
            if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.removeSurrounding("\"") ?: "" else r.SSID ?: ""

        fun isOpen(r: ScanResult) = !(r.capabilities.contains("WPA") || r.capabilities.contains("WEP") || r.capabilities.contains("SAE"))

        fun looksLikeCar(ssid: String): Boolean {
            val s = ssid.lowercase()
            return listOf("car", "lh", "rc", "fpv", "wifi_", "wifi-", "cam", "jr", "w8028", "xr872").any { s.contains(it) }
        }
    }
}
