// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.audio.AudioHub
import it.manentlabs.app.audio.WearablePcmStream
import it.manentlabs.app.recording.Recorder
import it.manentlabs.app.recording.RecordingStatus
import it.manentlabs.app.recording.VoiceDetectors
import it.manentlabs.app.voice.headset.HeadsetAudio
import it.manentlabs.app.voice.phone.PhonePermissions
import it.manentlabs.app.voice.routes.RouteStatus
import it.manentlabs.app.voice.routes.VoiceConfig
import it.manentlabs.app.voice.routes.VoiceInput
import it.manentlabs.app.voice.routes.VoiceSettings
import it.manentlabs.app.voice.wakeword.ModelStore
import it.manentlabs.app.voice.wakeword.WakeWordCatalogue
import it.manentlabs.app.wearable.RecordingInput
import it.manentlabs.app.wearable.Wearable
import it.manentlabs.app.wearable.WearableSignal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps wake-word listening in step with everything it depends on: listens
 * while the selected source (wearable or headset) is ready, voice commands are
 * on, and at least one route is active. Any change to readiness, settings,
 * installed models or permissions re-plans; the same plan leaves the running
 * listener alone, a different one starts over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class VoiceCommands @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hub: AudioHub,
    private val wearable: Wearable,
    private val headset: HeadsetAudio,
    private val recorder: Recorder,
    private val settings: VoiceSettings,
    private val models: ModelStore,
    private val permissions: PhonePermissions,
    private val detectors: VoiceDetectors,
    private val dispatcher: CommandDispatcher,
) {
    private data class ActiveTarget(val input: VoiceInput, val plan: ListenPlan)

    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)
    private val linkLosses = MutableStateFlow(0)
    private var running: Pair<ActiveTarget, CommandListener>? = null

    private val _headsetForegroundNeeded = MutableStateFlow(false)

    /** True while voice commands are enabled on the headset with at least one active route. */
    val headsetForegroundNeeded: StateFlow<Boolean> = _headsetForegroundNeeded.asStateFlow()

    fun start() {
        val wearableStream = hub.open()
        scope.launch {
            val readiness = combine(wearableStream.ready, headset.ready, recorder.status) { wReady, hReady, rec ->
                val phoneMicBusy = rec is RecordingStatus.Active && rec.input == RecordingInput.PHONE && !rec.paused
                Triple(wReady, hReady && !phoneMicBusy, Unit)
            }
            val configState = combine(settings.state, models.version, permissions.overlay, linkLosses) { config, _, overlay, _ ->
                Triple(config, overlay, Unit)
            }
            combine(readiness, configState) { (wearableReady, headsetReady, _), (config, overlay, _) ->
                val plan = plan(config, overlay)
                _headsetForegroundNeeded.value = plan != null && config.input == VoiceInput.HEADSET
                val ready = when (config.input) {
                    VoiceInput.WEARABLE -> wearableReady
                    VoiceInput.HEADSET -> headsetReady
                }
                if (plan != null && ready) ActiveTarget(config.input, plan) else null
            }.collect(::apply)
        }
    }

    /** Starts the foreground service if headset listening is currently wanted (call from foreground UI). */
    fun ensureServiceRunning() {
        val config = settings.state.value
        val needed = config.input == VoiceInput.HEADSET && plan(config, permissions.overlay.value) != null
        _headsetForegroundNeeded.value = needed
        if (needed) {
            VoiceListenService.start(context)
        }
    }

    /** The words to listen for now, or null to stay quiet. */
    private fun plan(config: VoiceConfig, overlayAllowed: Boolean): ListenPlan? {
        if (!config.enabled) return null
        val armed = config.routes.mapNotNull { route ->
            val word = models.word(route.wakeWord)
            val installed = word != null && models.isInstalled(word)
            val problem = RouteStatus.problem(
                route,
                word,
                installed,
                config.homeAssistantReady,
                config.hermesReady,
                config.agentReady,
            )
            if (word == null || !RouteStatus.isActive(problem, route, overlayAllowed)) return@mapNotNull null
            ListenPlan.Armed(route.id, word.id, models.classifierFile(word))
        }
        if (armed.isEmpty()) return null
        return ListenPlan(
            armed,
            models.sharedFile(WakeWordCatalogue.MEL_FILE),
            models.sharedFile(WakeWordCatalogue.EMBEDDING_FILE),
            endSilenceMs = config.commandSpeed.endSilenceMs,
            noSpeechMs = config.commandSpeed.noSpeechMs,
        )
    }

    private fun apply(target: ActiveTarget?) {
        if (target == running?.first) return
        running?.second?.stop()
        running = null
        if (target == null) return
        val stream = when (target.input) {
            VoiceInput.WEARABLE -> WearablePcmStream(hub.open())
            VoiceInput.HEADSET -> headset
        }
        val relay = Relay(target.input)
        val listener = CommandListener(stream, target.plan, detectors::create, relay)
        relay.owner = listener
        if (listener.start()) {
            running = target to listener
            Log.i(TAG, "Listening for ${target.plan.words.size} wake word(s) on ${target.input}")
        } else {
            listener.stop()
        }
    }

    /** Passes one listener's events on; [owner] is that listener, so a late event from an old one is ignored. */
    private inner class Relay(private val input: VoiceInput) : CommandListener.Events {
        var owner: CommandListener? = null

        override fun onHeard() {
            when (input) {
                VoiceInput.WEARABLE -> wearable.signal(WearableSignal.STARTED)
                VoiceInput.HEADSET -> headset.cueHeard()
            }
        }

        override fun onCommand(routeId: String, pcm: ShortArray) {
            scope.launch(Dispatchers.IO) {
                val route = settings.state.value.routes.firstOrNull { it.id == routeId } ?: return@launch
                dispatcher.dispatch(route, pcm)
            }
        }

        override fun onLinkLost() {
            scope.launch {
                if (running?.second !== owner) return@launch
                running?.second?.stop()
                running = null
                delay(LINK_RETRY_DELAY_MS)
                linkLosses.update { it + 1 }
            }
        }
    }

    private companion object {
        const val TAG = "Manent:Assist"
        const val LINK_RETRY_DELAY_MS = 2_000L
    }
}
