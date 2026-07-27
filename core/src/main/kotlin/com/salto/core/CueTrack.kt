package com.salto.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A fixed choreography: "at 12.4s the player has to duck, at 13.1s throw a punch".
 *
 * This is the seam for the next step of the product — routines built on top of existing
 * YouTube workout videos. The TV plays the video, the cue list drives the obstacles, and the
 * exact same [GameEngine] judges the moves, so nothing about the gameplay has to change:
 * point [CueTrack.youtubeId] at the video and hand the track to [CueTrackSource].
 */
@Serializable
data class CueTrack(
    val id: String,
    val title: String,
    val author: String = "",
    /** Set once the routine is backed by a video. Null means "no video, just the cue list". */
    val youtubeId: String? = null,
    val durationMs: Long,
    val bpm: Int? = null,
    val cues: List<Cue>,
) {
    @Serializable
    data class Cue(
        /** When the move must land, in ms from the start of the routine/video. */
        val atMs: Long,
        val kind: ObstacleKind,
        val note: String = "",
    )

    fun sorted(): CueTrack = copy(cues = cues.sortedBy { it.atMs })

    companion object {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        fun parse(text: String): CueTrack = json.decodeFromString<CueTrack>(text).sorted()

        fun parseList(text: String): List<CueTrack> =
            json.decodeFromString<List<CueTrack>>(text).map { it.sorted() }

        /** Builds a steady routine from a beat grid — handy for authoring and for demos. */
        fun fromBeats(
            id: String,
            title: String,
            bpm: Int,
            pattern: List<ObstacleKind>,
            beats: Int,
            startMs: Long = 2000L,
            youtubeId: String? = null,
        ): CueTrack {
            val beatMs = (60_000.0 / bpm).toLong()
            val cues = (0 until beats).map { i ->
                Cue(atMs = startMs + i * beatMs * 2, kind = pattern[i % pattern.size])
            }
            return CueTrack(
                id = id,
                title = title,
                youtubeId = youtubeId,
                durationMs = startMs + beats * beatMs * 2 + 3000L,
                bpm = bpm,
                cues = cues,
            )
        }
    }
}
