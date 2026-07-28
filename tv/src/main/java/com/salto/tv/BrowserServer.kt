package com.salto.tv

import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import com.salto.core.ActionEvent
import com.salto.core.ActionMsg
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
import fi.iki.elonen.NanoWSD
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The no-install path: the phone scans a QR, opens the page this server hosts, and streams body
 * landmarks back over the same TLS connection.
 *
 * The browser is deliberately dumb — it only ships the 33 tracked points. Turning those into
 * moves stays in the shared Kotlin engine on the TV, so there is exactly one implementation of the
 * gameplay rules instead of a Kotlin one and a drifting JavaScript copy.
 */
class BrowserServer(
    port: Int,
    assets: AssetManager,
    private val code: String,
    private val tvName: String,
    private val onEvent: (LinkEvent) -> Unit,
) : WebServer(port, assets) {

    @Volatile
    private var phone: Session? = null

    /**
     * NanoWSD writes frames synchronously on whichever thread calls it, so every outbound message
     * goes through this one thread: it keeps network I/O off the UI thread (Android kills the app
     * for that) and stops two threads from interleaving halves of a frame on the wire.
     */
    private val sender = Executors.newSingleThreadExecutor()

    val isPhoneConnected: Boolean get() = phone?.isOpen == true

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = Session(handshake)

    inner class Session(handshake: IHTTPSession) : WebSocket(handshake) {
        override fun onOpen() {
            Log.i(TAG, "browser socket open")
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            if (phone == this) {
                phone = null
                onEvent(LinkEvent.Dropped(reason?.ifBlank { null } ?: "se cerró el navegador"))
            }
        }

        override fun onMessage(message: WebSocketFrame) {
            if (message.opCode == WebSocketFrame.OpCode.Binary) {
                // Camera preview for the thumbnail on the TV.
                if (this == phone) message.binaryPayload?.let { onEvent(LinkEvent.Camera(it)) }
                return
            }
            handle(this, message.textPayload ?: return)
        }

        override fun onPong(pong: WebSocketFrame?) = Unit

        override fun onException(exception: IOException?) {
            Log.w(TAG, "browser socket error", exception)
        }

        /** Queues a message; never blocks the caller. */
        fun post(msg: Msg) {
            if (sender.isShutdown) return
            sender.execute {
                try {
                    if (isOpen) send(Wire.encode(msg))
                } catch (e: Exception) {
                    Log.w(TAG, "send failed", e)
                }
            }
        }

        /** Says why, then hangs up — both on the sender thread so the order is kept. */
        fun postAndClose(msg: Msg, code: WebSocketFrame.CloseCode, reason: String) {
            if (sender.isShutdown) return
            sender.execute {
                try {
                    if (isOpen) send(Wire.encode(msg))
                    close(code, reason, false)
                } catch (e: Exception) {
                    Log.w(TAG, "close failed", e)
                }
            }
        }
    }

    private fun handle(session: Session, text: String) {
        when (val msg = Wire.decodeOrNull(text)) {
            is Hello -> {
                if (!PairingCode.matches(code, msg.code)) {
                    onEvent(LinkEvent.WrongCode(msg.code))
                    session.postAndClose(
                        Reject("Código incorrecto"),
                        WebSocketFrame.CloseCode.PolicyViolation,
                        "codigo",
                    )
                    return
                }
                val current = phone
                if (current != null && current.isOpen && current != session) {
                    session.postAndClose(
                        Reject("Ya hay un celular conectado"),
                        WebSocketFrame.CloseCode.PolicyViolation,
                        "ocupado",
                    )
                    return
                }
                phone = session
                session.post(Welcome("web-${SystemClock.uptimeMillis().toString(16).takeLast(6)}", tvName))
                onEvent(LinkEvent.Paired(msg.device.ifBlank { "navegador" }, msg.player))
            }
            is PoseMsg -> if (session == phone) {
                val incoming = msg.snapshot()
                val stamped = PoseSnapshot(SystemClock.elapsedRealtime(), incoming.xy, incoming.vis)
                // No body state in the message: the TV runs the gesture engine for this client.
                onEvent(LinkEvent.Pose(stamped, msg.st?.body()))
            }
            is ActionMsg -> if (session == phone) {
                onEvent(LinkEvent.Action(ActionEvent(msg.a, SystemClock.elapsedRealtime(), msg.s)))
            }
            is Ping -> session.post(Pong(msg.ts))
            is Bye -> session.close(WebSocketFrame.CloseCode.NormalClosure, "chau", false)
            null -> Log.w(TAG, "unreadable browser message: ${text.take(60)}")
            else -> Unit
        }
    }

    /** Safe from any thread, including the UI thread. */
    fun send(msg: Msg) {
        phone?.post(msg)
    }

    fun shutdown() {
        val open = phone
        phone = null
        if (open != null) {
            sender.execute {
                try {
                    open.close(WebSocketFrame.CloseCode.GoingAway, "la tele se apagó", false)
                } catch (e: IOException) {
                    Log.w(TAG, "closing browser socket", e)
                }
            }
        }
        sender.shutdown()
        stop()
    }

    private companion object {
        const val TAG = "SaltoBrowser"
    }
}
