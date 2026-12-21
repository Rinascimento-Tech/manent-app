// SPDX-License-Identifier: MIT

package it.manentlabs.app.audio

import android.util.Log
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * A live stream of 16 kHz mono 16-bit PCM frames for wake-word and command listening.
 * Can come from a decoded wearable link or directly from a headset microphone.
 */
interface PcmStream {
    /** Whether the underlying audio source is available right now. */
    val ready: StateFlow<Boolean>

    /** Starts sending PCM chunks to [sink]; false when the source cannot open now. */
    fun start(sink: PcmSink): Boolean

    /** Stops sending frames. Safe to call when nothing streams. */
    fun stop()
}

interface PcmSink {
    /** One chunk of 16 kHz mono 16-bit PCM samples. Must return quickly. */
    fun onPcm(pcm: ShortArray)

    /** The audio source went away mid-stream. No more frames come until [PcmStream.start] again. */
    fun onLinkLost()
}

/**
 * Adapts a [WearableAudio] Opus stream into a [PcmStream] by decoding each 20 ms packet
 * on a dedicated single-thread executor so the wearable's BLE callback returns immediately
 * and never blocks other [AudioHub] listeners.
 */
class WearablePcmStream(private val wearable: WearableAudio) : PcmStream {
    private val lock = Any()
    private var worker: ExecutorService? = null
    private var decoder: OpusDecoder? = null

    override val ready: StateFlow<Boolean> get() = wearable.ready

    override fun start(sink: PcmSink): Boolean {
        val d = try {
            OpusDecoder()
        } catch (e: Exception) {
            Log.e(TAG, "No Opus decoder for voice commands", e)
            return false
        }
        val exec = Executors.newSingleThreadExecutor { Thread(it, THREAD_NAME) }
        synchronized(lock) {
            decoder = d
            worker = exec
        }
        val started = wearable.start(object : AudioSink {
            override fun onFrame(opus: ByteArray, receivedAtMs: Long) {
                val copy = opus.copyOf()
                offer(exec) {
                    val pcm = d.decode(copy)
                    if (pcm != null && pcm.isNotEmpty()) sink.onPcm(pcm)
                }
            }

            override fun onLinkLost() {
                offer(exec) {
                    runCatching { d.close() }
                    sink.onLinkLost()
                }
                synchronized(lock) {
                    if (worker === exec) {
                        worker = null
                        decoder = null
                    }
                }
                exec.shutdown()
            }
        })
        if (!started) {
            synchronized(lock) {
                if (worker === exec) {
                    worker = null
                    decoder = null
                }
            }
            exec.execute { runCatching { d.close() } }
            exec.shutdown()
            return false
        }
        return true
    }

    override fun stop() {
        wearable.stop()
        val (exec, d) = synchronized(lock) {
            val pair = worker to decoder
            worker = null
            decoder = null
            pair
        }
        if (exec != null) {
            offer(exec) { if (d != null) runCatching { d.close() } }
            exec.shutdown()
        } else if (d != null) {
            runCatching { d.close() }
        }
    }

    private fun offer(exec: ExecutorService, task: () -> Unit) {
        try {
            exec.execute {
                try {
                    task()
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Decoding wearable frame failed", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Late frame after stop; ignore.
        }
    }

    private companion object {
        const val TAG = "Manent:WearablePcm"
        const val THREAD_NAME = "manent-wearable-decode"
    }
}
