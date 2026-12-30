package io.github.sama01coreplayops.windroid32

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler

/**
 * The phone's Wi-Fi for Windows, as a line for the kernel (kernel/src/phone.hpp):
 * `W on {used security dBm MHz name}...`, the network in use first, names in hexadecimal digits.
 *
 * Android tells an app the names of networks only with the permission for the precise location, and only while the phone's
 * location is on. The user is asked for it when they look at the networks in Windows, and never before. Without it Windows
 * is connected and has internet just the same; the network is then called "Wi-Fi" there.
 *
 * The addresses of access points stay here, for they say where the phone is. No name of a network goes into a log.
 */
class Wifi(private val context: Context) {
    /** On the main thread: the user looks at the networks, and has not been asked for the permission. The activity does that. */
    var onAsk: () -> Unit = {}
    /** On the main thread: the user wants another network, or Wi-Fi on or off. The activity opens Android's list; false: it cannot. */
    var onPanel: () -> Boolean = { false }
    /** Whether that question is still open. */
    var asking = false
        private set

    private data class Net(val name: String, val security: Int, val dbm: Int, val mhz: Int)

    // Everything below happens on the main thread.
    private val main = Handler(context.mainLooper)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var tell: ((String) -> Unit)? = null
    private var sendLine: ((String) -> Unit)? = null
    /** The user is in Android's list. Not in the activity, for Android may make another one of that meanwhile. */
    private var away = false
    private var last = ""
    /** The user has said no: until the app starts anew they are not asked again. */
    private var refused = false
    /** The Wi-Fi network that Android is in. */
    private var network: Network? = null
    private var used: Net? = null
    private var networks: ConnectivityManager.NetworkCallback? = null

    private inner class Networks : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (networks !== this) return
            val info = capabilities.transportInfo as? WifiInfo ?: return
            // While nobody sees the app, Android leaves out the name again, of a network that is still the same.
            val before = used?.name.takeIf { network == this@Wifi.network }
            this@Wifi.network = network
            used = Net(name(info) ?: before ?: NAMELESS, security(info), if (info.rssi > -127) info.rssi else -60, info.frequency)
            say()
        }

        override fun onLost(network: Network) {
            if (networks !== this || network != this@Wifi.network) return
            this@Wifi.network = null
            used = null
            say()
        }
    }

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The location was turned on: a network says its name only to those who ask anew.
            if (intent.action == LocationManager.MODE_CHANGED_ACTION) listen()
            say()
        }
    }

    /** Windows starts; `tell` brings it lines that last, `sendLine` one that is only for this moment. */
    fun begin(tell: (String) -> Unit, sendLine: (String) -> Unit) {
        this.tell = tell
        this.sendLine = sendLine
        last = ""
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        filter.addAction(LocationManager.MODE_CHANGED_ACTION)
        context.registerReceiver(broadcasts, filter, null, main)
        listen()
        say()
    }

    fun end() {
        if (tell == null) return
        tell = null
        sendLine = null
        away = false
        asking = false
        context.unregisterReceiver(broadcasts)
        networks?.let(connectivity::unregisterNetworkCallback)
        networks = null
        network = null
        used = null
    }

    /** Whether the screen of Windows is to be seen. Only then does Android tell names. */
    fun seen(yes: Boolean) {
        if (yes && tell != null && used?.name == NAMELESS && allowed()) listen()
    }

    /** On a thread of the link: `W look`, somebody looks at the list of networks in Windows; `W panel`, see onPanel. */
    fun take(line: String) {
        when (line) {
            "W look" -> main.post(::look)
            "W panel" -> main.post(::choose)
        }
    }

    private fun choose() {
        if (tell == null || away) return
        away = onPanel()
        if (!away) back()
    }

    /** The user is in front of Windows again. */
    fun returned() {
        if (away) back()
    }

    /** Windows is joining until it hears this, or for a minute. */
    private fun back() {
        away = false
        sendLine?.invoke("W back")
        say()
    }

    /** What the user has said to the question. */
    fun answered(yes: Boolean) {
        asking = false
        refused = !yes
        if (!yes || tell == null) return
        listen()
        look()
    }

    private fun look() {
        if (tell == null) return
        if (allowed()) {
            // Android allows four in two minutes. The list that it has is there in any case.
            @Suppress("DEPRECATION")
            runCatching { wifi.startScan() }
            say()
        } else if (!refused && !asking) {
            asking = true
            onAsk()
        }
    }

    private fun allowed() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Hears of Android's Wi-Fi network from now on, first of the present one. */
    private fun listen() {
        networks?.let(connectivity::unregisterNetworkCallback)
        val wanted = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        networks = Networks().also { connectivity.registerNetworkCallback(wanted, it, main) }
    }

    private fun say() {
        val tell = tell ?: return
        val now = used
        val all = LinkedHashMap<String, Net>()
        if (now != null) all[now.name] = now
        for (n in around().sortedByDescending { it.dbm }) all.putIfAbsent(n.name, n)
        val line = "W ${bit(wifi.isWifiEnabled)}" + all.values.take(MOST).joinToString("") { n ->
            // Windows shows four steps; every single dBm would be a line.
            " ${bit(n === now)} ${n.security} ${n.dbm / 5 * 5} ${n.mhz} ${n.name}"
        }
        if (line != last) tell(line)
        last = line
    }

    private fun around(): List<Net> {
        if (!allowed()) return emptyList()
        val found = try {
            wifi.scanResults
        } catch (_: SecurityException) {
            return emptyList()
        }
        return found.mapNotNull { r ->
            @Suppress("DEPRECATION")
            val name = digits(if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.bytes else r.SSID?.toByteArray()) ?: return@mapNotNull null
            Net(name, security(r) ?: return@mapNotNull null, r.level, r.frequency)
        }
    }

    /** 0 none, 1 a password, 2 accounts; null: WEP, which neither Android nor Windows joins any more. */
    private fun security(r: ScanResult): Int? = r.capabilities.let { c ->
        when {
            "WEP" in c -> null
            "EAP" in c -> 2
            "PSK" in c || "SAE" in c -> 1
            else -> 0
        }
    }

    private fun security(info: WifiInfo) = when (info.currentSecurityType) {
        WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_OWE -> 0
        WifiInfo.SECURITY_TYPE_EAP, WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE,
        WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT, WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2, WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> 2
        else -> 1
    }

    /** Android has it in quotes, or if it is no text, its bytes in hexadecimal digits. */
    private fun name(info: WifiInfo): String? {
        val ssid = info.ssid
        if (ssid == null || ssid == WifiManager.UNKNOWN_SSID) return null
        if (ssid.length >= 2 && ssid.startsWith('"') && ssid.endsWith('"')) return digits(ssid.substring(1, ssid.length - 1).toByteArray())
        return digits(runCatching { ssid.chunked(2) { it.toString().toInt(16).toByte() }.toByteArray() }.getOrNull())
    }

    /** Null if there is no name; a hidden network has none, or only zeros. */
    private fun digits(name: ByteArray?): String? {
        if (name == null || name.size > 32 || name.all { it.toInt() == 0 }) return null
        return name.joinToString("") { "%02X".format(it) }
    }

    private fun bit(yes: Boolean) = if (yes) 1 else 0

    private companion object {
        /** "Wi-Fi", for a network whose name Android does not give. */
        const val NAMELESS = "57692D4669"

        /** As many networks as the kernel is told of. */
        const val MOST = 32
    }
}
