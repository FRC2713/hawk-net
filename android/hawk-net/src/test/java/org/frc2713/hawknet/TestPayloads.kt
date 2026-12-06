package org.frc2713.hawknet

import java.util.zip.Deflater
import kotlin.random.Random

private const val PAD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

/**
 * Deterministic JSON-safe filler whose raw-DEFLATE size is at least [targetDeflatedBytes].
 *
 * Record plaintext is DEFLATE-compressed before sealing, so `"x".repeat(n)` padding collapses to a few
 * bytes on the wire. Tests that reason about Relay Buffer byte caps use this to keep ~[targetDeflatedBytes]
 * of sealed payload per Record.
 */
internal fun incompressiblePad(targetDeflatedBytes: Int, seed: Int = targetDeflatedBytes): String {
    val random = Random(seed)
    val sb = StringBuilder()
    // Base62 carries ~5.95 bits/char, so ~1.35 chars per deflated byte; grow until the target is met.
    while (true) {
        val needed = (targetDeflatedBytes * 1.35).toInt() + 16 - sb.length
        repeat(maxOf(needed, 16)) { sb.append(PAD_ALPHABET[random.nextInt(PAD_ALPHABET.length)]) }
        if (deflatedSize(sb.toString().toByteArray(Charsets.UTF_8)) >= targetDeflatedBytes) return sb.toString()
    }
}

private fun deflatedSize(input: ByteArray): Int {
    val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
    try {
        deflater.setInput(input)
        deflater.finish()
        val buf = ByteArray(input.size + 64)
        var total = 0
        while (!deflater.finished()) total += deflater.deflate(buf)
        return total
    } finally {
        deflater.end()
    }
}
