package com.salto.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolTest {

    private fun roundTrip(msg: Msg): Msg = Wire.decode(Wire.encode(msg))

    @Test
    fun `every message survives a round trip`() {
        val messages = listOf(
            Hello("AB12", "Pixel"),
            Welcome("s1", "Salón"),
            Reject("codigo incorrecto"),
            ActionMsg(1234L, PlayerAction.PUNCH_LEFT, 1.4f),
            StateMsg("playing", "ARCADE", 900, 4, 2, 3, 4200),
            FeedbackMsg(FeedbackMsg.PERFECT, "PERFECTO", 200, 5),
            Ping(99L),
            Pong(99L),
            Bye("cerrado"),
        )
        for (msg in messages) assertEquals(msg, roundTrip(msg), "failed for $msg")
    }

    @Test
    fun `pose frames survive a round trip with usable precision`() {
        val rig = PoseRig().apply { crouch = 0.7f; lean = -0.4f }
        val snap = rig.snapshot(4242L)
        val body = BodyState(tracked = true, calibrated = true, leanX = -0.4f, crouch = 0.7f)
        val decoded = roundTrip(PoseMsg.of(snap, body)) as PoseMsg

        assertEquals(4242L, decoded.ts)
        val back = decoded.snapshot()
        for (i in 0 until Lm.COUNT) {
            assertTrue(abs(back.x(i) - snap.x(i)) < 0.002f, "landmark $i x drifted")
            assertTrue(abs(back.y(i) - snap.y(i)) < 0.002f, "landmark $i y drifted")
        }
        val backBody = decoded.st!!.body()
        assertTrue(abs(backBody.crouch - 0.7f) < 0.01f)
        assertTrue(abs(backBody.leanX + 0.4f) < 0.01f)
        assertTrue(backBody.tracked)
    }

    @Test
    fun `a pose frame stays small enough to stream`() {
        val json = Wire.encode(PoseMsg.of(PoseRig().snapshot(1L), BodyState(tracked = true)))
        assertTrue(json.length < 1300, "pose frame is ${json.length} bytes, too fat for 30 fps")
    }

    @Test
    fun `garbage does not crash the decoder`() {
        assertNull(Wire.decodeOrNull("not json at all"))
        assertNull(Wire.decodeOrNull("""{"t":"desconocido","x":1}"""))
        assertNull(Wire.decodeOrNull(""))
    }

    @Test
    fun `unknown fields from a newer client are ignored`() {
        val msg = Wire.decodeOrNull("""{"t":"hello","code":"AB12","device":"x","protocol":3,"futuro":42}""")
        assertEquals(Hello("AB12", "x", 3), msg)
    }

    @Test
    fun `pairing codes are unambiguous and comparison is forgiving`() {
        repeat(200) {
            val code = PairingCode.generate()
            assertEquals(PairingCode.LENGTH, code.length)
            assertTrue(code.none { it in "01OIS5" }, "ambiguous character in $code")
        }
        assertTrue(PairingCode.matches("AB12", " ab12 "))
        assertTrue(PairingCode.matches("AB12", "ab-12"))
        assertTrue(!PairingCode.matches("AB12", "AB13"))
        assertTrue(!PairingCode.matches("", ""))
    }

    @Test
    fun `cue tracks serialize for storage and shipping`() {
        val track = CueTrack.fromBeats(
            id = "demo",
            title = "Rutina demo",
            bpm = 100,
            pattern = listOf(ObstacleKind.LOW_BAR, ObstacleKind.HIGH_BAR, ObstacleKind.CRATE),
            beats = 8,
            youtubeId = "dQw4w9WgXcQ",
        )
        val back = CueTrack.parse(CueTrack.json.encodeToString(CueTrack.serializer(), track))
        assertEquals(track.copy(cues = track.cues.sortedBy { it.atMs }), back)
        assertEquals(8, back.cues.size)
        assertEquals("dQw4w9WgXcQ", back.youtubeId)
        assertTrue(back.cues.zipWithNext().all { (a, b) -> a.atMs < b.atMs }, "cues must be ordered")
    }
}
