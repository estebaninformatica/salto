package com.salto.tv

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.util.Log
import com.salto.core.Soundtrack
import java.io.File

/**
 * Background music, synthesized on the device the first time the app runs.
 *
 * Same reasoning as the sound effects: no audio files in the APK, and the loops can be tuned by
 * editing numbers in [Soundtrack] — which lives in the pure-Kotlin module and is covered by tests.
 * Two loops on the same chords, so moving between the menu and a run does not sound like changing
 * games, and the game loop speeds up a little as the level climbs.
 */
class Music(context: Context) {

    enum class Track { MENU, GAME }

    private val dir = File(context.cacheDir, "music").apply { mkdirs() }
    private var player: MediaPlayer? = null
    private var current: Track? = null
    private var pending: Track? = null
    private var speed = 1f

    @Volatile
    private var ready = false

    var enabled: Boolean = true
        private set

    init {
        Thread({ prepareFiles() }, "salto-music").apply { isDaemon = true }.start()
    }

    private fun prepareFiles() {
        try {
            for (track in Track.entries) {
                val file = fileFor(track)
                if (file.exists() && file.length() > 100_000) continue
                val bytes = Soundtrack.render(
                    if (track == Track.GAME) Soundtrack.Track.GAME else Soundtrack.Track.MENU,
                )
                file.writeBytes(bytes)
                Log.i(TAG, "generé ${file.name} (${bytes.size / 1024} kB)")
            }
            ready = true
            pending?.let { play(it) }
        } catch (e: Exception) {
            Log.w(TAG, "no pude generar la música", e)
        }
    }

    private fun fileFor(track: Track) = File(dir, "${track.name.lowercase()}-v1.wav")

    @Synchronized
    fun play(track: Track) {
        if (!enabled) return
        if (!ready) {
            pending = track
            return
        }
        if (current == track && player?.isPlaying == true) return
        stopPlayer()
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                setDataSource(fileFor(track).absolutePath)
                isLooping = true
                setVolume(VOLUME, VOLUME)
                prepare()
                start()
                applySpeed(this)
            }
            current = track
        } catch (e: Exception) {
            Log.w(TAG, "no pude reproducir $track", e)
        }
    }

    /** The run gets slightly faster and brighter as the level climbs. */
    fun setLevel(level: Int) {
        val target = 1f + (level - 1).coerceIn(0, 8) * 0.018f
        if (kotlin.math.abs(target - speed) < 0.005f) return
        speed = target
        player?.let { applySpeed(it) }
    }

    private fun applySpeed(mp: MediaPlayer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (current != Track.GAME) return
        try {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = PlaybackParams().setSpeed(speed)
            if (!wasPlaying) mp.pause()
        } catch (e: Exception) {
            Log.w(TAG, "sin control de velocidad", e)
        }
    }

    @Synchronized
    fun toggle(): Boolean {
        enabled = !enabled
        if (enabled) current?.let { play(it) } ?: play(Track.MENU) else stopPlayer()
        return enabled
    }

    @Synchronized
    fun pause() {
        runCatching { player?.takeIf { it.isPlaying }?.pause() }
    }

    @Synchronized
    fun resume() {
        if (!enabled) return
        runCatching { player?.takeIf { !it.isPlaying }?.start() } .onFailure { current?.let { play(it) } }
    }

    @Synchronized
    fun release() {
        stopPlayer()
        current = null
    }

    private fun stopPlayer() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }

    private companion object {
        const val TAG = "SaltoMusic"
        const val VOLUME = 0.42f
    }
}
