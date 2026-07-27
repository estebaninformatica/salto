package com.salto.core

import kotlin.random.Random

/**
 * The 4-character code the TV shows and the player types on their phone. Characters that are
 * easy to mix up on a TV from three metres away (0/O, 1/I, 5/S) are left out of the alphabet.
 */
object PairingCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRTUVWXY2346789"
    const val LENGTH = 4

    fun generate(rng: Random = Random.Default): String =
        (1..LENGTH).map { ALPHABET[rng.nextInt(ALPHABET.length)] }.joinToString("")

    fun normalize(input: String): String = input.uppercase()
        .filter { it.isLetterOrDigit() }
        .take(LENGTH)

    fun matches(expected: String, received: String): Boolean =
        normalize(expected).isNotEmpty() && normalize(expected) == normalize(received)
}
