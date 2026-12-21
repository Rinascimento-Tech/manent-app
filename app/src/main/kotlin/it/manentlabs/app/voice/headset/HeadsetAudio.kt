// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.headset

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.audio.PcmFormat
import it.manentlabs.app.audio.PcmSink
import it.manentlabs.app.audio.PcmStream
import it.manentlabs.app.voice.wakeword.WakeWordEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Kinds of external headset microphones supported for voice commands, in preference order. */
enum class HeadsetKind(val priority: Int, val usesBluetoothRouting: Boolean) {
    BLE_HEADSET(0, usesBluetoothRouting = true),
    USB_HEADSET(1, usesBluetoothRouting = false),
    WIRED_HEADSET(2, usesBluetoothRouting = false),
    BLUETOOTH_SCO(3, usesBluetoothRouting = true),
}

/** Snapshot of a connected headset microphone. */
data class HeadsetInfo(
    val id: Int,
    val name: String,
    val kind: HeadsetKind,
    val address: String? = null,
)

/** Picks the best headset input from [candidates], or null if none is connected. */
internal fun pickHeadset(candidates: List<HeadsetInfo>): HeadsetInfo? =
    candidates.minByOrNull { it.kind.priority }

/** Maps an Android [AudioDeviceInfo.getType] to a [HeadsetKind], or null if not a headset mic. */
internal fun headsetKindOf(deviceType: Int): HeadsetKind? = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET -> HeadsetKind.BLE_HEADSET
    deviceType == AudioDeviceInfo.TYPE_USB_HEADSET -> HeadsetKind.USB_HEADSET
    deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET -> HeadsetKind.WIRED_HEADSET
    deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> HeadsetKind.BLUETOOTH_SCO
    else -> null
}

/**
 * Streams 16 kHz mono 16-bit PCM from a connected headset microphone (Bluetooth SCO/LE Audio,
 * USB-C, or wired 3.5 mm) for wake-word and command listening.
 *
 * Tracks connected headsets via [AudioDeviceCallback]. When streaming from a Bluetooth headset,
 * activates the communication link (`setCommunicationDevice` on API 31+, `startBluetoothSco` on
 * API 26–30) and releases it cleanly on [stop].
 */
@Singleton
class HeadsetAudio @Inject constructor(
    @ApplicationContext private val context: Context,
) : PcmStream {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cleanup = Executors.newSingleThreadExecutor { Thread(it, "manent-headset-cleanup") }

    private val _connected = MutableStateFlow<HeadsetInfo?>(null)

    /** The currently connected headset, or null when no headset with a microphone is attached. */
    val connected: StateFlow<HeadsetInfo?> = _connected.asStateFlow()

    private val _ready = MutableStateFlow(false)

    /** True when a headset is connected and [Manifest.permission.RECORD_AUDIO] is granted. */
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val lock = Any()
    private var active: Session? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
            val removedIds = removedDevices?.map { it.id }?.toSet().orEmpty()
            if (removedIds.isEmpty()) return
            val lost = synchronized(lock) {
                active?.takeIf { it.deviceId in removedIds }?.also { active = null }
            }
            if (lost != null) {
                cleanup.execute { lost.abortAndNotifyLost() }
            }
        }
    }

    init {
        audio.registerAudioDeviceCallback(deviceCallback, mainHandler)
        refreshDevices()
    }

    /** Re-evaluates permissions and connected headsets (call on activity resume). */
    fun refresh() = refreshDevices()

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Three-tone ascending chime in the headset when a wake word is recognised. */
    fun cueHeard() {
        cleanup.execute { playChime() }
    }

    private fun playChime() {
        val pcm = wakeChimePcm
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(CHIME_SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(
            CHIME_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            Log.w(TAG, "Invalid AudioTrack minBufferSize ($minBuf)")
            return
        }
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, CHIME_SAMPLE_RATE / 4 * Short.SIZE_BYTES))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not create wake chime AudioTrack: ${e.message}")
            return
        }
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "Wake chime AudioTrack did not initialise (state=${track.state})")
                track.release()
                return
            }
            track.play()
            val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            Log.i(TAG, "Played wake chime (wrote $written/${pcm.size} samples)")
            Thread.sleep(CHIME_DRAIN_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not play wake chime: ${e.message}")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    override fun start(sink: PcmSink): Boolean {
        if (!hasMicPermission()) {
            Log.w(TAG, "RECORD_AUDIO not granted; cannot listen on headset")
            return false
        }
        val device = findPreferredInputDevice() ?: run {
            Log.i(TAG, "No headset input device available")
            return false
        }
        val kind = headsetKindOf(device.type) ?: return false
        val session = Session(device, kind, sink)
        val previous = synchronized(lock) {
            active.also { active = session }
        }
        previous?.stop()
        if (!session.start()) {
            synchronized(lock) {
                if (active === session) active = null
            }
            return false
        }
        return true
    }

    override fun stop() {
        val session = synchronized(lock) {
            active.also { active = null }
        }
        session?.stop()
    }

    private fun refreshDevices() {
        val devices = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val candidates = devices.mapNotNull { info ->
            val kind = headsetKindOf(info.type) ?: return@mapNotNull null
            HeadsetInfo(
                id = info.id,
                name = info.productName?.toString()?.trim().orEmpty(),
                kind = kind,
                address = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.address.takeIf { it.isNotBlank() } else null,
            )
        }
        val best = pickHeadset(candidates)
        _connected.value = best
        _ready.value = best != null && hasMicPermission()
    }

    private fun findPreferredInputDevice(): AudioDeviceInfo? {
        val devices = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return devices
            .mapNotNull { info -> headsetKindOf(info.type)?.let { it to info } }
            .minByOrNull { (kind, _) -> kind.priority }
            ?.second
    }

    private inner class Session(
        private val inputDevice: AudioDeviceInfo,
        private val kind: HeadsetKind,
        private val sink: PcmSink,
    ) {
        val deviceId: Int = inputDevice.id
        private val sessionLock = Any()
        private val running = AtomicBoolean(false)
        private val notifiedLost = AtomicBoolean(false)
        @Volatile private var stopped = false
        private var record: AudioRecord? = null
        private var reader: Thread? = null
        private var routedBluetooth = false

        @SuppressLint("MissingPermission")
        fun start(): Boolean {
            if (stopped) return false
            if (kind.usesBluetoothRouting) {
                if (!activateBluetoothRouting(inputDevice, kind)) {
                    Log.w(TAG, "Could not route Bluetooth headset ${inputDevice.productName}")
                    return false
                }
                synchronized(sessionLock) {
                    if (stopped) {
                        releaseBluetoothRoutingLocked()
                        return false
                    }
                    routedBluetooth = true
                }
            }

            val source = if (kind.usesBluetoothRouting) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            val minBuf = AudioRecord.getMinBufferSize(
                PcmFormat.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                releaseResources()
                return false
            }
            val frameBytes = WakeWordEngine.FRAME_SAMPLES * Short.SIZE_BYTES
            val bufferBytes = maxOf(minBuf * 2, frameBytes * 4)

            val rec = try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(PcmFormat.SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to build AudioRecord for headset", e)
                releaseResources()
                return false
            }

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord did not initialise for headset")
                rec.release()
                releaseResources()
                return false
            }

            rec.preferredDevice = inputDevice
            synchronized(sessionLock) {
                if (stopped) {
                    rec.release()
                    releaseBluetoothRoutingLocked()
                    return false
                }
                try {
                    rec.startRecording()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AudioRecord.startRecording failed", e)
                    rec.release()
                    releaseBluetoothRoutingLocked()
                    return false
                }
                record = rec
                running.set(true)
                reader = Thread(::readLoop, THREAD_NAME).apply { start() }
            }
            Log.i(TAG, "Listening on headset: ${inputDevice.productName} ($kind)")
            return true
        }

        fun stop() {
            stopped = true
            running.set(false)
            val (rec, t) = synchronized(sessionLock) {
                val r = record
                val th = reader
                reader = null
                r to th
            }
            runCatching { rec?.stop() }
            if (t != null && t !== Thread.currentThread()) {
                runCatching { t.join(STOP_JOIN_MS) }
            }
            releaseResources()
        }

        fun abortAndNotifyLost() {
            stop()
            if (notifiedLost.compareAndSet(false, true)) {
                sink.onLinkLost()
            }
        }

        private fun releaseResources() = synchronized(sessionLock) {
            val rec = record
            record = null
            if (rec != null) {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            releaseBluetoothRoutingLocked()
        }

        private fun readLoop() {
            val rec = synchronized(sessionLock) { record } ?: return
            val chunk = ShortArray(WakeWordEngine.FRAME_SAMPLES)
            while (running.get() && !stopped) {
                val n = rec.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    sink.onPcm(if (n == chunk.size) chunk.copyOf() else chunk.copyOf(n))
                } else if (n < 0) {
                    if (running.compareAndSet(true, false) && !stopped) {
                        Log.w(TAG, "Headset AudioRecord read error ($n)")
                        synchronized(lock) {
                            if (active === this) active = null
                        }
                        releaseResources()
                        if (notifiedLost.compareAndSet(false, true)) {
                            sink.onLinkLost()
                        }
                    }
                    break
                }
            }
        }

        private fun activateBluetoothRouting(input: AudioDeviceInfo, kind: HeadsetKind): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = audio.availableCommunicationDevices
                val targetType = if (kind == HeadsetKind.BLE_HEADSET) {
                    AudioDeviceInfo.TYPE_BLE_HEADSET
                } else {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                val address = input.address.takeIf { it.isNotBlank() }
                val comm = commDevices.firstOrNull { it.type == targetType && (address == null || it.address == address) }
                    ?: commDevices.firstOrNull { it.type == targetType }
                    ?: commDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                if (comm == null) {
                    Log.w(TAG, "No Bluetooth communication device available")
                    return false
                }
                val readyLatch = CountDownLatch(1)
                val listener = AudioManager.OnCommunicationDeviceChangedListener { current ->
                    if (current?.id == comm.id) readyLatch.countDown()
                }
                audio.addOnCommunicationDeviceChangedListener({ it.run() }, listener)
                val ok = try {
                    audio.setCommunicationDevice(comm)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "setCommunicationDevice failed", e)
                    false
                }
                if (ok && audio.communicationDevice?.id != comm.id) {
                    runCatching { readyLatch.await(BT_ROUTE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                }
                audio.removeOnCommunicationDeviceChangedListener(listener)
                val routed = ok && audio.communicationDevice?.id == comm.id
                if (!routed && ok) {
                    Log.w(TAG, "Bluetooth communication device did not become active in time")
                    runCatching { audio.clearCommunicationDevice() }
                }
                return routed
            } else {
                @Suppress("DEPRECATION")
                audio.startBluetoothSco()
                @Suppress("DEPRECATION")
                audio.isBluetoothScoOn = true
                return true
            }
        }

        private fun releaseBluetoothRoutingLocked() {
            if (!routedBluetooth) return
            routedBluetooth = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audio.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                runCatching {
                    audio.isBluetoothScoOn = false
                    audio.stopBluetoothSco()
                }
            }
        }
    }

    private companion object {
        const val TAG = "Manent:Headset"
        const val THREAD_NAME = "manent-headset-mic"
        const val BT_ROUTE_TIMEOUT_MS = 1_500L
        const val STOP_JOIN_MS = 1_000L
        const val CHIME_SAMPLE_RATE = 48_000
        const val CHIME_DRAIN_MS = 350L
        val wakeChimePcm: ShortArray by lazy { synthesizeWakeChime(CHIME_SAMPLE_RATE) }
    }
}

/**
 * Synthesizes a clean 3-tone ascending chime (D5 → G5 → C6, ~300 ms + trailing silence)
 * with smooth cosine fade-in/out per note so it plays reliably over Bluetooth SCO and A2DP.
 */
internal fun synthesizeWakeChime(sampleRate: Int = 48_000): ShortArray {
    val notesHz = doubleArrayOf(587.33, 783.99, 1046.50)
    val noteSamples = (sampleRate * 0.090).toInt()
    val gapSamples = (sampleRate * 0.018).toInt()
    val fadeSamples = (sampleRate * 0.012).toInt()
    val tailSilence = (sampleRate * 0.250).toInt()
    val total = notesHz.size * noteSamples + (notesHz.size - 1) * gapSamples + tailSilence
    val out = ShortArray(total)
    val amplitude = Short.MAX_VALUE * 0.85
    var offset = 0
    for ((idx, freq) in notesHz.withIndex()) {
        for (i in 0 until noteSamples) {
            val env = when {
                i < fadeSamples -> 0.5 * (1.0 - kotlin.math.cos(Math.PI * i / fadeSamples))
                i >= noteSamples - fadeSamples -> 0.5 * (1.0 - kotlin.math.cos(Math.PI * (noteSamples - 1 - i) / fadeSamples))
                else -> 1.0
            }
            val t = i.toDouble() / sampleRate
            // Fundamental + soft second harmonic for warmth on narrowband Bluetooth SCO.
            val wave = 0.85 * kotlin.math.sin(2.0 * Math.PI * freq * t) +
                0.15 * kotlin.math.sin(4.0 * Math.PI * freq * t)
            out[offset + i] = (wave * env * amplitude).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        offset += noteSamples
        if (idx < notesHz.lastIndex) offset += gapSamples
    }
    return out
}
