package com.salto.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Phone <-> TV wire protocol.
 *
 * The TV is the WebSocket *server* (it owns the game and shows the pairing code); the phone is
 * the client that streams body tracking into it. Text frames carry these messages as JSON;
 * binary frames carry JPEG camera previews so the TV can show a live thumbnail of the player.
 */
object Wire {
    const val PROTOCOL = 3
    const val DEFAULT_PORT = 8787

    /** HTTPS + WSS port for the browser client the TV hosts itself. */
    const val WEB_PORT = 8443

    /**
     * Plain HTTP door the QR points at. It carries no camera, so it needs no certificate and no
     * warning: if this page opens, the phone can reach the TV and the network is not the problem.
     */
    const val HTTP_PORT = 8080

    /**
     * The phone shouts here and every Salto TV on the segment answers with its address. Broadcast
     * beats mDNS on home routers, which often filter multicast — and it is what the phone uses when
     * discovery by name finds nothing.
     */
    const val DISCOVERY_PORT = 45457
    const val DISCOVERY_ASK = "salto?"
    const val DISCOVERY_REPLY = "salto!"
    const val SERVICE_TYPE = "_saltotv._tcp"
    const val ATTR_CODE = "code"
    const val ATTR_NAME = "name"
    const val ATTR_PROTOCOL = "proto"

    val json = Json {
        classDiscriminator = "t"
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(msg: Msg): String = json.encodeToString(Msg.serializer(), msg)

    fun decode(text: String): Msg = json.decodeFromString(Msg.serializer(), text)

    /** Never throws: a malformed or future message becomes null instead of killing the socket. */
    fun decodeOrNull(text: String): Msg? = runCatching { decode(text) }.getOrNull()
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("t")
sealed interface Msg

// ---------------------------------------------------------------- phone -> TV

/** First message from the phone. The code must match the one the TV is showing. */
@Serializable
@SerialName("hello")
data class Hello(
    val code: String,
    val device: String = "celular",
    val protocol: Int = Wire.PROTOCOL,
    /** What to call this player on the records board. */
    val player: String = "",
) : Msg

/** Body tracking frame: packed landmarks plus the derived body state. */
@Serializable
@SerialName("pose")
data class PoseMsg(
    val ts: Long,
    /** (x, y, visibility) per point. See [PoseCodec]. */
    val lm: List<Float>,
    /** Which landmarks [lm] carries. Null means all 33, in order. */
    val idx: List<Int>? = null,
    val st: StateBlob? = null,
) : Msg {
    fun snapshot(): PoseSnapshot =
        if (idx == null) PoseCodec.unpack(ts, lm) else PoseCodec.unpackSparse(ts, lm, idx)

    companion object {
        fun of(snap: PoseSnapshot, body: BodyState): PoseMsg =
            PoseMsg(snap.timestampMs, PoseCodec.pack(snap), st = StateBlob.of(body))
    }
}

@Serializable
data class StateBlob(
    val lean: Float = 0f,
    val crouch: Float = 0f,
    val air: Float = 0f,
    val leg: Int = 0,
    val rl: Float = 0f,
    val rr: Float = 0f,
    val up: Boolean = false,
    val trk: Boolean = true,
) {
    fun body(): BodyState = BodyState(
        tracked = trk,
        calibrated = true,
        leanX = lean,
        crouch = crouch,
        air = air,
        oneLeg = leg,
        reachLeft = rl,
        reachRight = rr,
        handsUp = up,
    )

    companion object {
        fun of(b: BodyState) = StateBlob(
            lean = b.leanX, crouch = b.crouch, air = b.air, leg = b.oneLeg,
            rl = b.reachLeft, rr = b.reachRight, up = b.handsUp, trk = b.tracked,
        )
    }
}

/** A detected move. Sent the instant it happens so timing stays tight. */
@Serializable
@SerialName("act")
data class ActionMsg(
    val ts: Long,
    val a: PlayerAction,
    val s: Float = 1f,
) : Msg {
    fun event() = ActionEvent(a, ts, s)
}

@Serializable
@SerialName("bye")
data class Bye(val reason: String = "") : Msg

// ---------------------------------------------------------------- TV -> phone

@Serializable
@SerialName("welcome")
data class Welcome(
    val session: String,
    val tv: String = "Android TV",
    val protocol: Int = Wire.PROTOCOL,
) : Msg

@Serializable
@SerialName("reject")
data class Reject(val reason: String) : Msg

/** What the TV is doing right now, mirrored on the phone screen. */
@Serializable
@SerialName("state")
data class StateMsg(
    val screen: String,
    val mode: String = "",
    val score: Int = 0,
    val combo: Int = 0,
    val lives: Int = 0,
    val level: Int = 1,
    val high: Int = 0,
) : Msg

/** Immediate feedback for a move, so the phone can buzz and flash. */
@Serializable
@SerialName("fb")
data class FeedbackMsg(
    val kind: String,
    val text: String = "",
    val points: Int = 0,
    val combo: Int = 0,
) : Msg {
    companion object {
        const val PERFECT = "perfect"
        const val GOOD = "good"
        const val MISS = "miss"
        const val OVER = "over"
        const val START = "start"
        const val LEVEL = "level"
    }
}

@Serializable
@SerialName("ping")
data class Ping(val ts: Long) : Msg

@Serializable
@SerialName("pong")
data class Pong(val ts: Long) : Msg
