package run.freefall.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpeechGateTest {
    private fun chunk(amplitude: Int, freq: Double = 300.0): ByteArray {
        val samples = 960
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (amplitude * sin(2 * PI * freq * i / 24000.0)).toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test fun quietChunksNeverStartUtterance() {
        val gate = SpeechGate()
        var sent = 0
        repeat(30) {
            val o = gate.feed(chunk(30))
            sent += o.chunks.size
            assertFalse(o.started)
            assertFalse(o.ended)
        }
        assertEquals(0, sent)
        assertFalse(gate.active)
    }

    @Test fun speechStartsWithPreRollAndEndsAfterSilence() {
        val gate = SpeechGate()
        // A click shorter than startChunks must not open an utterance.
        repeat(10) {
            val o = gate.feed(chunk(30))
            assertFalse(o.started)
        }
        val loud = chunk(4000)
        repeat(2) {
            val o = gate.feed(chunk(30))
            assertFalse(o.started)
        }
        val first = gate.feed(loud)
        assertFalse(first.started)
        val second = gate.feed(loud)
        assertFalse(second.started)
        val third = gate.feed(loud)
        assertTrue(third.started)
        assertFalse(third.ended)
        // 5 quiet pre-roll + 3 loud chunks came out together.
        assertEquals(8, third.chunks.size)
        assertTrue(gate.active)

        val quiet = chunk(30)
        var ended = false
        var spokenChunks = 0
        repeat(20) { i ->
            val o = gate.feed(quiet)
            spokenChunks += o.chunks.size
            if (i < 19) {
                assertFalse("must not end before quietChunks", o.ended)
            } else {
                ended = o.ended
            }
        }
        assertTrue(ended)
        assertEquals(20, spokenChunks)
        assertFalse(gate.active)
    }

    @Test fun shortClickDoesNotStart() {
        val gate = SpeechGate()
        repeat(2) {
            assertFalse(gate.feed(chunk(5000)).started)
        }
        assertFalse(gate.feed(chunk(30)).started)
        repeat(2) {
            assertFalse(gate.feed(chunk(5000)).started)
        }
        assertFalse(gate.active)
    }

    @Test fun beginFromBufferedStartsUtteranceAndEndsOnSilence() {
        val gate = SpeechGate(quietChunks = 3, maxChunks = 100)
        val pre = listOf(chunk(4000), chunk(4000))
        val out = gate.beginFromBuffered(pre)
        assertTrue(out.started)
        assertTrue(gate.active)
        assertEquals(2, out.chunks.size)
        val quiet = chunk(30)
        assertFalse(gate.feed(quiet).ended)
        assertFalse(gate.feed(quiet).ended)
        assertTrue(gate.feed(quiet).ended)
        assertFalse(gate.active)
    }

    @Test fun maxChunksEndsLongUtteranceAndResetClears() {
        val gate = SpeechGate(preRollChunks = 0, startChunks = 1, maxChunks = 5)
        val first = gate.feed(chunk(4000))
        assertTrue(first.started)
        var ended = false
        repeat(10) {
            if (ended) return@repeat
            val o = gate.feed(chunk(4000))
            if (o.ended) ended = true
        }
        assertTrue(ended)
        assertFalse(gate.active)
        gate.reset()
        assertFalse(gate.feed(chunk(30)).started)
    }
}
