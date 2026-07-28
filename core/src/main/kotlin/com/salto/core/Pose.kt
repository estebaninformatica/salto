package com.salto.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Canonical 33-point body layout (BlazePose ordering, shared by MediaPipe and ML Kit).
 * The phone maps whatever the on-device detector gives us into these indices so the
 * gesture engine and the TV renderer never depend on a specific vendor SDK.
 */
object Lm {
    const val COUNT = 33

    const val NOSE = 0
    const val LEFT_EYE_INNER = 1
    const val LEFT_EYE = 2
    const val LEFT_EYE_OUTER = 3
    const val RIGHT_EYE_INNER = 4
    const val RIGHT_EYE = 5
    const val RIGHT_EYE_OUTER = 6
    const val LEFT_EAR = 7
    const val RIGHT_EAR = 8
    const val MOUTH_LEFT = 9
    const val MOUTH_RIGHT = 10
    const val LEFT_SHOULDER = 11
    const val RIGHT_SHOULDER = 12
    const val LEFT_ELBOW = 13
    const val RIGHT_ELBOW = 14
    const val LEFT_WRIST = 15
    const val RIGHT_WRIST = 16
    const val LEFT_PINKY = 17
    const val RIGHT_PINKY = 18
    const val LEFT_INDEX = 19
    const val RIGHT_INDEX = 20
    const val LEFT_THUMB = 21
    const val RIGHT_THUMB = 22
    const val LEFT_HIP = 23
    const val RIGHT_HIP = 24
    const val LEFT_KNEE = 25
    const val RIGHT_KNEE = 26
    const val LEFT_ANKLE = 27
    const val RIGHT_ANKLE = 28
    const val LEFT_HEEL = 29
    const val RIGHT_HEEL = 30
    const val LEFT_FOOT_INDEX = 31
    const val RIGHT_FOOT_INDEX = 32

    /** Bone list used to draw the skeleton avatar on the TV. */
    val BONES: List<Pair<Int, Int>> = listOf(
        LEFT_SHOULDER to RIGHT_SHOULDER,
        LEFT_SHOULDER to LEFT_ELBOW,
        LEFT_ELBOW to LEFT_WRIST,
        RIGHT_SHOULDER to RIGHT_ELBOW,
        RIGHT_ELBOW to RIGHT_WRIST,
        LEFT_SHOULDER to LEFT_HIP,
        RIGHT_SHOULDER to RIGHT_HIP,
        LEFT_HIP to RIGHT_HIP,
        LEFT_HIP to LEFT_KNEE,
        LEFT_KNEE to LEFT_ANKLE,
        LEFT_ANKLE to LEFT_FOOT_INDEX,
        RIGHT_HIP to RIGHT_KNEE,
        RIGHT_KNEE to RIGHT_ANKLE,
        RIGHT_ANKLE to RIGHT_FOOT_INDEX,
    )
}

/**
 * One frame of body tracking in normalized image space: x/y in 0..1, y growing downwards,
 * already mirrored so that "the user's left" is on the left of the frame.
 */
class PoseSnapshot(
    val timestampMs: Long,
    /** 33 * 2 floats: x0, y0, x1, y1, ... */
    val xy: FloatArray,
    /** 33 floats, 0..1 confidence per landmark. */
    val vis: FloatArray,
) {
    init {
        require(xy.size == Lm.COUNT * 2) { "xy must hold ${Lm.COUNT * 2} floats, got ${xy.size}" }
        require(vis.size == Lm.COUNT) { "vis must hold ${Lm.COUNT} floats, got ${vis.size}" }
    }

    fun x(i: Int): Float = xy[i * 2]
    fun y(i: Int): Float = xy[i * 2 + 1]
    fun v(i: Int): Float = vis[i]

    fun midX(a: Int, b: Int): Float = (x(a) + x(b)) * 0.5f
    fun midY(a: Int, b: Int): Float = (y(a) + y(b)) * 0.5f

    fun dist(a: Int, b: Int): Float = hypot((x(a) - x(b)).toDouble(), (y(a) - y(b)).toDouble()).toFloat()

    /** True when the core joints needed to judge a move are visible enough. */
    fun hasTorso(minVis: Float = 0.35f): Boolean =
        v(Lm.LEFT_SHOULDER) > minVis && v(Lm.RIGHT_SHOULDER) > minVis &&
            v(Lm.LEFT_HIP) > minVis && v(Lm.RIGHT_HIP) > minVis

    /** Vertical torso length in normalized units; the scale every threshold is expressed in. */
    fun torso(): Float {
        val shoulderY = midY(Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER)
        val hipY = midY(Lm.LEFT_HIP, Lm.RIGHT_HIP)
        return abs(hipY - shoulderY).coerceAtLeast(0.02f)
    }

    companion object {
        fun empty(timestampMs: Long = 0L) =
            PoseSnapshot(timestampMs, FloatArray(Lm.COUNT * 2), FloatArray(Lm.COUNT))
    }
}

/** Wire format helpers: pose frames travel as a flat float list to keep JSON small. */
object PoseCodec {

    /**
     * The points the game actually reads: head, arms, hips, legs and feet. Eyes, ears, mouth,
     * knuckles and heels are never looked at, and dropping them halves what a phone has to encode
     * and push through the socket every frame.
     */
    val ESSENTIAL: IntArray = intArrayOf(
        Lm.NOSE,
        Lm.LEFT_SHOULDER, Lm.RIGHT_SHOULDER, Lm.LEFT_ELBOW, Lm.RIGHT_ELBOW, Lm.LEFT_WRIST, Lm.RIGHT_WRIST,
        Lm.LEFT_HIP, Lm.RIGHT_HIP, Lm.LEFT_KNEE, Lm.RIGHT_KNEE, Lm.LEFT_ANKLE, Lm.RIGHT_ANKLE,
        Lm.LEFT_FOOT_INDEX, Lm.RIGHT_FOOT_INDEX,
    )

    /** Unpacks a frame that only carries [indices] instead of all 33 points. */
    fun unpackSparse(timestampMs: Long, packed: List<Float>, indices: List<Int>): PoseSnapshot {
        val xy = FloatArray(Lm.COUNT * 2)
        val vis = FloatArray(Lm.COUNT)
        val n = minOf(indices.size, packed.size / 3)
        for (i in 0 until n) {
            val target = indices[i]
            if (target !in 0 until Lm.COUNT) continue
            xy[target * 2] = packed[i * 3]
            xy[target * 2 + 1] = packed[i * 3 + 1]
            vis[target] = packed[i * 3 + 2]
        }
        return PoseSnapshot(timestampMs, xy, vis)
    }

    fun pack(s: PoseSnapshot): List<Float> {
        val out = ArrayList<Float>(Lm.COUNT * 3)
        for (i in 0 until Lm.COUNT) {
            out.add(round3(s.x(i)))
            out.add(round3(s.y(i)))
            out.add(round2(s.v(i)))
        }
        return out
    }

    fun unpack(timestampMs: Long, packed: List<Float>): PoseSnapshot {
        val xy = FloatArray(Lm.COUNT * 2)
        val vis = FloatArray(Lm.COUNT)
        val n = minOf(Lm.COUNT, packed.size / 3)
        for (i in 0 until n) {
            xy[i * 2] = packed[i * 3]
            xy[i * 2 + 1] = packed[i * 3 + 1]
            vis[i] = packed[i * 3 + 2]
        }
        return PoseSnapshot(timestampMs, xy, vis)
    }

    private fun round3(f: Float) = (kotlin.math.round(f * 1000f) / 1000f)
    private fun round2(f: Float) = (kotlin.math.round(f * 100f) / 100f)
}
