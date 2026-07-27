package com.salto.tv

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import java.io.File
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * All the game audio, synthesized at first launch into small WAV files and played through a
 * SoundPool. Generating the sounds in code keeps the APK free of binary assets and lets the
 * arcade bleeps be tuned by editing numbers.
 */
class Sfx(context: Context) {

    enum class Kind { PERFECT, GOOD, MISS, LEVEL, START, OVER, TICK, PAIR }

    private val pool = SoundPool.Builder()
        .setMaxStreams(8)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()

    private val ids = HashMap<Kind, Int>()

    init {
        val dir = File(context.cacheDir, "sfx").apply { mkdirs() }
        for (kind in Kind.entries) {
            try {
                val file = File(dir, "${kind.name.lowercase()}.wav")
                if (!file.exists() || file.length() < 64) file.writeBytes(render(kind))
                ids[kind] = pool.load(file.absolutePath, 1)
            } catch (e: Exception) {
                Log.w("SaltoSfx", "could not prepare $kind", e)
            }
        }
    }

    fun play(kind: Kind, volume: Float = 1f) {
        val id = ids[kind] ?: return
        pool.play(id, volume.coerceIn(0f, 1f), volume.coerceIn(0f, 1f), 1, 0, 1f)
    }

    fun release() = pool.release()

    // ------------------------------------------------------------------ synthesis

    private class Note(
        val freq: Double,
        val endFreq: Double = freq,
        val ms: Int = 90,
        val gain: Double = 0.7,
        val bright: Boolean = false,
        val noise: Double = 0.0,
    )

    private fun voice(kind: Kind): List<Note> = when (kind) {
        // Rising major arpeggio: unmistakably a reward.
        Kind.PERFECT -> listOf(
            Note(880.0, 880.0, 70, 0.65, bright = true),
            Note(1174.7, 1174.7, 70, 0.65, bright = true),
            Note(1568.0, 1720.0, 150, 0.7, bright = true),
        )
        Kind.GOOD -> listOf(Note(659.3, 880.0, 110, 0.55, bright = true))
        Kind.MISS -> listOf(
            Note(233.0, 110.0, 240, 0.75, noise = 0.35),
            Note(98.0, 82.0, 180, 0.5),
        )
        Kind.LEVEL -> listOf(
            Note(523.3, 523.3, 55, 0.6, bright = true),
            Note(659.3, 659.3, 55, 0.6, bright = true),
            Note(784.0, 784.0, 55, 0.6, bright = true),
            Note(1046.5, 1046.5, 180, 0.7, bright = true),
        )
        Kind.START -> listOf(Note(300.0, 900.0, 280, 0.6, bright = true))
        Kind.OVER -> listOf(
            Note(440.0, 415.0, 190, 0.6),
            Note(349.2, 330.0, 190, 0.6),
            Note(261.6, 233.0, 420, 0.65),
        )
        Kind.TICK -> listOf(Note(1200.0, 1200.0, 45, 0.35, bright = true))
        Kind.PAIR -> listOf(
            Note(700.0, 700.0, 60, 0.5, bright = true),
            Note(1050.0, 1050.0, 140, 0.55, bright = true),
        )
    }

    private fun render(kind: Kind): ByteArray {
        val notes = voice(kind)
        val total = notes.sumOf { it.ms } * SAMPLE_RATE / 1000
        val samples = ShortArray(total)
        var cursor = 0
        var rngState = 12345L
        for (note in notes) {
            val n = note.ms * SAMPLE_RATE / 1000
            for (i in 0 until n) {
                val t = i.toDouble() / SAMPLE_RATE
                val p = i.toDouble() / n
                val freq = note.freq + (note.endFreq - note.freq) * p
                // Quick attack, exponential decay: an arcade blip.
                val env = (1.0 - exp(-p * 60.0)) * exp(-p * 3.2)
                var value = sin(2 * PI * freq * t)
                if (note.bright) value += 0.35 * sin(4 * PI * freq * t)
                if (note.noise > 0.0) {
                    rngState = rngState * 6364136223846793005L + 1442695040888963407L
                    value += note.noise * ((rngState ushr 33).toDouble() / Int.MAX_VALUE - 0.5) * 2.0
                }
                val v = (value * env * note.gain * Short.MAX_VALUE * 0.55).coerceIn(
                    Short.MIN_VALUE.toDouble(),
                    Short.MAX_VALUE.toDouble(),
                )
                if (cursor + i < total) samples[cursor + i] = v.toInt().toShort()
            }
            cursor += n
        }
        return wav(samples)
    }

    private fun wav(samples: ShortArray): ByteArray {
        val dataSize = samples.size * 2
        val out = java.io.ByteArrayOutputStream(44 + dataSize)
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun int32(v: Int) = out.write(
            byteArrayOf(
                (v and 0xFF).toByte(),
                ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(),
                ((v shr 24) and 0xFF).toByte(),
            ),
        )
        fun int16(v: Int) = out.write(byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte()))

        ascii("RIFF"); int32(36 + dataSize); ascii("WAVE")
        ascii("fmt "); int32(16); int16(1); int16(1)
        int32(SAMPLE_RATE); int32(SAMPLE_RATE * 2); int16(2); int16(16)
        ascii("data"); int32(dataSize)
        for (s in samples) int16(s.toInt())
        return out.toByteArray()
    }

    private companion object {
        const val SAMPLE_RATE = 44100
    }
}
