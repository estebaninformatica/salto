package com.salto.phone

import android.util.Log
import com.salto.core.PairingCode
import com.salto.core.Wire
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Finds the TV by shouting on the local network.
 *
 * The app also looks it up over mDNS, but plenty of home routers and TV boxes quietly drop
 * multicast, and then the tidy way finds nothing at all. A UDP broadcast gets through those
 * networks. It is also how the phone learns which ports the TV actually got: a Chromecast-based TV
 * already occupies 8443, so Salto has to move, and a hardcoded port on this side would just fail.
 */
class LanDiscovery {

    data class Found(
        val host: String,
        val wsPort: Int,
        val webPort: Int,
        val httpPort: Int,
        val code: String?,
        val name: String?,
    )

    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var searching = false

    fun search(timeoutMs: Long = 5_000L, onFound: (Found) -> Unit) {
        if (searching) return
        searching = true
        Thread({ run(timeoutMs, onFound) }, "salto-lan-search").apply { isDaemon = true }.start()
    }

    private fun run(timeoutMs: Long, onFound: (Found) -> Unit) {
        val seen = HashSet<String>()
        try {
            val udp = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 700
                bind(java.net.InetSocketAddress(0))
            }
            socket = udp
            val ask = Wire.DISCOVERY_ASK.toByteArray()
            val deadline = System.currentTimeMillis() + timeoutMs
            var nextShout = 0L

            while (searching && System.currentTimeMillis() < deadline) {
                if (System.currentTimeMillis() >= nextShout) {
                    nextShout = System.currentTimeMillis() + 900L
                    for (target in broadcastTargets()) {
                        runCatching {
                            udp.send(DatagramPacket(ask, ask.size, target, Wire.DISCOVERY_PORT))
                        }
                    }
                }
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    udp.receive(packet)
                } catch (_: Exception) {
                    continue // socket timeout: shout again
                }
                val host = packet.address?.hostAddress ?: continue
                val body = runCatching {
                    JSONObject(String(packet.data, 0, packet.length).trim())
                }.getOrNull() ?: continue
                if (body.optString("t") != Wire.DISCOVERY_REPLY) continue
                if (!seen.add(host)) continue

                val found = Found(
                    host = host,
                    wsPort = body.optInt("ws", Wire.DEFAULT_PORT),
                    webPort = body.optInt("web", Wire.WEB_PORT),
                    httpPort = body.optInt("http", Wire.HTTP_PORT),
                    code = body.optString("code").ifBlank { null }?.let { PairingCode.normalize(it) },
                    name = body.optString("name").ifBlank { null },
                )
                Log.i(TAG, "encontré una tele: $found")
                onFound(found)
            }
        } catch (e: Exception) {
            Log.w(TAG, "no pude buscar por broadcast", e)
        } finally {
            runCatching { socket?.close() }
            socket = null
            searching = false
        }
    }

    /** 255.255.255.255 plus the per-interface broadcast, which some networks require. */
    private fun broadcastTargets(): List<InetAddress> {
        val targets = ArrayList<InetAddress>(4)
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in nif.interfaceAddresses) {
                    val broadcast = address.broadcast
                    if (broadcast is Inet4Address) targets.add(broadcast)
                }
            }
        }
        return targets
    }

    fun stop() {
        searching = false
        runCatching { socket?.close() }
        socket = null
    }

    private companion object {
        const val TAG = "SaltoLan"
    }
}
