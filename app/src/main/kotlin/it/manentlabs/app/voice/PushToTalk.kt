// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.util.Log
import it.manentlabs.app.audio.AudioHub
import it.manentlabs.app.audio.PcmFormat
import it.manentlabs.app.audio.PcmSink
import it.manentlabs.app.audio.PcmStream
import it.manentlabs.app.audio.WearablePcmStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure PCM accumulator for Push-to-Talk button presses: records 16 kHz mono
 * audio from [start] until [stopAndTake], capped at [MAX_SECONDS].
 */
class PushToTalkRecorder(
    private val maxSamples: Int = PcmFormat.SAMPLE_RATE * MAX_SECONDS,
    private val minSamples: Int = PcmFormat.SAMPLE_RATE / 5, // 200 ms minimum
) {
    private val lock = Any()
    private var activeStream: PcmStream? = null
    private var buffer = ShortArray(0)
    private var length = 0

    val active: Boolean get() = synchronized(lock) { activeStream != null }

    fun start(stream: PcmStream): Boolean {
        val old = synchronized(lock) {
            val prev = activeStream
            activeStream = null
            buffer = ShortArray(maxSamples)
            length = 0
            prev
        }
        old?.stop()

        val started = stream.start(
            object : PcmSink {
                override fun onPcm(pcm: ShortArray) {
                    synchronized(lock) {
                        if (activeStream !== stream) return
                        val space = buffer.size - length
                        if (space <= 0) return
                        val n = minOf(pcm.size, space)
                        pcm.copyInto(buffer, length, 0, n)
                        length += n
                    }
                }

                override fun onLinkLost() {
                    synchronized(lock) {
                        if (activeStream === stream) {
                            activeStream = null
                            length = 0
                        }
                    }
                }
            },
        )
        if (!started) return false
        synchronized(lock) { activeStream = stream }
        return true
    }

    /** Stops recording and returns the captured PCM, or null if too short / not active. */
    fun stopAndTake(): ShortArray? {
        val (stream, pcm) = synchronized(lock) {
            val s = activeStream ?: return null
            activeStream = null
            val taken = if (length >= minSamples) buffer.copyOf(length) else null
            length = 0
            buffer = ShortArray(0)
            s to taken
        }
        stream.stop()
        return pcm
    }

    fun cancel() {
        val stream = synchronized(lock) {
            val s = activeStream
            activeStream = null
            length = 0
            buffer = ShortArray(0)
            s
        }
        stream?.stop()
    }

    companion object {
        const val MAX_SECONDS = 15
    }
}

/** Hilt singleton bridging [AudioHub] to [PushToTalkRecorder] for wearable PTT button events. */
@Singleton
class WearablePushToTalk @Inject constructor(
    private val hub: AudioHub,
) {
    private val recorder = PushToTalkRecorder()

    fun begin(): Boolean {
        val ok = recorder.start(WearablePcmStream(hub.open()))
        if (ok) Log.i(TAG, "Push-to-Talk started") else Log.w(TAG, "Push-to-Talk could not open wearable stream")
        return ok
    }

    fun finish(): ShortArray? {
        val pcm = recorder.stopAndTake()
        Log.i(TAG, "Push-to-Talk released (${pcm?.size ?: 0} samples)")
        return pcm
    }

    fun cancel() = recorder.cancel()

    private companion object {
        const val TAG = "Manent:PTT"
    }
}
