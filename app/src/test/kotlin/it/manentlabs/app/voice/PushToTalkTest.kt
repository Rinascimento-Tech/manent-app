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
}
