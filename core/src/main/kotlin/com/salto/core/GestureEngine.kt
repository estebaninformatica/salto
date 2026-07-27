package com.salto.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Moves the player can perform with their body. */
@kotlinx.serialization.Serializable
enum class PlayerAction {
    JUMP,
    DUCK,
    DODGE_LEFT,
    DODGE_RIGHT,
    PUNCH_LEFT,
    PUNCH_RIGHT,
    ONE_LEG,
    HANDS_UP;

    val isPunch: Boolean get() = this == PUNCH_LEFT || this == PUNCH_RIGHT
    val isDodge: Boolean get() = this == DODGE_LEFT || this == DODGE_RIGHT
}

data class ActionEvent(
    val action: PlayerAction,
    val timestampMs: Long,
    /** 1.0 = just crossed the threshold, grows with how emphatic the move was. */
    val strength: Float = 1f,
)

/** Continuous read-out of the body, used both for held poses and for drawing feedback. */
data class BodyState(
    val tracked: Boolean = false,
    val calibrated: Boolean = false,
    /** -1 fully leaning to the user's left, +1 to the user's right. */
    val leanX: Float = 0f,
    /** 0 standing, 1 fully crouched. */
    val crouch: Float = 0f,
    /** 0 on the ground, 1 at the top of a jump. */
    val air: Float = 0f,
    /** 0 = both feet down, 1 = left foot raised, 2 = right foot raised. */
    val oneLeg: Int = 0,
    /** How straight-and-raised each arm is: 0 = hanging or bent, 1 = fully extended punch. */
    val reachLeft: Float = 0f,
    val reachRight: Float = 0f,
    val handsUp: Boolean = false,
) {
    val isCrouching: Boolean get() = crouch > 0.6f
    val isAirborne: Boolean get() = air > 0.5f
    val isOnOneLeg: Boolean get() = oneLeg != 0

    /** Does the body currently satisfy this move as a *held* pose? */
    fun satisfies(action: PlayerAction): Boolean = when (action) {
        PlayerAction.JUMP -> isAirborne
        PlayerAction.DUCK -> isCrouching
        PlayerAction.DODGE_LEFT -> leanX < -0.55f
        PlayerAction.DODGE_RIGHT -> leanX > 0.55f
        PlayerAction.PUNCH_LEFT -> reachLeft > 0.86f
        PlayerAction.PUNCH_RIGHT -> reachRight > 0.86f
        PlayerAction.ONE_LEG -> isOnOneLeg
        PlayerAction.HANDS_UP -> handsUp
    }
}

data class GestureConfig(
    /** Hip rise, as a fraction of torso length, that counts as a jump. */
    val jumpRise: Float = 0.19f,
    /** Upward hip speed in torso-lengths per second. */
    val jumpVelocity: Float = 0.50f,
    /** Downward hip/head travel that counts as a duck. */
    val duckDrop: Float = 0.23f,
    /** Sideways shoulder travel that counts as a dodge. */
    val dodgeShift: Float = 0.40f,
    /** How straight a raised arm must be (1 = perfectly straight) to count as a punch. */
    val punchReach: Float = 0.88f,
    /** How fast the arm must snap straight, in extension-ratio per second. */
    val punchVelocity: Float = 1.0f,
    /** Ankle height difference that counts as standing on one leg. */
    val oneLegLift: Float = 0.24f,
    /** A held pose must survive this long before it is reported. */
    val holdMs: Long = 160L,
    /** Minimum gap between two events of the same kind. */
    val debounceMs: Long = 400L,
    val minVisibility: Float = 0.35f,
    /** How fast the neutral baseline follows the player when they stand still. */
    val baselineAlpha: Float = 0.06f,
    /** Tracking is considered lost after this long without a usable frame. */
    val trackingTimeoutMs: Long = 700L,
)

data class GestureResult(
    val state: BodyState,
    val events: List<ActionEvent>,
)

/**
 * Turns a stream of [PoseSnapshot]s into discrete [PlayerAction] events plus a continuous
 * [BodyState]. Everything is expressed relative to the player's own torso length, so it works
 * at any distance from the phone, and the neutral pose is re-learned continuously while the
 * player stands still — no manual calibration screen needed.
 */
class GestureEngine(private val cfg: GestureConfig = GestureConfig()) {

    private var lastTs: Long = -1L
    private var lastGoodTs: Long = -1L
    private var frames: Int = 0

    // Smoothed observations.
    private var hipY = Float.NaN
    private var headY = Float.NaN
    private var shoulderX = Float.NaN
    private var torso = Float.NaN
    private var ankleLY = Float.NaN
    private var ankleRY = Float.NaN
    private var reachL = 0f
    private var reachR = 0f

    private var prevHipY = Float.NaN
    private var prevReachL = 0f
    private var prevReachR = 0f

    // Learned neutral pose.
    private var baseHipY = Float.NaN
    private var baseHeadY = Float.NaN
    private var baseShoulderX = Float.NaN
    private var baseTorso = Float.NaN

    private val lastFired = HashMap<PlayerAction, Long>()
    private val heldSince = HashMap<PlayerAction, Long>()
    private val latched = HashSet<PlayerAction>()
    private var state = BodyState()

    val currentState: BodyState get() = state

    fun reset() {
        lastTs = -1L
        lastGoodTs = -1L
        frames = 0
        hipY = Float.NaN
        headY = Float.NaN
        shoulderX = Float.NaN
        torso = Float.NaN
        ankleLY = Float.NaN
        ankleRY = Float.NaN
        reachL = 0f
        reachR = 0f
        prevHipY = Float.NaN
        prevReachL = 0f
        prevReachR = 0f
        baseHipY = Float.NaN
        baseHeadY = Float.NaN
        baseShoulderX = Float.NaN
        baseTorso = Float.NaN
        lastFired.clear()
        heldSince.clear()
        latched.clear()
        baseAnkle = null
        state = BodyState()
    }

    fun update(snap: PoseSnapshot): GestureResult {
        val ts = snap.timestampMs
        val dt = if (lastTs < 0) 1f / 30f else ((ts - lastTs).coerceAtLeast(1L)) / 1000f
        lastTs = ts

        if (!snap.hasTorso(cfg.minVisibility)) {
            if (lastGoodTs >= 0 && ts - lastGoodTs > cfg.trackingTimeoutMs) reset()
            state = state.copy(tracked = false)
            return GestureResult(state, emptyList())
        }
        lastGoodTs = ts

        // ---- smooth the raw observations -------------------------------------------------
        val kFast = smoothing(dt, 60f)
        val kSlow = smoothing(dt, 12f)

        val rawTorso = snap.torso()
        torso = ema(torso, rawTorso, kSlow)
        val t = torso.coerceAtLeast(0.03f)

        prevHipY = hipY
        prevReachL = reachL
        prevReachR = reachR

        hipY = ema(hipY, snap.midY(Lm.LEFT_HIP, Lm.RIGHT_HIP), kFast)
        shoulderX = ema(shoulderX, snap.midX(Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER), kFast)
        val chestY = snap.midY(Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER)

        val headVisible = snap.v(Lm.NOSE) > cfg.minVisibility
        if (headVisible) headY = ema(headY, snap.y(Lm.NOSE), kFast)

        val anklesVisible = snap.v(Lm.LEFT_ANKLE) > cfg.minVisibility && snap.v(Lm.RIGHT_ANKLE) > cfg.minVisibility
        if (anklesVisible) {
            ankleLY = ema(ankleLY, snap.y(Lm.LEFT_ANKLE), kFast)
            ankleRY = ema(ankleRY, snap.y(Lm.RIGHT_ANKLE), kFast)
        }

        reachL = ema(reachL, armExtension(snap, Lm.LEFT_SHOULDER, Lm.LEFT_ELBOW, Lm.LEFT_WRIST, chestY, t), kFast)
        reachR = ema(reachR, armExtension(snap, Lm.RIGHT_SHOULDER, Lm.RIGHT_ELBOW, Lm.RIGHT_WRIST, chestY, t), kFast)

        // ---- first frames: adopt the current pose as neutral ------------------------------
        if (baseHipY.isNaN()) {
            baseHipY = hipY
            baseHeadY = if (headVisible) headY else Float.NaN
            baseShoulderX = shoulderX
            baseTorso = t
        }
        frames++

        // ---- derive normalized signals ---------------------------------------------------
        val hipRise = (baseHipY - hipY) / t
        val hipDrop = (hipY - baseHipY) / t
        val headDrop = if (headVisible && !baseHeadY.isNaN()) (headY - baseHeadY) / t else 0f
        val shift = (shoulderX - baseShoulderX) / t
        val hipVelUp = if (prevHipY.isNaN()) 0f else (prevHipY - hipY) / t / dt

        // Both feet leaving the ground is the strongest jump evidence when the feet are in frame.
        // Tracking the *lower* foot is what makes this a jump detector and not a leg-lift
        // detector: standing on one leg leaves the supporting foot exactly where it was.
        var ankleRise = 0f
        if (anklesVisible) {
            val feet = max(ankleLY, ankleRY)
            val ground = baseAnkle ?: feet
            ankleRise = (ground - feet) / t
            // The ground line follows the feet quickly downwards but only creeps upwards, so a
            // jump is never mistaken for the floor moving.
            baseAnkle = if (feet > ground) ema(ground, feet, kSlow) else ema(ground, feet, cfg.baselineAlpha * 0.25f)
        }

        val air = clamp01(max(hipRise, ankleRise * 0.85f) / (cfg.jumpRise * 1.9f))
        val crouch = clamp01(max(hipDrop, headDrop * 0.85f) / (cfg.duckDrop * 1.35f))
        val leanX = (shift / (cfg.dodgeShift * 1.7f)).coerceIn(-1.5f, 1.5f)

        val legLift = if (anklesVisible) (ankleRY - ankleLY) / t else 0f
        val oneLeg = when {
            !anklesVisible -> 0
            legLift > cfg.oneLegLift -> 1  // left ankle noticeably higher on screen => left foot up
            -legLift > cfg.oneLegLift -> 2
            else -> 0
        }

        val handsUp = snap.v(Lm.LEFT_WRIST) > cfg.minVisibility && snap.v(Lm.RIGHT_WRIST) > cfg.minVisibility &&
            snap.y(Lm.LEFT_WRIST) < chestY - 0.25f * t && snap.y(Lm.RIGHT_WRIST) < chestY - 0.25f * t

        val calibrated = frames > 8
        state = BodyState(
            tracked = true,
            calibrated = calibrated,
            leanX = leanX.coerceIn(-1f, 1f),
            crouch = crouch,
            air = air,
            oneLeg = oneLeg,
            reachLeft = reachL,
            reachRight = reachR,
            handsUp = handsUp,
        )

        // ---- discrete events -------------------------------------------------------------
        // Every move fires once when it starts and only re-arms after the body returns towards
        // neutral, so holding a crouch for a second is one DUCK, not thirty.
        val events = ArrayList<ActionEvent>(2)
        if (calibrated) {
            val duckDrop = max(hipDrop, headDrop * 0.85f)
            val dReachL = (reachL - prevReachL) / dt
            val dReachR = (reachR - prevReachR) / dt

            edge(
                PlayerAction.JUMP, ts, events,
                trigger = (hipRise > cfg.jumpRise && hipVelUp > cfg.jumpVelocity) || ankleRise > cfg.jumpRise * 1.15f,
                rearm = hipRise < cfg.jumpRise * 0.5f && ankleRise < cfg.jumpRise * 0.5f,
                strength = 1f + hipRise / cfg.jumpRise,
                holdMs = 0L,
            )
            edge(
                PlayerAction.DUCK, ts, events,
                trigger = duckDrop > cfg.duckDrop,
                rearm = duckDrop < cfg.duckDrop * 0.5f,
                strength = 1f + duckDrop / cfg.duckDrop,
            )
            edge(
                PlayerAction.DODGE_LEFT, ts, events,
                trigger = shift < -cfg.dodgeShift,
                rearm = shift > -cfg.dodgeShift * 0.5f,
                strength = 1f + abs(shift) / cfg.dodgeShift,
                holdMs = 80L,
            )
            edge(
                PlayerAction.DODGE_RIGHT, ts, events,
                trigger = shift > cfg.dodgeShift,
                rearm = shift < cfg.dodgeShift * 0.5f,
                strength = 1f + abs(shift) / cfg.dodgeShift,
                holdMs = 80L,
            )
            // Raising both hands is the menu gesture, never a punch.
            edge(
                PlayerAction.PUNCH_LEFT, ts, events,
                trigger = !handsUp && reachL > cfg.punchReach && dReachL > cfg.punchVelocity,
                rearm = reachL < cfg.punchReach * 0.8f,
                strength = 1f + dReachL * 0.2f,
                holdMs = 0L,
            )
            edge(
                PlayerAction.PUNCH_RIGHT, ts, events,
                trigger = !handsUp && reachR > cfg.punchReach && dReachR > cfg.punchVelocity,
                rearm = reachR < cfg.punchReach * 0.8f,
                strength = 1f + dReachR * 0.2f,
                holdMs = 0L,
            )
            edge(
                PlayerAction.ONE_LEG, ts, events,
                trigger = oneLeg != 0,
                rearm = abs(legLift) < cfg.oneLegLift * 0.5f,
                strength = 1f + abs(legLift) / cfg.oneLegLift,
                holdMs = 260L,
            )
            edge(
                PlayerAction.HANDS_UP, ts, events,
                trigger = handsUp,
                rearm = !handsUp,
                strength = 1f,
                holdMs = 300L,
            )
        }

        // ---- re-learn the neutral pose while the player is standing quietly ---------------
        val neutral = air < 0.25f && crouch < 0.25f && abs(leanX) < 0.3f && oneLeg == 0
        if (neutral && events.isEmpty()) {
            val a = cfg.baselineAlpha
            baseHipY = ema(baseHipY, hipY, a)
            baseShoulderX = ema(baseShoulderX, shoulderX, a)
            baseTorso = ema(baseTorso, t, a)
            baseHeadY = if (headVisible) {
                if (baseHeadY.isNaN()) headY else ema(baseHeadY, headY, a)
            } else baseHeadY
        }

        return GestureResult(state, events)
    }

    private var baseAnkle: Float? = null

    /**
     * Rising-edge detector with hysteresis: emits at most one event per move. [trigger] starts
     * the move (after being true for [holdMs]), and the action can only fire again once [rearm]
     * says the body has come back towards neutral.
     */
    private fun edge(
        action: PlayerAction,
        ts: Long,
        out: MutableList<ActionEvent>,
        trigger: Boolean,
        rearm: Boolean,
        strength: Float,
        holdMs: Long = cfg.holdMs,
    ) {
        if (trigger) {
            val since = heldSince.getOrPut(action) { ts }
            if (ts - since < holdMs || action in latched) return
            val last = lastFired[action]
            if (last != null && ts - last < cfg.debounceMs) return
            latched.add(action)
            lastFired[action] = ts
            out.add(ActionEvent(action, ts, strength.coerceIn(1f, 3f)))
        } else {
            heldSince.remove(action)
            if (rearm) latched.remove(action)
        }
    }

    /**
     * How much a raised arm looks like a thrown punch: 1 when shoulder, elbow and wrist are
     * collinear (a straight arm), 0 when the arm is bent or hanging by the hip. Collinearity
     * survives projection, so a punch straight at the camera scores just as high as a hook to
     * the side even though the 2D arm looks short.
     */
    private fun armExtension(s: PoseSnapshot, shoulder: Int, elbow: Int, wrist: Int, chestY: Float, torso: Float): Float {
        if (s.v(shoulder) < cfg.minVisibility || s.v(elbow) < cfg.minVisibility || s.v(wrist) < cfg.minVisibility) return 0f
        val chain = s.dist(shoulder, elbow) + s.dist(elbow, wrist)
        if (chain < 1e-4f) return 0f
        val raised = s.y(wrist) < chestY + 0.55f * torso
        if (!raised) return 0f
        return (s.dist(shoulder, wrist) / chain).coerceIn(0f, 1f)
    }

    private companion object {
        fun ema(prev: Float, next: Float, k: Float): Float =
            if (prev.isNaN()) next else prev + (next - prev) * k

        /** Frame-rate independent smoothing factor for a given cutoff strength. */
        fun smoothing(dt: Float, strength: Float): Float = clamp01(dt * strength / 4f + 0.18f)

        fun clamp01(f: Float): Float = if (f.isNaN()) 0f else f.coerceIn(0f, 1f)
    }
}
