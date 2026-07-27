package com.salto.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GestureEngineTest {

    @Test
    fun `standing still with camera noise fires nothing`() {
        val sim = Sim(noise = 0.006f)
        sim.idle(4_000L)
        assertTrue(sim.events.isEmpty(), "expected no false positives, got ${sim.events.map { it.action }}")
        assertTrue(sim.state.tracked)
        assertTrue(sim.state.calibrated)
        assertTrue(sim.state.crouch < 0.3f && sim.state.air < 0.3f)
    }

    @Test
    fun `a jump is detected`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        sim.perform(PlayerAction.JUMP)
        assertEquals(1, sim.eventsOf(PlayerAction.JUMP).size, "events: ${sim.events.map { it.action }}")
        assertTrue(sim.eventsOf(PlayerAction.DUCK).isEmpty(), "a jump must not read as a duck")
    }

    @Test
    fun `a duck is detected and reported as a held pose`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        var maxCrouch = 0f
        sim.advance(MoveScript.durationMs(PlayerAction.DUCK)) { p ->
            MoveScript.apply(sim.rig, PlayerAction.DUCK, p)
            maxCrouch = maxOf(maxCrouch, sim.state.crouch)
        }
        assertEquals(1, sim.eventsOf(PlayerAction.DUCK).size, "events: ${sim.events.map { it.action }}")
        assertTrue(maxCrouch > 0.6f, "crouch state peaked at $maxCrouch")
        assertTrue(sim.eventsOf(PlayerAction.JUMP).isEmpty(), "a duck must not read as a jump")
    }

    @Test
    fun `dodging left and right is detected with the right side`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        sim.perform(PlayerAction.DODGE_LEFT)
        sim.idle(600L)
        sim.perform(PlayerAction.DODGE_RIGHT)
        assertEquals(1, sim.eventsOf(PlayerAction.DODGE_LEFT).size, "events: ${sim.events.map { it.action }}")
        assertEquals(1, sim.eventsOf(PlayerAction.DODGE_RIGHT).size, "events: ${sim.events.map { it.action }}")
        assertTrue(
            sim.eventsOf(PlayerAction.DODGE_LEFT).first().timestampMs <
                sim.eventsOf(PlayerAction.DODGE_RIGHT).first().timestampMs,
        )
    }

    @Test
    fun `punches are detected per arm`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        sim.perform(PlayerAction.PUNCH_RIGHT)
        sim.idle(500L)
        sim.perform(PlayerAction.PUNCH_LEFT)
        assertEquals(1, sim.eventsOf(PlayerAction.PUNCH_RIGHT).size, "events: ${sim.events.map { it.action }}")
        assertEquals(1, sim.eventsOf(PlayerAction.PUNCH_LEFT).size, "events: ${sim.events.map { it.action }}")
    }

    @Test
    fun `standing on one leg is detected`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        var sawOneLeg = false
        sim.advance(MoveScript.durationMs(PlayerAction.ONE_LEG)) { p ->
            MoveScript.apply(sim.rig, PlayerAction.ONE_LEG, p)
            if (sim.state.isOnOneLeg) sawOneLeg = true
        }
        assertEquals(1, sim.eventsOf(PlayerAction.ONE_LEG).size, "events: ${sim.events.map { it.action }}")
        assertTrue(sawOneLeg, "body state never reported one leg")
    }

    @Test
    fun `hands up is the menu gesture and does not fire punches`() {
        val sim = Sim(noise = 0.003f)
        sim.idle()
        sim.clear()
        sim.perform(PlayerAction.HANDS_UP)
        assertEquals(1, sim.eventsOf(PlayerAction.HANDS_UP).size, "events: ${sim.events.map { it.action }}")
        assertTrue(sim.events.none { it.action.isPunch }, "hands up leaked punches: ${sim.events.map { it.action }}")
    }

    @Test
    fun `losing the body stops reporting and recovers afterwards`() {
        val sim = Sim()
        sim.idle()
        assertTrue(sim.state.tracked)
        // Body walks out of frame.
        sim.rig.visibility = 0.05f
        sim.advance(1_500L) { sim.rig.visibility = 0.05f }
        assertTrue(!sim.state.tracked, "engine should report tracking lost")
        sim.rig.visibility = 1f
        sim.idle(900L)
        assertTrue(sim.state.tracked && sim.state.calibrated, "engine should recover after re-entering frame")
    }

    @Test
    fun `thresholds scale with distance from the camera`() {
        // A player twice as far away produces a body half the size; the same move must still fire.
        val engine = GestureEngine()
        val rig = PoseRig()
        var ts = 1_000L
        val events = ArrayList<ActionEvent>()
        fun frame(scale: Float, animate: (Float) -> Unit, durationMs: Long) {
            val start = ts
            while (ts <= start + durationMs) {
                rig.reset()
                animate(if (durationMs == 0L) 1f else (ts - start).toFloat() / durationMs)
                events += engine.update(shrink(rig.snapshot(ts), scale)).events
                ts += 33L
            }
        }
        frame(0.5f, {}, 800L)
        events.clear()
        frame(0.5f, { p -> MoveScript.apply(rig, PlayerAction.JUMP, p) }, MoveScript.durationMs(PlayerAction.JUMP))
        assertEquals(1, events.count { it.action == PlayerAction.JUMP }, "far-away jump missed: ${events.map { it.action }}")
    }

    /** Scales a body towards the centre of the frame, as if the player stepped back. */
    private fun shrink(s: PoseSnapshot, scale: Float): PoseSnapshot {
        val xy = FloatArray(Lm.COUNT * 2)
        for (i in 0 until Lm.COUNT) {
            xy[i * 2] = 0.5f + (s.x(i) - 0.5f) * scale
            xy[i * 2 + 1] = 0.5f + (s.y(i) - 0.5f) * scale
        }
        return PoseSnapshot(s.timestampMs, xy, s.vis.copyOf())
    }
}
