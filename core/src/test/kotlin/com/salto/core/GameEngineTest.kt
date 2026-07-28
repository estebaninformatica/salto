package com.salto.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GameEngineTest {

    /** A source that spawns exactly one obstacle, arriving at a known time. */
    private class OneShot(val kind: ObstacleKind, val arriveAtMs: Long) : ObstacleSource {
        private var done = false
        override fun reset() {
            done = false
        }

        override fun poll(nowMs: Long, startMs: Long, level: Int, travelMs: Long): List<Spawn> {
            if (done || nowMs < arriveAtMs - travelMs) return emptyList()
            done = true
            return listOf(Spawn(kind, arriveAtMs))
        }
    }

    @Test
    fun `a move on time scores perfect`() {
        val engine = GameEngine(OneShot(ObstacleKind.LOW_BAR, 5_000L))
        engine.start(0L)
        var t = 0L
        while (t < 4_900L) {
            engine.tick(t); t += 16L
        }
        engine.submit(PlayerAction.JUMP, 5_000L)
        val events = engine.tick(5_000L)
        val cleared = events.filterIsInstance<GameEvent.Cleared>().firstOrNull()
        assertNotNull(cleared, "no obstacle cleared, got $events")
        assertEquals(Rating.PERFECT, cleared.rating)
        assertEquals(1, engine.combo)
        assertTrue(engine.score > 0)
        assertEquals(GameConfig().lives, engine.lives, "clearing an obstacle must not cost a life")
    }

    @Test
    fun `a slightly late move still scores good`() {
        val engine = GameEngine(OneShot(ObstacleKind.LOW_BAR, 5_000L))
        engine.start(0L)
        // Just past the PERFECT window, still comfortably inside GOOD.
        val cfg = GameConfig()
        val late = 5_000L + cfg.judgeOffsetMs + (cfg.perfectWindowMs + cfg.goodWindowMs) / 2
        var t = 0L
        while (t < late) {
            engine.tick(t); t += 16L
        }
        engine.submit(PlayerAction.JUMP, late)
        val cleared = engine.tick(late).filterIsInstance<GameEvent.Cleared>().firstOrNull()
        assertNotNull(cleared)
        assertEquals(Rating.GOOD, cleared.rating)
    }

    @Test
    fun `the wrong move does not clear the obstacle`() {
        val engine = GameEngine(OneShot(ObstacleKind.LOW_BAR, 5_000L))
        engine.start(0L)
        var t = 0L
        while (t < 4_990L) {
            engine.tick(t); t += 16L
        }
        engine.submit(PlayerAction.PUNCH_LEFT, 5_000L)
        val events = engine.tick(5_000L)
        assertTrue(events.any { it is GameEvent.Whiff }, "expected a whiff, got $events")
        assertTrue(events.none { it is GameEvent.Cleared })
    }

    @Test
    fun `doing nothing costs a life and breaks the combo`() {
        val engine = GameEngine(OneShot(ObstacleKind.LOW_BAR, 3_000L))
        engine.start(0L)
        var t = 0L
        var missed: GameEvent.Missed? = null
        while (t < 4_500L) {
            engine.tick(t).filterIsInstance<GameEvent.Missed>().firstOrNull()?.let { missed = it }
            t += 16L
        }
        assertNotNull(missed, "obstacle should have been missed")
        assertEquals(GameConfig().lives - 1, engine.lives)
        assertEquals(0, engine.combo)
        assertEquals(1, engine.stats.missed)
    }

    @Test
    fun `running out of lives ends the game`() {
        val engine = GameEngine(ProceduralSource(seed = 42L))
        engine.start(0L)
        var t = 0L
        var over: GameEvent.Over? = null
        while (t < 60_000L && over == null) {
            over = engine.tick(t).filterIsInstance<GameEvent.Over>().firstOrNull()
            t += 16L
        }
        assertNotNull(over, "a passive player should reach game over")
        assertEquals(GamePhase.OVER, engine.phase)
        assertEquals(0, engine.lives)
        assertEquals(0, over.score)
        assertEquals(false, over.newHighScore, "a score of zero is not a high score")
    }

    @Test
    fun `held poses clear their obstacle without a discrete event`() {
        val engine = GameEngine(OneShot(ObstacleKind.HIGH_BAR, 4_000L))
        engine.start(0L)
        var t = 0L
        var cleared: GameEvent.Cleared? = null
        val crouching = BodyState(tracked = true, calibrated = true, crouch = 1f)
        while (t < 4_500L && cleared == null) {
            val body = if (t > 3_900L) crouching else BodyState(tracked = true, calibrated = true)
            cleared = engine.tick(t, body).filterIsInstance<GameEvent.Cleared>().firstOrNull()
            t += 16L
        }
        assertNotNull(cleared, "holding a crouch should clear a high bar")
        assertEquals(ObstacleKind.HIGH_BAR, cleared.obstacle.kind)
    }

    @Test
    fun `combo raises the multiplier`() {
        val engine = GameEngine(ProceduralSource(seed = 5L))
        engine.start(0L)
        var t = 0L
        var firstPoints = -1
        var laterPoints = -1
        // Perfectly clear every obstacle as it arrives.
        while (t < 40_000L && engine.phase == GamePhase.RUNNING) {
            for (ob in engine.obstacles.filter { !it.resolved && kotlin.math.abs(it.arriveMs - t) < 16L }) {
                engine.submit(ob.kind.accepts.first(), t)
            }
            for (e in engine.tick(t)) {
                if (e is GameEvent.Cleared) {
                    if (firstPoints < 0) firstPoints = e.points
                    if (e.combo >= 12) laterPoints = e.points
                }
            }
            t += 16L
        }
        assertTrue(firstPoints > 0, "never cleared anything")
        assertTrue(laterPoints > firstPoints, "multiplier did not grow: $firstPoints -> $laterPoints")
        assertEquals(0, engine.stats.missed, "a perfect player should not miss")
        assertTrue(engine.level > 1, "score should have levelled the game up")
    }

    @Test
    fun `a cue track drives obstacles at the authored times`() {
        val track = CueTrack(
            id = "t1",
            title = "Test",
            durationMs = 12_000L,
            cues = listOf(
                CueTrack.Cue(4_000L, ObstacleKind.LOW_BAR),
                CueTrack.Cue(6_000L, ObstacleKind.FRUIT),
                CueTrack.Cue(8_000L, ObstacleKind.HIGH_BAR),
            ),
        )
        val engine = GameEngine(CueTrackSource(track))
        engine.start(0L)
        val arrivals = LinkedHashMap<ObstacleKind, Long>()
        var t = 0L
        while (t < 13_000L && engine.phase == GamePhase.RUNNING) {
            for (e in engine.tick(t)) {
                if (e is GameEvent.Spawned) arrivals[e.obstacle.kind] = e.obstacle.arriveMs
            }
            // Clear everything so the track can run to the end.
            for (ob in engine.obstacles.filter { !it.resolved && kotlin.math.abs(it.arriveMs - t) < 16L }) {
                engine.submit(ob.kind.accepts.first(), t)
            }
            t += 16L
        }
        assertEquals(listOf(4_000L, 6_000L, 8_000L), arrivals.values.toList())
        assertEquals(
            listOf(ObstacleKind.LOW_BAR, ObstacleKind.FRUIT, ObstacleKind.HIGH_BAR),
            arrivals.keys.toList(),
        )
        assertEquals(GamePhase.OVER, engine.phase, "the routine should finish on its own")
        assertEquals(0, engine.stats.missed)
    }

    @Test
    fun `only unlocked moves appear at low levels`() {
        val source = ProceduralSource(seed = 9L)
        val spawns = ArrayList<ObstacleKind>()
        var t = 0L
        while (t < 60_000L) {
            spawns += source.poll(t, 0L, 1, 2_000L).map { it.kind }
            t += 16L
        }
        assertTrue(spawns.size > 15, "expected a steady stream, got ${spawns.size}")
        assertTrue(
            spawns.all { it.unlockLevel <= 1 },
            "level 1 should only use the basic moves, got ${spawns.distinct()}",
        )
    }

    @Test
    fun `the game speeds up as the player levels up`() {
        val engine = GameEngine(ProceduralSource(seed = 8L))
        engine.start(0L)
        val travelAtStart = engine.travelMs
        var t = 0L
        while (t < 90_000L && engine.level < 4 && engine.phase == GamePhase.RUNNING) {
            for (ob in engine.obstacles.filter { !it.resolved && kotlin.math.abs(it.arriveMs - t) < 16L }) {
                engine.submit(ob.kind.accepts.first(), t)
            }
            engine.tick(t)
            t += 16L
        }
        assertEquals(4, engine.level, "level only reached ${engine.level}")
        assertTrue(engine.travelMs < travelAtStart, "obstacles should arrive faster: $travelAtStart -> ${engine.travelMs}")
        assertTrue(engine.travelMs >= GameConfig().travelMsMin)
    }
}
