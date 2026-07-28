package com.salto.tv

import android.os.SystemClock
import android.util.Log
import com.salto.core.ActionEvent
import com.salto.core.ActionMsg
import com.salto.core.BodyState
import com.salto.core.Bye
import com.salto.core.Hello
import com.salto.core.Msg
import com.salto.core.PairingCode
import com.salto.core.Ping
import com.salto.core.Pong
import com.salto.core.PoseMsg
import com.salto.core.PoseSnapshot
import com.salto.core.Reject
import com.salto.core.Welcome
import com.salto.core.Wire
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.UUID

/** What the phone did, as far as the TV is concerned. */
sealed interface LinkEvent {
    data class Paired(val device: String, val player: String = "") : LinkEvent
    data class Dropped(val reason: String) : LinkEvent
    data class WrongCode(val tried: String) : LinkEvent
    data class Action(val event: ActionEvent) : LinkEvent
    /** [body] is null when the client only ships landmarks and the TV must detect the moves. */
    data class Pose(val snapshot: PoseSnapshot, val body: BodyState?) : LinkEvent
    data class Camera(val jpeg: ByteArray) : LinkEvent
}

/**
 * The TV is the server: it owns the game, shows the pairing code and waits for a phone to stream
 * body tracking into it.
 *
 * Incoming moves are re-stamped with the TV's own clock on arrival. The phone's clock has a
 * different epoch and no useful relation to ours, and on a LAN the hop costs a handful of
 * milliseconds — far less than the tracking latency the game already compensates for.
 */
class GameServer(
    port: Int,
    private val code: String,
    private val tvName: String,
    private val onEvent: (LinkEvent) -> Unit,
) : WebSocketServer(InetSocketAddress(port)) {

    @Volatile
    private var phone: WebSocket? = null

    val boundPort: Int = port
    val isPhoneConnected: Boolean get() = phone?.isOpen == true

    init {
        isReuseAddr = true
        isTcpNoDelay = true
        connectionLostTimeout = 20
    }

    override fun onStart() {
        Log.i(TAG, "listening on port $boundPort with code $code")
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        Log.i(TAG, "socket open from ${conn.remoteSocketAddress}, waiting for hello")
    }

    override fun onMessage(conn: WebSocket, message: String) {
        when (val msg = Wire.decodeOrNull(message)) {
            is Hello -> handleHello(conn, msg)
            is PoseMsg -> if (conn == phone) {
                val incoming = msg.snapshot()
                val stamped = PoseSnapshot(SystemClock.elapsedRealtime(), incoming.xy, incoming.vis)
                onEvent(LinkEvent.Pose(stamped, msg.st?.body()))
            }
            is ActionMsg -> if (conn == phone) {
                onEvent(LinkEvent.Action(ActionEvent(msg.a, SystemClock.elapsedRealtime(), msg.s)))
            }
            is Ping -> conn.trySend(Pong(msg.ts))
            is Pong -> Unit
            is Bye -> conn.close(1000, "chau")
            null -> Log.w(TAG, "ignoring unreadable message (${message.take(60)})")
            else -> Unit
        }
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        if (conn != phone) return
        val bytes = ByteArray(message.remaining())
        message.get(bytes)
        onEvent(LinkEvent.Camera(bytes))
    }

    override fun onClose(conn: WebSocket, cCode: Int, reason: String, remote: Boolean) {
        if (conn == phone) {
            phone = null
            onEvent(LinkEvent.Dropped(reason.ifBlank { "se cortó la conexión" }))
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "socket error", ex)
    }

    private fun handleHello(conn: WebSocket, hello: Hello) {
        if (!PairingCode.matches(code, hello.code)) {
            conn.trySend(Reject("Código incorrecto"))
            onEvent(LinkEvent.WrongCode(hello.code))
            conn.close(1008, "codigo")
            return
        }
        val current = phone
        if (current != null && current.isOpen && current != conn) {
            conn.trySend(Reject("Ya hay un celular conectado"))
            conn.close(1008, "ocupado")
            return
        }
        phone = conn
        conn.trySend(Welcome(UUID.randomUUID().toString().take(8), tvName))
        onEvent(LinkEvent.Paired(hello.device, hello.player))
    }

    /** Fire-and-forget send to the paired phone. */
    fun send(msg: Msg) {
        phone?.trySend(msg)
    }

    private fun WebSocket.trySend(msg: Msg) {
        try {
            if (isOpen) send(Wire.encode(msg))
        } catch (e: Exception) {
            Log.w(TAG, "send failed", e)
        }
    }

    fun shutdown() {
        try {
            phone?.close(1001, "la tele se apagó")
            stop(300)
        } catch (e: Exception) {
            Log.w(TAG, "shutdown", e)
        }
    }

    companion object {
        private const val TAG = "SaltoServer"

        /** First free port at or after [preferred], so a stale socket never bricks the app. */
        fun freePort(preferred: Int): Int {
            for (candidate in preferred until preferred + 12) {
                try {
                    ServerSocket(candidate).use { return candidate }
                } catch (_: Exception) {
                    // in use, try the next one
                }
            }
            return preferred
        }
    }
}
