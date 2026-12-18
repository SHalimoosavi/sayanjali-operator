package run.freefall.android.core

import kotlin.math.sqrt

/**
 * Client-side voice activity gate for continuous conversation. It consumes
 * 40 ms mono PCM16 chunks, only starts releasing chunks once speech has lasted
 * a few chunks (with the preceding chunks kept as pre-roll so the first word
 * is not cut off), and ends the utterance after enough quiet chunks.
 */
class SpeechGate(
    private val speechRms: Double = 700.0,
    private val quietChunks: Int = 20,
    private val startChunks: Int = 3,
    private val preRollChunks: Int = 5,
    private val maxChunks: Int = 750,
) {
    data class Output(val chunks: List<ByteArray>, val started: Boolean, val ended: Boolean)

    private val ring = ArrayDeque<ByteArray>()
    private var speaking = false
    private var loudRun = 0
    private var quietRun = 0
    private var total = 0
    private var floor = 120.0

    val active: Boolean get() = speaking

    /** Starts an utterance from already captured chunks (voice barge-in pre-roll). */
    fun beginFromBuffered(chunks: List<ByteArray>): Output {
        ring.clear()
        speaking = true
        loudRun = 0
        quietRun = 0
        total = chunks.size
        return Output(chunks, started = true, ended = false)
    }

    fun reset() {
        ring.clear()
        speaking = false
        loudRun = 0
        quietRun = 0
        total = 0
        floor = 120.0
    }

    fun feed(chunk: ByteArray): Output {
        val rms = rms(chunk)
        val threshold = maxOf(speechRms, floor * 4.0)
        if (!speaking) {
            // Adapt to steady background noise while quiet, never to speech.
            if (rms < threshold) floor = floor * 0.95 + rms * 0.05
            ring.addLast(chunk)
            while (ring.size > preRollChunks + startChunks) ring.removeFirst()
            if (rms > threshold) {
                loudRun++
                if (loudRun >= startChunks) {
                    speaking = true
                    quietRun = 0
                    total = ring.size
                    val out = ring.toList()
                    ring.clear()
                    return Output(out, started = true, ended = false)
                }
            } else {
                loudRun = 0
            }
            return Output(emptyList(), false, false)
        }
        total++
        if (rms > threshold) quietRun = 0 else quietRun++
        if (quietRun >= quietChunks || total >= maxChunks) {
            speaking = false
            loudRun = 0
            quietRun = 0
            total = 0
            ring.clear()
            return Output(listOf(chunk), false, true)
        }
        return Output(listOf(chunk), false, false)
    }

    private fun rms(chunk: ByteArray): Double {
        val n = chunk.size / 2
        if (n == 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < chunk.size) {
            val s = ((chunk[i + 1].toInt() shl 8) or (chunk[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        return sqrt(sum / n)
    }
}
