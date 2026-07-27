package com.salto.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The full chain the product runs on, minus the sockets: a body moving in front of the camera ->
 * gesture engine on the phone -> JSON over the wire -> game engine on the TV.
 */
class EndToEndTest {

    private class Link {
        val phoneGestures = GestureEngine()
        val game = GameEngine(ProceduralSource(seed = 21L))
        val player = VirtualPlayer(skill = 1f)
        var bytes = 0L
        var poseFrames = 0
        var lastBody = BodyState()

        /** One camera frame: detect, serialize, ship, apply. */
        fun frame(nowMs: Long) {
            val snap = player.snapshotFor(nowMs, game.obstacles)
            val result = phoneGestures.update(snap)

            for (event in result.events) {
                val wire = Wire.encode(ActionMsg(event.timestampMs, event.action, event.strength))
                bytes += wire.length
                val decoded = Wire.decode(wire) as ActionMsg
                game.submit(decoded.event())
            }
            // Pose frames are throttled on the phone; the TV uses them for held poses and drawing.
            if (poseFrames % 2 == 0) {
                val wire = Wire.encode(PoseMsg.of(snap, result.state))
                bytes += wire.length
                val decoded = Wire.decode(wire) as PoseMsg
                lastBody = decoded.st!!.body()
            }
            poseFrames++
            game.tick(nowMs, lastBody)
        }
    }

    @Test
    fun `a virtual player clears the game through the real pipeline`() {
        val link = Link()
        link.game.start(0L)
        var t = 0L
        // Warm-up so the gesture engine learns the neutral pose before the first obstacle.
        while (t < 600L) {
            link.phoneGestures.update(PoseRig().snapshot(t))
            t += 33L
        }
        while (t < 70_000L && link.game.phase == GamePhase.RUNNING) {
            link.frame(t)
            t += 33L // ~30 fps, what a mid-range phone actually delivers
        }

        val stats = link.game.stats
        println(
            "e2e: score=${link.game.score} level=${link.game.level} lives=${link.game.lives} " +
                "perfect=${stats.perfect} good=${stats.good} missed=${stats.missed} " +
                "bestCombo=${stats.bestCombo} kb=${link.bytes / 1024}",
        )

        assertTrue(stats.total > 15, "not enough obstacles were played: ${stats.total}")
        assertTrue(stats.accuracy > 0.8f, "pipeline accuracy too low: ${stats.accuracy} ($stats)")
        assertTrue(link.game.score > 3_000, "score too low: ${link.game.score}")
        assertTrue(link.game.level >= 3, "should have levelled up, got ${link.game.level}")
    }

    @Test
    fun `bandwidth stays reasonable at thirty frames per second`() {
        val link = Link()
        link.game.start(0L)
        var t = 0L
        while (t < 10_000L && link.game.phase == GamePhase.RUNNING) {
            link.frame(t)
            t += 33L
        }
        val kbPerSecond = link.bytes / 1024.0 / 10.0
        println("wire: ${"%.1f".format(kbPerSecond)} kB/s of tracking data")
        assertTrue(kbPerSecond < 30.0, "tracking stream is too heavy: $kbPerSecond kB/s")
    }

    @Test
    fun `a routine drives the same pipeline from a cue list`() {
        val track = CueTrack.fromBeats(
            id = "rutina-demo",
            title = "Rutina demo",
            bpm = 96,
            pattern = listOf(
                ObstacleKind.LOW_BAR,
                ObstacleKind.HIGH_BAR,
                ObstacleKind.CRATE,
                ObstacleKind.WALL_LEFT,
                ObstacleKind.LASER,
            ),
            beats = 12,
        )
        val link = Link()
        link.game.setSource(CueTrackSource(track))
        link.game.start(0L)
        var t = 0L
        while (t < 600L) {
            link.phoneGestures.update(PoseRig().snapshot(t))
            t += 33L
        }
        while (t < track.durationMs + 4_000L && link.game.phase == GamePhase.RUNNING) {
            link.frame(t)
            t += 33L
        }
        println("routine: ${link.game.stats}")
        assertEquals(GamePhase.OVER, link.game.phase, "the routine should end by itself")
        assertTrue(link.game.stats.total >= 10, "expected the whole cue list, got ${link.game.stats}")
        assertTrue(link.game.stats.accuracy > 0.8f, "routine accuracy too low: ${link.game.stats}")
    }
}
