// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import it.manentlabs.app.audio.PcmSink
import it.manentlabs.app.audio.PcmStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushToTalkTest {
    private class FakePcmStream : PcmStream {
        override val ready: StateFlow<Boolean> = MutableStateFlow(true)
        var sink: PcmSink? = null
        var stopped = false

        override fun start(sink: PcmSink): Boolean {
            this.sink = sink
            this.stopped = false
            return true
        }

        override fun stop() {
            stopped = true
            sink = null
        }

        fun emit(samples: ShortArray) {
            sink?.onPcm(samples)
        }
    }

    @Test
    fun `captures audio between press and release and caps at maxSamples`() {
        val stream = FakePcmStream()
        val ptt = PushToTalkRecorder(maxSamples = 10, minSamples = 3)
        assertTrue(ptt.start(stream))
        assertTrue(ptt.active)

        stream.emit(shortArrayOf(1, 2, 3, 4))
        stream.emit(shortArrayOf(5, 6, 7, 8, 9, 10, 11, 12))

        val pcm = ptt.stopAndTake()
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), pcm)
        assertFalse(ptt.active)
        assertTrue(stream.stopped)
    }

    @Test
    fun `drops glitches shorter than minSamples`() {
        val stream = FakePcmStream()
        val ptt = PushToTalkRecorder(maxSamples = 100, minSamples = 10)
        assertTrue(ptt.start(stream))
        stream.emit(shortArrayOf(1, 2, 3))
        assertNull(ptt.stopAndTake())
        assertTrue(stream.stopped)
    }

    @Test
    fun `tap-to-talk auto-completes after speech and silence`() {
        val stream = FakePcmStream()
        val detector = object : it.manentlabs.app.audio.VoiceDetector {
            override fun score(frame: ShortArray): Float = if (frame[0] > 0) 0.9f else 0.1f
            override fun reset() = Unit
            override fun close() = Unit
        }
        val ptt = PushToTalkRecorder(maxSamples = 160_000, minSamples = 512, endSilenceMs = 64, noSpeechMs = 500)
        var captured: ShortArray? = null
        assertTrue(ptt.start(stream, detector = detector) { captured = it })

        // 1 speech frame (512 samples) + 2 quiet frames (64 ms)
        stream.emit(ShortArray(512) { 100 })
        stream.emit(ShortArray(1024) { 0 })

        assertFalse(ptt.active)
        assertTrue(stream.stopped)
        assertTrue(captured != null && captured!!.size == 1536)
    }
}
