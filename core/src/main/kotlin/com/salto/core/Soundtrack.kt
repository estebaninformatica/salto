package com.salto.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The music, synthesized instead of shipped.
 *
 * A loop written as samples costs a few hundred lines and no megabytes, it can be tuned by editing
 * numbers, and — because this lives in the pure-Kotlin module — it can be tested: the rhythm grid
 * and the levels are asserted like any other logic.
 *
 * Two loops: a calm one for the menus and a driving one for a run, both on the same chords so the
 * switch never sounds like a different game.
 */
object Soundtrack {

    enum class Track { MENU, GAME }

    const val SAMPLE_RATE = 44100
    const val BARS = 8
    private const val BEATS_PER_BAR = 4

    /** i-vi-III-VII in A minor: dark but moving, the usual synthwave engine. */
    private val CHORDS = listOf(
        intArrayOf(57, 60, 64), // Am
        intArrayOf(53, 57, 60), // F
        intArrayOf(48, 55, 64), // C
        intArrayOf(55, 59, 62), // G
    )

    fun render(track: Track, bpm: Int = 118): ByteArray {
        val beat = 60.0 / bpm
        val total = (BARS * BEATS_PER_BAR * beat * SAMPLE_RATE).toInt()
        val mix = FloatArray(total)
        val rng = Rng(2024)

        for (bar in 0 until BARS) {
            val chord = CHORDS[bar % CHORDS.size]
            val barStart = bar * BEATS_PER_BAR * beat

            pad(mix, barStart, beat * BEATS_PER_BAR, chord, if (track == Track.GAME) 0.10f else 0.16f)

            for (step in 0 until BEATS_PER_BAR * 4) { // sixteenths
                val at = barStart + step * beat / 4.0
                val onBeat = step % 4 == 0
                val beatIndex = step / 4

                if (track == Track.GAME) {
                    if (onBeat) kick(mix, at, 0.85f)
                    if (onBeat && (beatIndex == 1 || beatIndex == 3)) clap(mix, at, 0.45f, rng)
                    if (step % 2 == 0) hat(mix, at, if (onBeat) 0.16f else 0.11f, rng)
                    // Eighth-note bass pulse, dropping an octave on the off-beats for movement.
                    if (step % 2 == 0) {
                        val note = chord[0] - if (step % 8 == 4) 12 else 0
                        bass(mix, at, beat / 2.2, midi(note), 0.42f)
                    }
                }

                // Arpeggio: the melodic thread, sparser in the menu.
                val arpEvery = if (track == Track.GAME) 2 else 4
                if (step % arpEvery == 0) {
                    val note = chord[(step / arpEvery) % chord.size] + 12
                    arp(mix, at, midi(note), if (track == Track.GAME) 0.20f else 0.16f)
                }
            }
        }

        normalize(mix, if (track == Track.GAME) 0.86f else 0.62f)
        return wav(mix)
    }

    // ---------------------------------------------------------------- voices

    /** Swept sine: the thump that carries the beat. */
    private fun kick(mix: FloatArray, at: Double, gain: Float) {
        val n = (0.34 * SAMPLE_RATE).toInt()
        var phase = 0.0
        forEachSample(mix, at, n) { i, index ->
            val t = i / SAMPLE_RATE.toDouble()
            val freq = 45.0 + 105.0 * exp(-t * 26.0)
            phase += 2 * PI * freq / SAMPLE_RATE
            val env = exp(-t * 8.5) * (1 - exp(-t * 900))
            mix[index] += (sin(phase) * env * gain).toFloat()
        }
    }

    private fun clap(mix: FloatArray, at: Double, gain: Float, rng: Rng) {
        val n = (0.22 * SAMPLE_RATE).toInt()
        forEachSample(mix, at, n) { i, index ->
            val t = i / SAMPLE_RATE.toDouble()
            // Three quick bursts: what makes a clap read as a clap and not as noise.
            val burst = if (t < 0.012 || (t in 0.018..0.028) || (t in 0.034..0.046)) 1.0 else exp(-(t - 0.05) * 26.0)
            val env = exp(-t * 12.0) * burst.coerceIn(0.0, 1.0)
            mix[index] += (rng.noise() * env * gain).toFloat()
        }
    }

    private fun hat(mix: FloatArray, at: Double, gain: Float, rng: Rng) {
        val n = (0.06 * SAMPLE_RATE).toInt()
        var last = 0.0
        forEachSample(mix, at, n) { i, index ->
            val t = i / SAMPLE_RATE.toDouble()
            val white = rng.noise()
            val bright = white - last // crude high pass: keeps it metallic
            last = white
            mix[index] += (bright * exp(-t * 90.0) * gain).toFloat()
        }
    }

    /** Saw through a one-pole low pass: round enough not to fight the kick. */
    private fun bass(mix: FloatArray, at: Double, seconds: Double, freq: Double, gain: Float) {
        val n = (seconds * SAMPLE_RATE).toInt()
        var phase = 0.0
        var filtered = 0.0
        forEachSample(mix, at, n) { i, index ->
            val t = i / SAMPLE_RATE.toDouble()
            phase = (phase + freq / SAMPLE_RATE) % 1.0
            val saw = 2.0 * phase - 1.0
            filtered += (saw - filtered) * 0.18
            val env = (1 - exp(-t * 400)) * exp(-t * 5.0)
            mix[index] += (filtered * env * gain).toFloat()
        }
    }

    /** Triangle blip with two echo taps, the part you end up humming. */
    private fun arp(mix: FloatArray, at: Double, freq: Double, gain: Float) {
        for ((tap, level) in listOf(0.0 to 1.0, 0.19 to 0.34, 0.38 to 0.13)) {
            val n = (0.26 * SAMPLE_RATE).toInt()
            var phase = 0.0
            forEachSample(mix, at + tap, n) { i, index ->
                val t = i / SAMPLE_RATE.toDouble()
                phase = (phase + freq / SAMPLE_RATE) % 1.0
                val triangle = 4.0 * abs(phase - 0.5) - 1.0
                val env = (1 - exp(-t * 700)) * exp(-t * 11.0)
                mix[index] += (triangle * env * gain * level).toFloat()
            }
        }
    }

    /** Three detuned saws holding the chord underneath everything. */
    private fun pad(mix: FloatArray, at: Double, seconds: Double, chord: IntArray, gain: Float) {
        val n = (seconds * SAMPLE_RATE).toInt()
        val phases = DoubleArray(chord.size * 2)
        forEachSample(mix, at, n) { i, index ->
            val t = i / SAMPLE_RATE.toDouble()
            val fade = (1 - exp(-t * 6.0)) * exp(-t * 0.35)
            var value = 0.0
            for ((v, note) in chord.withIndex()) {
                val freq = midi(note - 12)
                for (detune in 0..1) {
                    val idx = v * 2 + detune
                    phases[idx] = (phases[idx] + freq * (1.0 + detune * 0.004) / SAMPLE_RATE) % 1.0
                    value += (2.0 * phases[idx] - 1.0)
                }
            }
            mix[index] += (value / (chord.size * 2) * fade * gain).toFloat()
        }
    }

    // ---------------------------------------------------------------- plumbing

    private inline fun forEachSample(mix: FloatArray, at: Double, count: Int, body: (Int, Int) -> Unit) {
        val start = (at * SAMPLE_RATE).toInt()
        for (i in 0 until count) {
            val index = start + i
            if (index >= mix.size) return // the loop does not bleed past its end
            if (index >= 0) body(i, index)
        }
    }

    private fun midi(note: Int): Double = 440.0 * Math.pow(2.0, (note - 69) / 12.0)

    private fun normalize(mix: FloatArray, peak: Float) {
        var max = 0f
        for (sample in mix) max = maxOf(max, abs(sample))
        if (max < 1e-6f) return
        val scale = peak / max
        for (i in mix.indices) mix[i] *= scale
    }

    private fun wav(mix: FloatArray): ByteArray {
        val dataSize = mix.size * 2
        val out = java.io.ByteArrayOutputStream(44 + dataSize)
        fun ascii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun int32(v: Int) = out.write(
            byteArrayOf(
                (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
            ),
        )
        fun int16(v: Int) = out.write(byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte()))

        ascii("RIFF"); int32(36 + dataSize); ascii("WAVE")
        ascii("fmt "); int32(16); int16(1); int16(1)
        int32(SAMPLE_RATE); int32(SAMPLE_RATE * 2); int16(2); int16(16)
        ascii("data"); int32(dataSize)
        for (sample in mix) int16((sample.coerceIn(-1f, 1f) * 32767).toInt())
        return out.toByteArray()
    }

    /** Deterministic noise: the same loop every run, so it can be tested. */
    private class Rng(seed: Long) {
        private var state = seed
        fun noise(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toDouble() / Int.MAX_VALUE) - 1.0
        }
    }

    /** Root-mean-square level of a rendered track, used by the tests. */
    fun rms(wav: ByteArray): Double {
        var sum = 0.0
        var count = 0
        var i = 44
        while (i + 1 < wav.size) {
            val sample = ((wav[i + 1].toInt() shl 8) or (wav[i].toInt() and 0xFF)).toShort().toInt()
            sum += (sample / 32768.0) * (sample / 32768.0)
            count++
            i += 2
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }
}
