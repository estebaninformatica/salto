package com.salto.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * A parametric human body used to generate synthetic tracking frames.
 *
 * It exists for two reasons: the gesture engine can be unit tested against known moves, and the
 * TV can run a playable demo/attract mode with no phone attached (see [VirtualPlayer]).
 */
class PoseRig {
    var centerX = 0.5f

    /** 0 grounded, 1 top of a jump. */
    var jump = 0f

    /** 0 standing, 1 deep squat. */
    var crouch = 0f

    /** -1 all the way to the left of the frame, +1 to the right. */
    var lean = 0f

    /** 0 arm relaxed, 1 arm fully extended at shoulder height. */
    var punchLeft = 0f
    var punchRight = 0f

    /** >0 raises the left foot, <0 the right foot. */
    var legLift = 0f

    var handsUp = false

    /** -1 turned to the player's left, +1 to their right: narrows the shoulders and slides the nose. */
    var yaw = 0f

    /** Phase of a stride when marching on the spot, 0..1. Negative means standing still. */
    var march = -1f

    var visibility = 1f

    fun reset() {
        centerX = 0.5f
        jump = 0f
        crouch = 0f
        lean = 0f
        punchLeft = 0f
        punchRight = 0f
        legLift = 0f
        handsUp = false
        yaw = 0f
        march = -1f
        visibility = 1f
    }

    fun snapshot(timestampMs: Long, noise: Float = 0f, rng: Random = Random.Default): PoseSnapshot {
        val xy = FloatArray(Lm.COUNT * 2)
        val vis = FloatArray(Lm.COUNT) { visibility }

        fun put(i: Int, x: Float, y: Float) {
            xy[i * 2] = x + if (noise > 0f) (rng.nextFloat() - 0.5f) * noise else 0f
            xy[i * 2 + 1] = y + if (noise > 0f) (rng.nextFloat() - 0.5f) * noise else 0f
        }

        val lift = jump * 0.16f
        val upperShift = lean * 0.14f
        val hipShift = lean * 0.06f

        val headY = 0.22f + crouch * 0.15f - lift
        val shoulderY = 0.35f + crouch * 0.13f - lift
        val hipY = 0.55f + crouch * 0.10f - lift
        val kneeY = 0.72f + crouch * 0.02f - lift
        val ankleY = 0.90f - lift

        val headX = centerX + upperShift
        val shoulderCx = centerX + upperShift
        val hipCx = centerX + hipShift

        val torso = hipY - shoulderY

        // head — the nose slides off centre towards wherever the body is facing
        val noseX = headX + yaw * 0.085f * 0.9f
        put(Lm.NOSE, noseX, headY)
        put(Lm.LEFT_EYE_INNER, noseX - 0.012f, headY - 0.02f)
        put(Lm.LEFT_EYE, headX - 0.022f, headY - 0.022f)
        put(Lm.LEFT_EYE_OUTER, headX - 0.032f, headY - 0.022f)
        put(Lm.RIGHT_EYE_INNER, headX + 0.012f, headY - 0.02f)
        put(Lm.RIGHT_EYE, headX + 0.022f, headY - 0.022f)
        put(Lm.RIGHT_EYE_OUTER, headX + 0.032f, headY - 0.022f)
        put(Lm.LEFT_EAR, headX - 0.045f, headY - 0.012f)
        put(Lm.RIGHT_EAR, headX + 0.045f, headY - 0.012f)
        put(Lm.MOUTH_LEFT, headX - 0.018f, headY + 0.03f)
        put(Lm.MOUTH_RIGHT, headX + 0.018f, headY + 0.03f)

        // shoulders / hips — turning the body narrows what the camera sees of them
        val turnSquash = 1f - 0.55f * abs(yaw)
        val shHalf = 0.085f * turnSquash
        val hipHalf = 0.058f * turnSquash
        put(Lm.LEFT_SHOULDER, shoulderCx - shHalf, shoulderY)
        put(Lm.RIGHT_SHOULDER, shoulderCx + shHalf, shoulderY)
        put(Lm.LEFT_HIP, hipCx - hipHalf, hipY)
        put(Lm.RIGHT_HIP, hipCx + hipHalf, hipY)

        // arms: interpolate between hanging, punching and hands-up
        fun arm(shoulderIdx: Int, elbowIdx: Int, wristIdx: Int, pinky: Int, index: Int, thumb: Int, side: Float, punch: Float) {
            val sx = shoulderCx + side * shHalf
            val hangElbowX = sx + side * 0.030f
            val hangElbowY = shoulderY + torso * 0.55f
            val hangWristX = sx + side * 0.040f
            val hangWristY = shoulderY + torso * 1.10f

            val outElbowX = sx + side * 0.100f
            val outElbowY = shoulderY
            val outWristX = sx + side * 0.200f
            val outWristY = shoulderY

            val upElbowX = sx + side * 0.055f
            val upElbowY = shoulderY - torso * 0.35f
            val upWristX = sx + side * 0.070f
            val upWristY = shoulderY - torso * 0.80f

            var ex: Float
            var ey: Float
            var wx: Float
            var wy: Float
            if (handsUp) {
                ex = upElbowX; ey = upElbowY; wx = upWristX; wy = upWristY
            } else {
                ex = hangElbowX + (outElbowX - hangElbowX) * punch
                ey = hangElbowY + (outElbowY - hangElbowY) * punch
                wx = hangWristX + (outWristX - hangWristX) * punch
                wy = hangWristY + (outWristY - hangWristY) * punch
            }
            put(elbowIdx, ex, ey)
            put(wristIdx, wx, wy)
            put(pinky, wx + side * 0.014f, wy + 0.012f)
            put(index, wx + side * 0.018f, wy + 0.006f)
            put(thumb, wx + side * 0.008f, wy + 0.010f)
        }
        arm(Lm.LEFT_SHOULDER, Lm.LEFT_ELBOW, Lm.LEFT_WRIST, Lm.LEFT_PINKY, Lm.LEFT_INDEX, Lm.LEFT_THUMB, -1f, punchLeft)
        arm(Lm.RIGHT_SHOULDER, Lm.RIGHT_ELBOW, Lm.RIGHT_WRIST, Lm.RIGHT_PINKY, Lm.RIGHT_INDEX, Lm.RIGHT_THUMB, +1f, punchRight)

        // legs: one foot lifted for the balance pose, or alternating while marching
        var liftL = (legLift.coerceAtLeast(0f)) * 0.11f
        var liftR = ((-legLift).coerceAtLeast(0f)) * 0.11f
        if (march >= 0f) {
            val swing = sin(2.0 * PI * march).toFloat()
            liftL += (swing.coerceAtLeast(0f)) * 0.055f
            liftR += ((-swing).coerceAtLeast(0f)) * 0.055f
        }
        put(Lm.LEFT_KNEE, hipCx - hipHalf - crouch * 0.02f, kneeY - liftL * 0.55f)
        put(Lm.RIGHT_KNEE, hipCx + hipHalf + crouch * 0.02f, kneeY - liftR * 0.55f)
        put(Lm.LEFT_ANKLE, hipCx - hipHalf, ankleY - liftL)
        put(Lm.RIGHT_ANKLE, hipCx + hipHalf, ankleY - liftR)
        put(Lm.LEFT_HEEL, hipCx - hipHalf - 0.012f, ankleY - liftL + 0.012f)
        put(Lm.RIGHT_HEEL, hipCx + hipHalf + 0.012f, ankleY - liftR + 0.012f)
        put(Lm.LEFT_FOOT_INDEX, hipCx - hipHalf + 0.030f, ankleY - liftL + 0.016f)
        put(Lm.RIGHT_FOOT_INDEX, hipCx + hipHalf + 0.030f, ankleY - liftR + 0.016f)

        return PoseSnapshot(timestampMs, xy, vis)
    }
}

/** Scripted animation of a single move, so a rig can "perform" any [PlayerAction]. */
object MoveScript {

    fun durationMs(action: PlayerAction): Long = when (action) {
        PlayerAction.TURN_LEFT, PlayerAction.TURN_RIGHT -> 800L
        PlayerAction.STEP -> 700L
        PlayerAction.JUMP -> 620L
        PlayerAction.DUCK -> 850L
        PlayerAction.DODGE_LEFT, PlayerAction.DODGE_RIGHT -> 850L
        PlayerAction.PUNCH_LEFT, PlayerAction.PUNCH_RIGHT -> 460L
        PlayerAction.ONE_LEG -> 1200L
        PlayerAction.HANDS_UP -> 900L
    }

    /** The moment inside the animation where the move "lands" and should be judged. */
    fun peakFraction(action: PlayerAction): Float = when (action) {
        PlayerAction.JUMP -> 0.45f
        PlayerAction.PUNCH_LEFT, PlayerAction.PUNCH_RIGHT -> 0.55f
        else -> 0.5f
    }

    /** Applies the move to [rig] at progress [p] (0..1). */
    fun apply(rig: PoseRig, action: PlayerAction, p: Float) {
        val t = p.coerceIn(0f, 1f)
        val bell = sin(PI * t).toFloat()
        val plateau = plateau(t)
        when (action) {
            PlayerAction.JUMP -> rig.jump = bell
            PlayerAction.DUCK -> rig.crouch = plateau
            PlayerAction.DODGE_LEFT -> rig.lean = -plateau
            PlayerAction.DODGE_RIGHT -> rig.lean = plateau
            PlayerAction.PUNCH_LEFT -> rig.punchLeft = bell
            PlayerAction.PUNCH_RIGHT -> rig.punchRight = bell
            PlayerAction.ONE_LEG -> rig.legLift = plateau
            PlayerAction.HANDS_UP -> rig.handsUp = t > 0.15f && t < 0.9f
            PlayerAction.TURN_LEFT -> rig.yaw = -plateau
            PlayerAction.TURN_RIGHT -> rig.yaw = plateau
            // One stride: left foot up, then right.
            PlayerAction.STEP -> rig.march = t
        }
    }

    /** Fast ramp up, hold, fast ramp down — how a held pose actually looks. */
    private fun plateau(t: Float): Float = when {
        t < 0.25f -> t / 0.25f
        t > 0.78f -> ((1f - t) / 0.22f).coerceIn(0f, 1f)
        else -> 1f
    }
}

/**
 * An automatic player: looks at the obstacles in flight and performs the right move at the right
 * time. Drives the TV's demo mode and the end-to-end tests.
 */
class VirtualPlayer(private val skill: Float = 0.95f, seed: Long = 3L) {
    private val rig = PoseRig()
    private val rng = Random(seed)
    private var currentAction: PlayerAction? = null
    private var currentStart = 0L
    private var currentEnd = 0L
    private val handled = HashSet<Long>()

    fun snapshotFor(nowMs: Long, obstacles: List<Obstacle>, noise: Float = 0.0015f): PoseSnapshot {
        val action = currentAction
        if (action != null && nowMs > currentEnd) {
            currentAction = null
        }
        if (currentAction == null) {
            // Pick the next obstacle whose move should start about now.
            for (ob in obstacles) {
                if (ob.id in handled || ob.resolved) continue
                // Bombs are cleared by doing nothing at all: the demo has to know that too.
                if (ob.kind.avoid) {
                    handled.add(ob.id)
                    continue
                }
                val act = ob.kind.accepts.first()
                val dur = MoveScript.durationMs(act)
                val startAt = ob.arriveMs - (dur * MoveScript.peakFraction(act)).toLong()
                if (nowMs >= startAt) {
                    handled.add(ob.id)
                    if (rng.nextFloat() > skill) break // deliberately fluff this one
                    currentAction = act
                    currentStart = nowMs
                    currentEnd = nowMs + dur
                    break
                }
            }
        }
        rig.reset()
        val act = currentAction
        if (act != null) {
            val p = ((nowMs - currentStart).toFloat() / (currentEnd - currentStart).coerceAtLeast(1L)).coerceIn(0f, 1f)
            MoveScript.apply(rig, act, p)
        }
        return rig.snapshot(nowMs, noise, rng)
    }

    fun reset() {
        currentAction = null
        handled.clear()
        rig.reset()
    }
}
