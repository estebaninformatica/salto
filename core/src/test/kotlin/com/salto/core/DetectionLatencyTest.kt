package com.salto.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * How early or late each move is reported relative to the moment the player *lands* it. The game
 * shifts its judgement window by [GameConfig.judgeOffsetMs] to cancel this out, so timing the
 * move to the obstacle actually earns a PERFECT.
 */
class DetectionLatencyTest {

    private fun offsetFor(action: PlayerAction, peakAtMs: Long = 4_000L): Long? {
        val engine = GestureEngine()
        val rig = PoseRig()
        val duration = MoveScript.durationMs(action)
        val startAt = peakAtMs - (duration * MoveScript.peakFraction(action)).toLong()
        var ts = 0L
        var fired: Long? = null
        while (ts < peakAtMs + duration) {
            rig.reset()
            if (ts in startAt..(startAt + duration)) {
                MoveScript.apply(rig, action, (ts - startAt).toFloat() / duration)
            }
            val events = engine.update(rig.snapshot(ts, 0.002f)).events
            if (fired == null) events.firstOrNull { it.action == action }?.let { fired = it.timestampMs }
            ts += 33L
        }
        return fired?.minus(peakAtMs)
    }

    @Test
    fun `every move is reported close to when it lands`() {
        val offsets = PlayerAction.entries.associateWith { offsetFor(it) }
        for ((action, offset) in offsets) {
            println("latency: $action -> ${offset}ms")
        }
        val missing = offsets.filterValues { it == null }.keys
        assertTrue(missing.isEmpty(), "these moves were never detected: $missing")

        val gameplay = offsets.filterKeys { it != PlayerAction.HANDS_UP }.mapValues { it.value!! }
        for ((action, offset) in gameplay) {
            val corrected = offset - GameConfig().judgeOffsetMs
            assertTrue(
                abs(corrected) <= GameConfig().perfectWindowMs,
                "$action lands ${offset}ms from the beat (${corrected}ms after correction), " +
                    "outside the perfect window",
            )
        }
    }
}
