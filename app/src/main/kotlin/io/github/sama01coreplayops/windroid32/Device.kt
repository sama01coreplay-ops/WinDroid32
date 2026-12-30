package io.github.sama01coreplayops.windroid32

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Handler
import java.util.TimeZone

/**
 * What Windows cannot learn from Android by itself, as lines for the kernel (kernel/src/win32k/host.cpp). `tell` gets
 * each of them when it changes, and all of them after start().
 *
 * `B percent plugged charging`: the battery; percent is -1 on a device without one.
 * `N kind metered validated interface change`: the default network. kind is none, wifi, cell, eth or other, and none too while
 * Android lets this app into no network (data saver, a firewall, a VPN that must be on); validated is 1
 * if the internet is behind it, by Android's word or by [Internet]'s; interface is its name or -. The kernel reads the
 * addresses itself; change is another number whenever they may be others.
 * `Z zone`: the time zone, as Europe/Berlin. The same line again after the clock was set.
 */
class Device(private val context: Context, private val main: Handler, private val tell: (String) -> Unit) {
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private var battery = ""

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) battery(intent) else zone()
        }
    }

    private var said = ""
    private val networks = DefaultNetwork(::networkChanged)
    private val internet = Internet(main, ::sayNetwork)
    private var listening = false

    private fun networkChanged(linksChanged: Boolean) {
        if (!listening) return
        internet.doubt(networks.current.takeIf { networks.checkInternet })
        if (linksChanged) internet.again()
        sayNetwork()
    }

    private fun sayNetwork() {
        val line = networks.line(internet.found) ?: return
        if (line != said) tell(line)
        said = line
    }

    fun start() {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED)
        filter.addAction(Intent.ACTION_TIME_CHANGED)
        // The battery's is sticky: it is there at once.
        context.registerReceiver(broadcasts, filter, null, main)?.let(::battery)
        zone()
        listening = true
        if (network.activeNetwork == null) sayNetwork()
        network.registerDefaultNetworkCallback(networks, main)
    }

    fun stop() {
        context.unregisterReceiver(broadcasts)
        network.unregisterNetworkCallback(networks)
        listening = false
        internet.doubt(null)
    }

    /** Whether the screen of Windows is to be seen. */
    fun seen(yes: Boolean) = internet.seen(yes)

    private fun battery(intent: Intent) {
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0)
        val present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) && scale > 0
        val percent = if (present) intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale else -1
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_CHARGING
        val line = "B $percent ${bit(plugged)} ${bit(charging)}"
        // Android tells of each change of the voltage, too.
        if (line != battery) tell(line)
        battery = line
    }

    private fun zone() {
        // The default of a running process may be the old one.
        TimeZone.setDefault(null)
        tell("Z ${TimeZone.getDefault().id}")
    }

    private fun bit(yes: Boolean) = if (yes) 1 else 0
}
