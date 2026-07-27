package com.salto.tv

import android.util.Log
import com.salto.core.Wire
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Answers "is there a Salto TV around?" shouted over UDP broadcast.
 *
 * mDNS is the tidy way to do this and the TV still publishes there, but plenty of home routers and
 * TV boxes drop multicast, and then the phone finds nothing. A broadcast on a fixed port gets
 * through those networks, and it is how the phone learns the ports too — which matters because the
 * TV cannot always get the port it wants (Chromecast devices already sit on 8443).
 */
class DiscoveryResponder(
    private val code: String,
    private val tvName: String,
    private val ports: () -> Triple<Int, Int, Int>,
) {
    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    var lastAskFrom: String? = null
        private set

    fun start() {
        if (socket != null) return
        Thread({ loop() }, "salto-discovery").apply { isDaemon = true }.start()
    }

    private fun loop() {
        try {
            val bound = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Wire.DISCOVERY_PORT))
            }
            socket = bound
            Log.i(TAG, "discovery listening on UDP ${Wire.DISCOVERY_PORT}")
            val buffer = ByteArray(256)
            while (!bound.isClosed) {
                val packet = DatagramPacket(buffer, buffer.size)
                bound.receive(packet)
                val text = String(packet.data, 0, packet.length).trim()
                if (!text.startsWith(Wire.DISCOVERY_ASK)) continue
                lastAskFrom = packet.address?.hostAddress
                val (ws, web, http) = ports()
                val reply = JSONObject()
                    .put("t", Wire.DISCOVERY_REPLY)
                    .put("code", code)
                    .put("name", tvName)
                    .put("ws", ws)
                    .put("web", web)
                    .put("http", http)
                    .toString()
                    .toByteArray()
                bound.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                Log.i(TAG, "answered ${packet.address?.hostAddress}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "discovery stopped", e)
        }
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private companion object {
        const val TAG = "SaltoDiscovery"
    }
}
