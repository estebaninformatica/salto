package com.salto.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.salto.core.Msg
import com.salto.core.PairingCode
import com.salto.core.Wire
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * Everything the TV listens on, owned by the process instead of by the Activity.
 *
 * Android recreates activities freely (a resolution change on an HDMI input is enough). When the
 * servers belonged to the Activity, a recreate started a second set while the first still held the
 * ports, so the app drifted to 8444, 8445… and whatever the QR had said a minute ago was stale.
 * Here they are started once and kept.
 *
 * Four doors, on purpose:
 *  - [GameServer]      ws://  for the native app
 *  - [BrowserServer]   https+wss for the browser client (needs TLS to get the camera)
 *  - [HttpGateway]     plain http, the QR target: no warning, proves reachability
 *  - [DiscoveryResponder] UDP broadcast, for networks where mDNS is filtered
 */
object NetLink {

    data class Port(val wanted: Int, val bound: Int, val listening: Boolean) {
        val moved: Boolean get() = bound != wanted
    }

    data class Status(
        val ws: Port = Port(Wire.DEFAULT_PORT, 0, false),
        val web: Port = Port(Wire.WEB_PORT, 0, false),
        val http: Port = Port(Wire.HTTP_PORT, 0, false),
        val addresses: List<String> = emptyList(),
        val discovery: Boolean = false,
        val mdns: Boolean = false,
        val gatewayVisited: Boolean = false,
        val lastAskFrom: String? = null,
    ) {
        val allUp: Boolean get() = ws.listening && web.listening && http.listening
    }

    /** Stable for the life of the process, so the code on screen never changes under the player. */
    val code: String = PairingCode.generate()

    @Volatile
    var status = Status()
        private set

    @Volatile
    private var listener: ((LinkEvent) -> Unit)? = null

    private var game: GameServer? = null
    private var web: BrowserServer? = null
    private var gateway: HttpGateway? = null
    private var discovery: DiscoveryResponder? = null
    private var nsd: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var started = false

    fun listen(callback: ((LinkEvent) -> Unit)?) {
        listener = callback
    }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        val name = Build.MODEL ?: "Android TV"

        val wsPort = freePort(Wire.DEFAULT_PORT)
        game = runCatching {
            GameServer(wsPort, code, name) { event -> listener?.invoke(event) }.also { it.start() }
        }.onFailure { Log.e(TAG, "no pude abrir el puerto del juego", it) }.getOrNull()

        val webPort = freePort(Wire.WEB_PORT)
        web = runCatching {
            BrowserServer(webPort, app.assets, code, name) { event -> listener?.invoke(event) }
                .also { it.start(SOCKET_TIMEOUT_MS, false) }
        }.onFailure { Log.e(TAG, "no pude abrir el puerto del cliente web", it) }.getOrNull()

        val httpPort = freePort(Wire.HTTP_PORT)
        gateway = runCatching {
            HttpGateway(httpPort, code, ::secureUrl, name) {
                status = status.copy(gatewayVisited = true)
            }.also { it.start(SOCKET_TIMEOUT_MS, false) }
        }.onFailure { Log.e(TAG, "no pude abrir el puerto de la puerta de entrada", it) }.getOrNull()

        discovery = DiscoveryResponder(code, name) {
            Triple(status.ws.bound, status.web.bound, status.http.bound)
        }.also { it.start() }

        status = Status(
            ws = Port(Wire.DEFAULT_PORT, wsPort, false),
            web = Port(Wire.WEB_PORT, webPort, false),
            http = Port(Wire.HTTP_PORT, httpPort, false),
            addresses = localAddresses(app),
            discovery = true,
        )
        registerMdns(app, name, wsPort)

        // Prove each port is really accepting connections instead of assuming it.
        Thread({ probeAll() }, "salto-selftest").apply { isDaemon = true }.start()
        Log.i(TAG, "servidores: ws=$wsPort web=$webPort http=$httpPort ips=${status.addresses}")
    }

    private fun probeAll() {
        repeat(3) { attempt ->
            Thread.sleep(if (attempt == 0) 400L else 1200L)
            status = status.copy(
                ws = status.ws.copy(listening = probe(status.ws.bound)),
                web = status.web.copy(listening = probe(status.web.bound)),
                http = status.http.copy(listening = probe(status.http.bound)),
                lastAskFrom = discovery?.lastAskFrom,
            )
            if (status.allUp) return
        }
    }

    private fun probe(port: Int): Boolean = port > 0 && runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 700); true }
    }.getOrDefault(false)

    fun refreshStatus() {
        status = status.copy(lastAskFrom = discovery?.lastAskFrom)
    }

    fun send(msg: Msg) {
        game?.send(msg)
        web?.send(msg)
    }

    @Synchronized
    fun stop() {
        listener = null
        runCatching { game?.shutdown() }
        runCatching { web?.shutdown() }
        runCatching { gateway?.stop() }
        runCatching { discovery?.stop() }
        runCatching { registration?.let { nsd?.unregisterService(it) } }
        game = null; web = null; gateway = null; discovery = null; registration = null
        started = false
    }

    // ---------------------------------------------------------------- addresses

    /** What the phone should point at: the QR target, no certificate involved. */
    fun httpUrl(): String {
        val host = status.addresses.firstOrNull() ?: return ""
        return "http://$host:${status.http.bound}/"
    }

    fun secureUrl(): String {
        val host = status.addresses.firstOrNull() ?: return ""
        return "https://$host:${status.web.bound}/?c=$code"
    }

    /**
     * Every IPv4 this TV answers on, Wi-Fi first. A box wired by Ethernet *and* joined to Wi-Fi has
     * two, and showing only one is how a player ends up typing an address the phone cannot reach.
     */
    private fun localAddresses(context: Context): List<String> {
        val found = LinkedHashSet<String>()
        runCatching {
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val ip = wifi?.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                found.add("%d.%d.%d.%d".format(ip and 0xFF, ip shr 8 and 0xFF, ip shr 16 and 0xFF, ip shr 24 and 0xFF))
            }
        }
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        address.hostAddress?.let { found.add(it) }
                    }
                }
            }
        }
        return found.toList()
    }

    private fun registerMdns(context: Context, name: String, port: Int) {
        runCatching {
            val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "Salto $code"
                serviceType = "${Wire.SERVICE_TYPE}."
                setPort(port)
                setAttribute(Wire.ATTR_CODE, code)
                setAttribute(Wire.ATTR_NAME, name)
                setAttribute(Wire.ATTR_PROTOCOL, Wire.PROTOCOL.toString())
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    status = status.copy(mdns = true)
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS no disponible ($errorCode); queda el broadcast UDP")
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsd = manager
            registration = listener
        }.onFailure { Log.w(TAG, "sin mDNS", it) }
    }

    /**
     * First free port at or after [preferred]. Chromecast-based TVs already listen on 8443, so the
     * app has to be able to move — and then say where it went, which is why the port travels in the
     * QR, in the discovery reply and on screen.
     */
    private fun freePort(preferred: Int): Int {
        for (candidate in preferred until preferred + 12) {
            runCatching { ServerSocket(candidate).use { } }.onSuccess { return candidate }
        }
        return preferred
    }

    private const val TAG = "SaltoNet"
    private const val SOCKET_TIMEOUT_MS = 30_000
}
