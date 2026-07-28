package com.salto.core

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.random.Random

/** Everything the game can throw at the player, and the move that clears it. */
@kotlinx.serialization.Serializable
enum class ObstacleKind(
    val accepts: Set<PlayerAction>,
    /** Big word shown on the TV. */
    val call: String,
    val unlockLevel: Int,
    /** How often it shows up relative to the others. */
    val weight: Int = 10,
    /** Multiplies the points, for the rare ones worth chasing. */
    val reward: Float = 1f,
    /** True when the move in [accepts] is the *wrong* thing to do — a bomb, not a target. */
    val avoid: Boolean = false,
) {
    /** A bar sliding along the floor: jump over it. */
    LOW_BAR(setOf(PlayerAction.JUMP), "SALTÁ", 1),

    /** A beam at head height: duck under it. */
    HIGH_BAR(setOf(PlayerAction.DUCK), "AGACHATE", 1),

    /** Fruit flying at your chest: smash it with either hand. */
    FRUIT(setOf(PlayerAction.PUNCH_LEFT, PlayerAction.PUNCH_RIGHT), "¡DALE!", 2),

    /** A star drifting in: grab it with both hands for a fat bonus. */
    STAR(setOf(PlayerAction.HANDS_UP), "¡AGARRALA!", 2, weight = 4, reward = 3f),

    /** Wall coming down the right side: get out to the left. */
    WALL_RIGHT(setOf(PlayerAction.DODGE_LEFT), "IZQUIERDA", 3),

    /** Wall coming down the left side: get out to the right. */
    WALL_LEFT(setOf(PlayerAction.DODGE_RIGHT), "DERECHA", 3),

    /** Fruit on your left: that hand and no other. */
    FRUIT_LEFT(setOf(PlayerAction.PUNCH_LEFT), "IZQUIERDA", 4, weight = 8),

    /** Fruit on your right. */
    FRUIT_RIGHT(setOf(PlayerAction.PUNCH_RIGHT), "DERECHA", 4, weight = 8),

    /** Do *not* hit this one. Let it go by and you score; punch it and it costs you. */
    BOMB(setOf(PlayerAction.PUNCH_LEFT, PlayerAction.PUNCH_RIGHT), "¡NO LE PEGUES!", 5, weight = 6, avoid = true),

    /** Floor laser sweep: stand on one leg. */
    LASER(setOf(PlayerAction.ONE_LEG), "UN PIE", 6);

    val isPunchTarget: Boolean
        get() = this == FRUIT || this == FRUIT_LEFT || this == FRUIT_RIGHT || this == BOMB

    /**
     * Whether simply *being* in the pose at the right moment clears it, on top of the detected
     * move. Jumping counts: you cannot stand in mid-air by accident, and a jump the event detector
     * missed by two frames should still clear the bar. Punch targets do not: an arm left extended
     * would sweep every fruit on the way.
     */
    val clearedByPose: Boolean
        get() = !isPunchTarget
}

enum class Rating { PERFECT, GOOD, MISS }

class Obstacle(
    val id: Long,
    val kind: ObstacleKind,
    val spawnMs: Long,
    val arriveMs: Long,
) {
    var rating: Rating? = null
        internal set
    var resolvedMs: Long = 0L
        internal set

    val resolved: Boolean get() = rating != null

    /** 0 = just spawned at the horizon, 1 = on top of the player, >1 = behind them. */
    fun progress(nowMs: Long): Float {
        val span = (arriveMs - spawnMs).coerceAtLeast(1L)
        return ((nowMs - spawnMs).toFloat() / span.toFloat())
    }
}

data class Spawn(val kind: ObstacleKind, val arriveAtMs: Long)

/** Where obstacles come from. Swap the implementation to drive the game from a video. */
interface ObstacleSource {
    fun reset()
    fun poll(nowMs: Long, startMs: Long, level: Int, travelMs: Long): List<Spawn>
    /** Null for endless modes. */
    val totalDurationMs: Long? get() = null
    val title: String get() = "ARCADE"
}

/** Endless mode: random moves, getting faster and adding new moves as you level up. */
class ProceduralSource(seed: Long = 7L) : ObstacleSource {
    private var rng = Random(seed)
    private val seed0 = seed
    private var nextAtMs = Long.MIN_VALUE
    private var lastKind: ObstacleKind? = null

    override val title: String get() = "ARCADE"

    private fun weightedPick(pool: List<ObstacleKind>): ObstacleKind {
        val total = pool.sumOf { it.weight }
        var ticket = rng.nextInt(total)
        for (kind in pool) {
            ticket -= kind.weight
            if (ticket < 0) return kind
        }
        return pool.last()
    }

    override fun reset() {
        rng = Random(seed0)
        nextAtMs = Long.MIN_VALUE
        lastKind = null
    }

    override fun poll(nowMs: Long, startMs: Long, level: Int, travelMs: Long): List<Spawn> {
        if (nextAtMs == Long.MIN_VALUE) nextAtMs = nowMs + 1200L
        if (nowMs < nextAtMs) return emptyList()

        val pool = ObstacleKind.entries.filter { it.unlockLevel <= level }
        var kind = weightedPick(pool)
        // Never the same move twice in a row: variety is most of the fun.
        if (kind == lastKind && pool.size > 1) {
            repeat(3) { if (kind == lastKind) kind = weightedPick(pool) }
        }
        lastKind = kind

        val gap = (2400L - (level - 1) * 140L).coerceAtLeast(900L)
        val jitter = (rng.nextFloat() * 0.35f - 0.1f) * gap
        nextAtMs = nowMs + gap + jitter.toLong()
        return listOf(Spawn(kind, nowMs + travelMs))
    }
}

/** Plays a fixed choreography — the hook for the YouTube routines. */
class CueTrackSource(private val track: CueTrack) : ObstacleSource {
    private var cursor = 0

    override val totalDurationMs: Long get() = track.durationMs
    override val title: String get() = track.title

    override fun reset() {
        cursor = 0
    }

    override fun poll(nowMs: Long, startMs: Long, level: Int, travelMs: Long): List<Spawn> {
        val out = ArrayList<Spawn>(2)
        while (cursor < track.cues.size) {
            val cue = track.cues[cursor]
            val arriveAt = startMs + cue.atMs
            if (nowMs < arriveAt - travelMs) break
            out.add(Spawn(cue.kind, arriveAt))
            cursor++
        }
        return out
    }
}

data class GameConfig(
    val lives: Int = 4,
    /**
     * Timing windows sized for a person in a living room, not for the synthetic body the tests
     * drive: a phone camera runs at 15-25 fps, the browser adds its own lag, and a jump seen from
     * three metres away is a handful of frames. Being strict here just reads as "it did not count".
     */
    val perfectWindowMs: Long = 260L,
    val goodWindowMs: Long = 620L,
    /**
     * Body tracking reports a move slightly before the player finishes it (thresholds are crossed
     * on the way into the pose). Judging against `arriveMs + judgeOffsetMs` cancels that lead out
     * so a well-timed move earns a PERFECT. Measured by DetectionLatencyTest.
     */
    val judgeOffsetMs: Long = -90L,
    val travelMsAtLevel1: Long = 2900L,
    val travelMsMin: Long = 1400L,
    val pointsPerLevel: Int = 1800,
    val maxLevel: Int = 9,
    val perfectPoints: Int = 200,
    val goodPoints: Int = 100,
    val maxMultiplier: Float = 5f,
)

enum class GamePhase { IDLE, RUNNING, OVER }

sealed interface GameEvent {
    data class Spawned(val obstacle: Obstacle) : GameEvent
    data class Cleared(val obstacle: Obstacle, val rating: Rating, val points: Int, val combo: Int) : GameEvent
    data class Missed(val obstacle: Obstacle, val livesLeft: Int) : GameEvent
    data class LevelUp(val level: Int) : GameEvent
    data class Whiff(val action: PlayerAction) : GameEvent
    data class Over(val score: Int, val stats: GameStats, val newHighScore: Boolean) : GameEvent
    data object Started : GameEvent
    data object Finished : GameEvent
}

data class GameStats(
    val perfect: Int = 0,
    val good: Int = 0,
    val missed: Int = 0,
    val bestCombo: Int = 0,
) {
    val total: Int get() = perfect + good + missed
    val accuracy: Float get() = if (total == 0) 0f else (perfect + good).toFloat() / total
}

/**
 * The whole game rule-set, free of any Android dependency so it can be unit tested and driven
 * from a deterministic clock. The TV app ticks it once per frame and renders [obstacles].
 */
class GameEngine(
    private var source: ObstacleSource = ProceduralSource(),
    private val cfg: GameConfig = GameConfig(),
) {
    private val inbox = ConcurrentLinkedQueue<ActionEvent>()
    private val active = ArrayList<Obstacle>()
    private var nextId = 1L
    private var startMs = 0L
    private var nextIdleSpawnCheck = 0L

    var phase: GamePhase = GamePhase.IDLE
        private set
    var score: Int = 0
        private set
    var combo: Int = 0
        private set
    var lives: Int = cfg.lives
        private set
    var level: Int = 1
        private set
    var highScore: Int = 0
    var stats: GameStats = GameStats()
        private set
    var lastRating: Rating? = null
        private set
    var lastRatingMs: Long = 0L
        private set

    val obstacles: List<Obstacle> get() = active
    val modeTitle: String get() = source.title
    val elapsedMs: Long get() = if (phase == GamePhase.IDLE) 0L else lastNow - startMs
    val totalDurationMs: Long? get() = source.totalDurationMs

    private var lastNow = 0L

    val multiplier: Float
        get() = (1f + combo * 0.1f).coerceAtMost(cfg.maxMultiplier)

    val travelMs: Long
        get() {
            val span = cfg.travelMsAtLevel1 - cfg.travelMsMin
            val f = ((level - 1).toFloat() / (cfg.maxLevel - 1).toFloat()).coerceIn(0f, 1f)
            return (cfg.travelMsAtLevel1 - span * f).toLong()
        }

    fun setSource(newSource: ObstacleSource) {
        source = newSource
        source.reset()
    }

    fun start(nowMs: Long) {
        inbox.clear()
        active.clear()
        source.reset()
        startMs = nowMs
        lastNow = nowMs
        nextId = 1L
        score = 0
        combo = 0
        lives = cfg.lives
        level = 1
        stats = GameStats()
        lastRating = null
        phase = GamePhase.RUNNING
        nextIdleSpawnCheck = nowMs
    }

    /** Safe to call from the network thread. */
    fun submit(event: ActionEvent) {
        if (phase == GamePhase.RUNNING) inbox.add(event)
    }

    fun submit(action: PlayerAction, nowMs: Long) = submit(ActionEvent(action, nowMs))

    fun tick(nowMs: Long, body: BodyState = BodyState()): List<GameEvent> {
        lastNow = nowMs
        val out = ArrayList<GameEvent>(4)
        if (phase != GamePhase.RUNNING) {
            inbox.clear()
            return out
        }

        // 1. spawn
        for (spawn in source.poll(nowMs, startMs, level, travelMs)) {
            val ob = Obstacle(nextId++, spawn.kind, nowMs, spawn.arriveAtMs.coerceAtLeast(nowMs + 250L))
            active.add(ob)
            out.add(GameEvent.Spawned(ob))
        }

        // 2. discrete moves from the player
        while (true) {
            val ev = inbox.poll() ?: break
            val target = bestTarget(ev.action, ev.timestampMs)
            when {
                target == null -> out.add(GameEvent.Whiff(ev.action))
                target.kind.avoid -> detonate(target, nowMs, out)
                else -> resolve(target, abs(ev.timestampMs - judged(target)), nowMs, out)
            }
        }

        // 3. held poses (duck / lean / one leg) clear their obstacle just by being held in time
        if (body.tracked) {
            for (ob in active) {
                if (ob.resolved || !ob.kind.clearedByPose) continue
                val dt = abs(nowMs - judged(ob))
                if (dt <= cfg.goodWindowMs && ob.kind.accepts.any { body.satisfies(it) }) {
                    resolve(ob, dt, nowMs, out)
                }
            }
        }

        // 4. obstacles that went past unresolved
        val it = active.iterator()
        while (it.hasNext()) {
            val ob = it.next()
            if (!ob.resolved && nowMs > judged(ob) + cfg.goodWindowMs && ob.kind.avoid) {
                // Left alone, as it should be: that is the win.
                resolve(ob, 0L, nowMs, out)
            }
            if (!ob.resolved && nowMs > judged(ob) + cfg.goodWindowMs) {
                ob.rating = Rating.MISS
                ob.resolvedMs = nowMs
                combo = 0
                lives -= 1
                stats = stats.copy(missed = stats.missed + 1)
                lastRating = Rating.MISS
                lastRatingMs = nowMs
                out.add(GameEvent.Missed(ob, lives))
                if (lives <= 0) {
                    finish(nowMs, out)
                    return out
                }
            }
            if (nowMs > ob.arriveMs + 900L) it.remove()
        }

        // 5. level up
        val target = (1 + score / cfg.pointsPerLevel).coerceAtMost(cfg.maxLevel)
        if (target > level) {
            level = target
            out.add(GameEvent.LevelUp(level))
        }

        // 6. end of a fixed routine
        val duration = source.totalDurationMs
        if (duration != null && nowMs - startMs > duration && active.none { !it.resolved }) {
            finish(nowMs, out)
            out.add(GameEvent.Finished)
        }
        return out
    }

    fun stop(nowMs: Long): List<GameEvent> {
        val out = ArrayList<GameEvent>(1)
        if (phase == GamePhase.RUNNING) finish(nowMs, out)
        return out
    }

    private fun finish(nowMs: Long, out: MutableList<GameEvent>) {
        phase = GamePhase.OVER
        val isHigh = score > highScore
        if (isHigh) highScore = score
        out.add(GameEvent.Over(score, stats, isHigh))
    }

    /** The instant a move for [ob] is expected, tracking latency included. */
    private fun judged(ob: Obstacle): Long = ob.arriveMs + cfg.judgeOffsetMs

    /** The unresolved obstacle this move most likely aimed at. */
    private fun bestTarget(action: PlayerAction, tsMs: Long): Obstacle? {
        var best: Obstacle? = null
        var bestDt = Long.MAX_VALUE
        for (ob in active) {
            if (ob.resolved || action !in ob.kind.accepts) continue
            val dt = abs(tsMs - judged(ob))
            if (dt <= cfg.goodWindowMs && dt < bestDt) {
                best = ob
                bestDt = dt
            }
        }
        return best
    }

    /** The player punched something they should have let pass. */
    private fun detonate(ob: Obstacle, nowMs: Long, out: MutableList<GameEvent>) {
        ob.rating = Rating.MISS
        ob.resolvedMs = nowMs
        combo = 0
        lives -= 1
        stats = stats.copy(missed = stats.missed + 1)
        lastRating = Rating.MISS
        lastRatingMs = nowMs
        out.add(GameEvent.Missed(ob, lives))
        if (lives <= 0) finish(nowMs, out)
    }

    private fun resolve(ob: Obstacle, dtMs: Long, nowMs: Long, out: MutableList<GameEvent>) {
        val rating = if (dtMs <= cfg.perfectWindowMs) Rating.PERFECT else Rating.GOOD
        ob.rating = rating
        ob.resolvedMs = nowMs
        combo += 1
        val base = if (rating == Rating.PERFECT) cfg.perfectPoints else cfg.goodPoints
        val points = (base * multiplier * ob.kind.reward).toInt()
        score += points
        stats = stats.copy(
            perfect = stats.perfect + if (rating == Rating.PERFECT) 1 else 0,
            good = stats.good + if (rating == Rating.GOOD) 1 else 0,
            bestCombo = maxOf(stats.bestCombo, combo),
        )
        lastRating = rating
        lastRatingMs = nowMs
        out.add(GameEvent.Cleared(ob, rating, points, combo))
    }
}
