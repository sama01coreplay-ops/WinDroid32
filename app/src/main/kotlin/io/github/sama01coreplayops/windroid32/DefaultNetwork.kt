package io.github.sama01coreplayops.windroid32

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities

/** The default route of this app. All callbacks run on the main thread. A VPN may also
 * advertise the underlying transport. Keep its interface and Android's routing policy. */
internal class DefaultNetwork(private val changed: (linksChanged: Boolean) -> Unit) : ConnectivityManager.NetworkCallback() {
    var current: Network? = null
        private set
    private var caps: NetworkCapabilities? = null
    private var name = "-"
    private var revision = 0
    var blocked = false
        private set
    var privateDns = false
        private set

    val vpn get() = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    val portal get() = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
    val metered get() = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
    val validated get() = !blocked && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    /** Whether Android is in doubt about the internet, see [Internet]. Of a page to sign in it is sure. */
    val checkInternet get() = !blocked && !portal && !validated &&
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    val kind: String get() {
        val c = caps ?: return "none"
        return when {
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
    }

    override fun onAvailable(network: Network) = reset(network)

    override fun onLost(network: Network) {
        if (network == current) reset(null)
    }

    private fun reset(network: Network?) {
        current = network
        caps = null
        name = "-"
        blocked = false
        privateDns = false
        revision++
        changed(false)
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        if (network != current) return
        caps = capabilities
        changed(false)
    }

    override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
        if (network != current || this.blocked == blocked) return
        this.blocked = blocked
        revision++
        changed(false)
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        if (network != current) return
        name = properties.interfaceName ?: "-"
        privateDns = properties.isPrivateDnsActive
        revision++
        changed(true)
    }

    fun line(found: Boolean): String? {
        // Wait for the new capabilities to avoid a spurious disconnect on handover.
        if (current != null && caps == null) return null
        if (blocked || current == null) return "N none 0 0 - $revision"
        val online = validated || checkInternet && found
        return "N $kind ${if (metered) 1 else 0} ${if (online) 1 else 0} $name $revision"
    }
}
