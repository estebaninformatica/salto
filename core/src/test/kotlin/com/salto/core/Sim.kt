package com.salto.core

import kotlin.random.Random

/** Test harness: drives a [PoseRig] through the [GestureEngine] at a fixed frame rate. */
class Sim(
    val engine: GestureEngine = GestureEngine(),
    private val noise: Float = 0f,
    private val stepMs: Long = 33L,
) {
    val rig = PoseRig()
    var ts = 1_000L
        private set
    val events = ArrayList<ActionEvent>()
    var state = BodyState()
        private set

    private val rng = Random(11)

    fun advance(durationMs: Long, animate: (Float) -> Unit = {}) {
        val start = ts
        val end = ts + durationMs
        while (ts <= end) {
            val p = if (durationMs == 0L) 1f else (ts - start).toFloat() / durationMs
            rig.reset()
            animate(p)
            val result = engine.update(rig.snapshot(ts, noise, rng))
            events += result.events
            state = result.state
            ts += stepMs
        }
    }

    /** Stand still, giving the engine time to learn the neutral pose. */
    fun idle(durationMs: Long = 700L) = advance(durationMs)

    /** Perform a full move animation. */
    fun perform(action: PlayerAction) =
        advance(MoveScript.durationMs(action)) { p -> MoveScript.apply(rig, action, p) }

    fun eventsOf(action: PlayerAction) = events.filter { it.action == action }

    fun clear() = events.clear()
}
