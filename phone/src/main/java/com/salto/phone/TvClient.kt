package com.salto.phone

import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.salto.core.ActionEvent
import com.salto.core.ActionMsg
import com.salto.core.BodyState
import com.salto.core.Bye
import com.salto.core.FeedbackMsg
import com.salto.core.Hello
import com.salto.core.Msg
import com.salto.core.Ping
import com.salto.core.Pong
import com.salto.core.PoseMsg
import com.salto.core.PoseSnapshot
import com.salto.core.Reject
import com.salto.core.StateMsg
import com.salto.core.Welcome
import com.salto.core.Wire
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/**
 * The phone's link to the TV: opens the WebSocket, says hello with the pairing code and then
 * streams body tracking. Moves are sent the instant they are detected; pose frames are throttled,
 * since they only feed the avatar and the held-pose checks.
 */
class TvClient(private val onEvent: (Event) -> Unit) {

    sealed interface Event {
        data class Connecting(val target: String) : Event
        data class Connected(val tv: String) : Event
        data class Rejected(val reason: String) : Event
        data class Closed(val reason: String) : Event
        data class State(val msg: StateMsg) : Event
        data class Feedback(val msg: FeedbackMsg) : Event
    }

    private val http = OkHttpClient.Builder()
        .pingInterval(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    var isPaired: Boolean = false
        private set

    @Volatile
    var target: String = ""
        private set

    private var lastPoseMs = 0L

    fun connect(host: String, port: Int, code: String) {
        close("cambio de tele")
        target = "$host:$port"
        onEvent(Event.Connecting(target))
        val request = Request.Builder().url("ws://$host:$port/").build()
        socket = http.newWebSocket(request, Listener(code))
    }

    fun close(reason: String = "chau") {
        val current = socket ?: return
        socket = null
        isPaired = false
        try {
            current.send(Wire.encode(Bye(reason)))
            current.close(1000, reason)
        } catch (e: Exception) {
            Log.w(TAG, "close", e)
        }
    }

    fun sendPose(snapshot: PoseSnapshot, body: BodyState, minIntervalMs: Long = 45L) {
        if (!isPaired) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPoseMs < minIntervalMs) return
        lastPoseMs = now
        send(PoseMsg.of(snapshot, body))
    }

    fun sendAction(event: ActionEvent) {
        if (!isPaired) return
        send(ActionMsg(event.timestampMs, event.action, event.strength))
    }

    fun sendPreview(jpeg: ByteArray) {
        if (!isPaired) return
        try {
            socket?.send(jpeg.toByteString())
        } catch (e: Exception) {
            Log.w(TAG, "preview send failed", e)
        }
    }

    private fun send(msg: Msg) {
        try {
            socket?.send(Wire.encode(msg))
        } catch (e: Exception) {
            Log.w(TAG, "send failed", e)
        }
    }

    private inner class Listener(private val code: String) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(Wire.encode(Hello(code, Build.MODEL ?: "celular")))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            when (val msg = Wire.decodeOrNull(text)) {
                is Welcome -> {
                    isPaired = true
                    onEvent(Event.Connected(msg.tv))
                }
                is Reject -> {
                    isPaired = false
                    onEvent(Event.Rejected(msg.reason))
                    webSocket.close(1000, "rechazado")
                }
                is StateMsg -> onEvent(Event.State(msg))
                is FeedbackMsg -> onEvent(Event.Feedback(msg))
                is Ping -> webSocket.send(Wire.encode(Pong(msg.ts)))
                else -> Unit
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = Unit

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket == socket) {
                isPaired = false
                socket = null
            }
            onEvent(Event.Closed(reason.ifBlank { "se cerró la conexión" }))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket == socket) {
                isPaired = false
                socket = null
            }
            Log.w(TAG, "link failed", t)
            onEvent(Event.Closed(t.message ?: "no pude conectarme"))
        }
    }

    private companion object {
        const val TAG = "SaltoClient"
    }
}
