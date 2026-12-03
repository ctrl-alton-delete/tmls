package dev.tmls.list

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tmls.core.Core
import dev.tmls.core.ListListener
import dev.tmls.core.Session
import dev.tmls.core.SessionList
import java.io.File

/**
 * The session list (spec LIST-1, LIST-5, HOST-8): `core-ffi`'s [Core] polling every host while
 * the app is in front, its list as Compose state, and network changes turned into a refresh of
 * every host and [onNetworkBack] (the tabs' reattach).
 */
class Monitor(context: Context, configDir: File, private val phone: PhoneHost) {
    val core: Core = Core(configDir.absolutePath)

    /** The list as the core last sent it; updated on the main thread. */
    var list: SessionList by mutableStateOf(core.list())
        private set
    /** When the last listing arrived (ms since boot), for "listed Ns ago"; 0: none yet. */
    var listedAt: Long by mutableStateOf(0L)
        private set
    /** Whether the device has a network that reaches the internet (or a VPN). */
    var networkUp: Boolean by mutableStateOf(true)
        private set

    /** Run on the main thread when a network comes back after none, or the default one changes. */
    var onNetworkBack: () -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private var foreground = false

    private val listener = object : ListListener {
        override fun onList(list: SessionList) {
            main.post {
                this@Monitor.list = list
                if (list.hosts.any { it.listed }) listedAt = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    init {
        core.setFirstHost(phone.alias.takeIf { it.isNotEmpty() })
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var current: Network? = null

                override fun onAvailable(network: Network) {
                    val changed = current != network
                    current = network
                    main.post {
                        networkUp = true
                        if (changed) networkChanged("network available")
                    }
                }

                override fun onLost(network: Network) {
                    if (current == network) current = null
                    main.post { networkUp = current != null }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    // a VPN (Tailscale) coming up changes the default network's capabilities
                    val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val before = lastVpn
                    lastVpn = vpn
                    // the first reading is the state at start, not a change
                    if (before != null && vpn != before) main.post { networkChanged(if (vpn) "VPN up" else "VPN down") }
                }

                private var lastVpn: Boolean? = null
            })
        }.onFailure { Log.w(TAG, "no network callbacks: ${it.message}") }
    }

    private fun networkChanged(why: String) {
        Log.i(TAG, "$why: refreshing every host and reattaching dropped tabs (HOST-8)")
        core.refreshNow()
        onNetworkBack()
    }

    /** The app came to the front or went away: lists every [PERIOD_MS] in front, nothing behind (M4 adds background polling). */
    fun setForeground(front: Boolean) {
        if (front == foreground) return
        foreground = front
        if (front) core.startPolling(listener, PERIOD_MS, TIMEOUT_MS) else core.stopPolling()
    }

    /** LIST-5. */
    fun refresh() = core.refreshNow()

    fun refreshHost(host: String) = core.refreshHost(host)

    /** The hosts or the phone host changed (host editor, phone setup). */
    fun reload() {
        core.setFirstHost(phone.alias.takeIf { it.isNotEmpty() })
        core.reload()
    }

    /** The session [host]:[name] as last listed, if it was. */
    fun session(host: String, name: String): Session? =
        list.top.firstOrNull { it.host == host && it.name == name }
            ?: list.hosts.firstOrNull { it.host == host }?.sessions?.firstOrNull { it.name == name }

    /** Whether [host] answered its last listing (true until it has been listed). */
    fun online(host: String): Boolean = list.hosts.firstOrNull { it.host == host }?.online ?: true

    fun color(host: String): String? = list.hosts.firstOrNull { it.host == host }?.color

    fun setPinned(session: Session, pinned: Boolean) = core.setPinned(session.host, session.name, pinned)

    companion object {
        private const val TAG = "tmls"
        /** LIST-1: every 5 s while visible. */
        const val PERIOD_MS = 5_000UL
        const val TIMEOUT_MS = 15_000UL
    }
}
