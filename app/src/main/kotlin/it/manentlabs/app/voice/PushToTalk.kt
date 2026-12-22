// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.util.Log
import it.manentlabs.app.audio.AudioHub
import it.manentlabs.app.audio.PcmFormat
import it.manentlabs.app.audio.PcmSink
import it.manentlabs.app.audio.PcmStream
import it.manentlabs.app.audio.VoiceDetector
import it.manentlabs.app.audio.WearablePcmStream
import it.manentlabs.app.recording.VoiceDetectors
import it.manentlabs.app.voice.capture.CapturePolicy
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure PCM accumulator for wearable button voice commands:
 * - Hold-to-talk: [start] on press, [stopAndTake] on release.
 * - Tap-to-talk: [start] with an optional [VoiceDetector] + [onAutoComplete] so
 *   a single click starts listening and automatically ends after [endSilenceMs]
 *   of silence (or immediately if the wearer taps again via [stopAndTake]).
 */
class PushToTalkRecorder(
    private val maxSamples: Int = PcmFormat.SAMPLE_RATE * MAX_SECONDS,
    private val minSamples: Int = PcmFormat.SAMPLE_RATE / 5, // 200 ms minimum
    private val endSilenceMs: Long = CapturePolicy.END_SILENCE_MS,
    private val noSpeechMs: Long = CapturePolicy.NO_SPEECH_MS,
) {
    private val lock = Any()
    private var activeStream: PcmStream? = null
    private var activeDetector: VoiceDetector? = null
    private var buffer = ShortArray(0)
    private var length = 0

    val active: Boolean get() = synchronized(lock) { activeStream != null }

    fun start(
        stream: PcmStream,
        detector: VoiceDetector? = null,
        onAutoComplete: ((ShortArray?) -> Unit)? = null,
    ): Boolean {
        cancel()
        synchronized(lock) {
            buffer = ShortArray(maxSamples)
            length = 0
        }

        val voiceFrame = ShortArray(VoiceDetector.FRAME_SAMPLES)
        var voiceFilled = 0
        var heardSpeech = false
        var silenceSamples = 0L

        val started = stream.start(
            object : PcmSink {
                override fun onPcm(pcm: ShortArray) {
                    var autoResult: Pair<Boolean, ShortArray?>? = null
                    var streamToStop: PcmStream? = null
                    var detectorToClose: VoiceDetector? = null

                    synchronized(lock) {
                        if (activeStream !== stream) return
                        val space = buffer.size - length
                        val n = minOf(pcm.size, space)
                        if (n > 0) {
                            pcm.copyInto(buffer, length, 0, n)
                            length += n
                        }

                        if (detector != null && onAutoComplete != null) {
                            var i = 0
                            while (i < pcm.size && autoResult == null) {
                                val take = minOf(pcm.size - i, voiceFrame.size - voiceFilled)
                                pcm.copyInto(voiceFrame, voiceFilled, i, i + take)
                                voiceFilled += take
                                i += take
                                if (voiceFilled == voiceFrame.size) {
                                    voiceFilled = 0
                                    val prob = detector.score(voiceFrame)
                                    when {
                                        prob >= CapturePolicy.SPEECH_START -> {
                                            heardSpeech = true
                                            silenceSamples = 0
                                        }
                                        prob < CapturePolicy.SPEECH_END || !heardSpeech -> {
                                            silenceSamples += VoiceDetector.FRAME_SAMPLES
                                        }
                                    }
                                    val silenceMs = PcmFormat.samplesToMs(silenceSamples)
                                    when {
                                        heardSpeech && silenceMs >= endSilenceMs -> {
                                            val taken = if (length >= minSamples) buffer.copyOf(length) else null
                                            autoResult = true to taken
                                        }
                                        !heardSpeech && silenceMs >= noSpeechMs -> {
                                            autoResult = true to null
                                        }
                                    }
                                }
                            }
                        }

                        if (autoResult == null && length >= buffer.size && onAutoComplete != null) {
                            val taken = if (heardSpeech || detector == null) buffer.copyOf(length) else null
                            autoResult = true to taken
                        }

                        if (autoResult != null) {
                            streamToStop = activeStream
                            detectorToClose = activeDetector
                            activeStream = null
                            activeDetector = null
                            length = 0
                            buffer = ShortArray(0)
                        }
                    }

                    if (autoResult != null) {
                        streamToStop?.stop()
                        detectorToClose?.close()
                        onAutoComplete?.invoke(autoResult!!.second)
                    }
                }

                override fun onLinkLost() {
                    var detectorToClose: VoiceDetector? = null
                    synchronized(lock) {
                        if (activeStream === stream) {
                            detectorToClose = activeDetector
                            activeStream = null
                            activeDetector = null
                            length = 0
                            buffer = ShortArray(0)
                        }
                    }
                    detectorToClose?.close()
                }
            },
        )
        if (!started) {
            detector?.close()
            synchronized(lock) {
                buffer = ShortArray(0)
                length = 0
            }
            return false
        }
        synchronized(lock) {
            activeStream = stream
            activeDetector = detector
        }
        return true
    }

    /** Stops recording and returns the captured PCM, or null if too short / not active. */
    fun stopAndTake(): ShortArray? {
        val (stream, detector, pcm) = synchronized(lock) {
            val s = activeStream ?: return null
            val d = activeDetector
            activeStream = null
            activeDetector = null
            val taken = if (length >= minSamples) buffer.copyOf(length) else null
            length = 0
            buffer = ShortArray(0)
            Triple(s, d, taken)
        }
        stream.stop()
        detector?.close()
        return pcm
    }

    fun cancel() {
        val (stream, detector) = synchronized(lock) {
            val s = activeStream
            val d = activeDetector
            activeStream = null
            activeDetector = null
            length = 0
            buffer = ShortArray(0)
            s to d
        }
        stream?.stop()
        detector?.close()
    }

    companion object {
        const val MAX_SECONDS = 12
    }
}

/** Hilt singleton bridging [AudioHub] to [PushToTalkRecorder] for wearable PTT / 1-click commands. */
@Singleton
class WearablePushToTalk @Inject constructor(
    private val hub: AudioHub,
    private val detectors: VoiceDetectors,
) {
    private enum class Mode { NONE, HOLD, TAP }

    private val recorder = PushToTalkRecorder()
    @Volatile private var mode = Mode.NONE

    val tapActive: Boolean get() = mode == Mode.TAP && recorder.active

    fun beginHold(): Boolean {
        val ok = recorder.start(WearablePcmStream(hub.open()))
        mode = if (ok) Mode.HOLD else Mode.NONE
        if (ok) Log.i(TAG, "Push-to-Talk (hold) started") else Log.w(TAG, "Push-to-Talk could not open wearable stream")
        return ok
    }

    fun beginTap(onAutoComplete: (ShortArray?) -> Unit): Boolean {
        val vad = detectors.create()
        val ok = recorder.start(WearablePcmStream(hub.open()), detector = vad) { pcm ->
            mode = Mode.NONE
            onAutoComplete(pcm)
        }
        mode = if (ok) Mode.TAP else Mode.NONE
        if (ok) Log.i(TAG, "Tap-to-Talk started (vad=${vad != null})") else Log.w(TAG, "Tap-to-Talk could not open wearable stream")
        return ok
    }

    /** Ends a hold-to-talk capture; ignores spurious RELEASED events emitted after a tap on stock Omi 3.0.21. */
    fun finishHold(): ShortArray? {
        if (mode != Mode.HOLD) return null
        mode = Mode.NONE
        val pcm = recorder.stopAndTake()
        Log.i(TAG, "Push-to-Talk (hold) finished (${pcm?.size ?: 0} samples)")
        return pcm
    }

    fun finishTap(): ShortArray? {
        if (mode != Mode.TAP) return null
        mode = Mode.NONE
        val pcm = recorder.stopAndTake()
        Log.i(TAG, "Tap-to-Talk finished manually (${pcm?.size ?: 0} samples)")
        return pcm
    }

    fun cancel() {
        mode = Mode.NONE
        recorder.cancel()
    }

    private companion object {
        const val TAG = "Manent:PTT"
    }
}
