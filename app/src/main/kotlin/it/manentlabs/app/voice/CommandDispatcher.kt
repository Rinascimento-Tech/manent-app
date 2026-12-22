// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.util.Log
import it.manentlabs.app.speech.AnswerSpeaker
import it.manentlabs.app.speech.SpokenAnswerSettings
import it.manentlabs.app.speech.spokenReply
import it.manentlabs.app.voice.agent.AgentClient
import it.manentlabs.app.voice.agent.DailyContextStore
import it.manentlabs.app.voice.agent.McpServerConfig
import it.manentlabs.app.voice.agent.PhoneTools
import it.manentlabs.app.voice.agent.PlaceResolver
import it.manentlabs.app.voice.genius.GeniusProfileStore
import it.manentlabs.app.voice.genius.GeniusSyncClient
import it.manentlabs.app.voice.genius.PlaceArrivalNotifier
import it.manentlabs.app.voice.genius.PlaceObserver
import it.manentlabs.app.voice.hermes.HermesClient
import it.manentlabs.app.voice.homeassistant.HomeAssistantClient
import it.manentlabs.app.voice.phone.PhoneActions
import it.manentlabs.app.voice.phone.PhoneCommandParser
import it.manentlabs.app.voice.phone.PhonePermissions
import it.manentlabs.app.voice.routes.Destination
import it.manentlabs.app.voice.routes.Route
import it.manentlabs.app.voice.routes.VoiceSettings
import it.manentlabs.app.voice.transcribe.CommandTranscriber
import it.manentlabs.app.voice.transcribe.Wav
import it.manentlabs.app.voice.webhook.WebhookSender
import it.manentlabs.app.wearable.Wearable
import it.manentlabs.app.wearable.WearableSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends a captured command to its route's destination, then tells the
 * wearer how it went: two short pulses for done, one long for anything
 * else. A reply worth hearing (see [spokenReply]) is read aloud after.
 */
@Singleton
class CommandDispatcher @Inject constructor(
    private val settings: VoiceSettings,
    private val homeAssistant: HomeAssistantClient,
    private val webhooks: WebhookSender,
    private val hermes: HermesClient,
    private val agent: AgentClient,
    private val phoneTools: PhoneTools,
    private val dailyContext: DailyContextStore,
    private val placeObserver: PlaceObserver,
    private val placeResolver: PlaceResolver,
    private val geniusProfile: GeniusProfileStore,
    private val arrivalNotifier: PlaceArrivalNotifier,
    private val geniusSync: GeniusSyncClient,
    private val transcriber: CommandTranscriber,
    private val phone: PhoneActions,
    private val permissions: PhonePermissions,
    private val wearable: Wearable,
    private val spokenAnswers: SpokenAnswerSettings,
    private val speaker: AnswerSpeaker,
) {
    private val syncScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, err ->
            Log.w(TAG, "Background Genius sync failed: ${err::class.java.simpleName}")
        },
    )

    /**
     * Passive proactive check: call when the wearer moves or reconnects to check whether
     * arriving at a known place (e.g. Coop/Lidl) has pending items worth whispering in the earpiece.
     */
    suspend fun checkProactiveArrival() {
        val config = settings.state.value
        if (!config.enabled || config.mcpServers.isEmpty()) return
        val reminder = try {
            withContext(Dispatchers.IO) {
                val place = placeObserver.resolveAndObserve(config.knownPlaces, enrichViaOsm = true)
                val servers = config.mcpServers.map { McpServerConfig(it, settings.resolveMcpToken(it)) }
                arrivalNotifier.checkArrivalReminder(place, servers)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!reminder.isNullOrBlank()) {
            Log.i(TAG, "Proactive arrival reminder delivered")
            speaker.speak(reminder)
        }
    }

    suspend fun dispatch(route: Route, pcm: ShortArray) {
        val outcome = try {
            withContext(Dispatchers.IO) { carryOut(route, pcm) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CommandOutcome.Failed(e::class.java.simpleName)
        }
        when (outcome) {
            is CommandOutcome.Done -> Log.i(TAG, "Command done")
            is CommandOutcome.NotUnderstood -> Log.i(TAG, "Command not understood: ${outcome.reason}")
            is CommandOutcome.Failed -> Log.w(TAG, "Command failed: ${outcome.reason}")
        }
        wearable.signal(if (outcome is CommandOutcome.Done) WearableSignal.STOPPED else WearableSignal.FAILED)
        spokenReply(outcome, spokenAnswers.state.value)?.let(speaker::speak)
    }

    /**
     * Dispatches a Push-to-Talk utterance captured directly from the wearable button (no wake word).
     * Routes to Genius/Agent when configured, otherwise to the first configured route.
     */
    suspend fun dispatchPushToTalk(pcm: ShortArray) {
        val config = settings.state.value
        val route = config.routes.firstOrNull { it.destination is Destination.Agent }
            ?: config.routes.firstOrNull()
            ?: Route(id = "ptt", wakeWord = "ptt", destination = Destination.Agent)
        dispatch(route, pcm)
    }

    private suspend fun carryOut(route: Route, pcm: ShortArray): CommandOutcome = when (val destination = route.destination) {
        Destination.HomeAssistant -> {
            val config = settings.state.value
            val token = settings.homeAssistantToken()
            if (config.homeAssistantUrl.isBlank() || token == null) {
                CommandOutcome.Failed("not set up")
            } else {
                homeAssistant.run(config.homeAssistantUrl, token, config.pipeline, pcm)
            }
        }
        is Destination.Webhook -> {
            val text = transcriber.transcribe(pcm)
            if (text == null) {
                CommandOutcome.NotUnderstood("nothing transcribed")
            } else {
                webhooks.send(destination.url, settings.webhookSecret(route.id), text, route.wakeWord, Locale.getDefault().toLanguageTag())
            }
        }
        Destination.Phone -> {
            val text = transcriber.transcribe(pcm)
            val action = text?.let { PhoneCommandParser.parse(it, LocalDate.now()) }
            when {
                text == null -> CommandOutcome.NotUnderstood("nothing transcribed")
                action == null -> CommandOutcome.NotUnderstood("no phone action in it")
                !permissions.refresh() -> CommandOutcome.Failed("display over other apps not allowed")
                else -> phone.carryOut(action)
            }
        }
        Destination.Hermes -> {
            val address = settings.state.value.hermesUrl
            val key = settings.hermesKey()
            val text = if (address.isBlank() || key == null) null else transcriber.transcribe(pcm)
            when {
                address.isBlank() || key == null -> CommandOutcome.Failed("Hermes not set up")
                text == null -> CommandOutcome.NotUnderstood("nothing transcribed")
                else -> hermes.ask(address, key, text, Locale.getDefault().toLanguageTag())
            }
        }
        Destination.Agent -> {
            val config = settings.state.value
            if (!config.agentReady) {
                CommandOutcome.Failed("Agent not set up")
            } else if (config.geniusPrimary && config.geniusUrl.isNotBlank()) {
                // Single-hop Genius audio turn: zero Omnesis STT hop, zero duplicate placeResolver calls.
                val signals = placeResolver.captureSignals()
                val currentPlace = PlaceResolver.resolveFromSignals(
                    placeObserver.allPlaces(config.knownPlaces),
                    signals.wifiSsid,
                    signals.latitude,
                    signals.longitude,
                )
                val audioResult = geniusSync.askAudioTurn(
                    baseUrl = config.geniusUrl,
                    deviceId = "manent-android",
                    wavBytes = Wav.of(pcm),
                    locale = Locale.getDefault().toLanguageTag(),
                    place = currentPlace,
                    wifiSsid = signals.wifiSsid,
                    latitude = signals.latitude,
                    longitude = signals.longitude,
                )
                if (audioResult.outcome is CommandOutcome.Done && !audioResult.text.isNullOrBlank()) {
                    dailyContext.record(audioResult.text, audioResult.outcome.speech, currentPlace)
                }
                audioResult.outcome
            } else {
                val text = transcriber.transcribe(pcm)
                if (text == null) {
                    CommandOutcome.NotUnderstood("nothing transcribed")
                } else {
                    val currentPlace = placeObserver.resolveAndObserve(config.knownPlaces)
                    val (recentTurns, localEarlier) = dailyContext.snapshotContext()
                    val localHints = geniusProfile.promptHints()
                    // Zero-latency read from cached remote snapshot; refreshed asynchronously after the turn.
                    val remote = if (config.geniusUrl.isNotBlank()) geniusSync.cachedContext() else null
                    val effectivePlace = currentPlace ?: remote?.currentPlace
                    val mergedHints = (localHints + remote?.profileHints.orEmpty() + remote?.omnesisMemories.orEmpty()).distinct()
                    val mergedEarlier = (localEarlier + remote?.earlierDayNotes.orEmpty()).distinct().takeLast(6)
                    val servers = config.mcpServers.map { McpServerConfig(it, settings.resolveMcpToken(it)) }
                    val outcome = agent.run(
                        address = config.agentUrl,
                        apiKey = settings.agentKey(),
                        configuredModel = config.agentModel,
                        text = text,
                        locale = Locale.getDefault().toLanguageTag(),
                        includePhoneTools = config.agentPhoneTools,
                        phoneTools = phoneTools,
                        mcpServers = servers,
                        fastMode = config.agentFastMode,
                        currentPlace = effectivePlace,
                        recentTurns = recentTurns,
                        earlierDayNotes = mergedEarlier,
                        profileHints = mergedHints,
                    )
                    geniusProfile.observe(text, effectivePlace)
                    if (outcome is CommandOutcome.Done) {
                        dailyContext.record(text, outcome.speech, effectivePlace)
                        val geniusUrl = config.geniusUrl
                        val speech = outcome.speech
                        if (geniusUrl.isNotBlank()) {
                            val signals = placeResolver.captureSignals()
                            syncScope.launch {
                                if (!speech.isNullOrBlank()) {
                                    geniusSync.pushVoiceTurn(
                                        baseUrl = geniusUrl,
                                        deviceId = "manent-android",
                                        userText = text,
                                        assistantText = speech,
                                        place = effectivePlace,
                                        wifiSsid = signals.wifiSsid,
                                        latitude = signals.latitude,
                                        longitude = signals.longitude,
                                    )
                                }
                                geniusSync.refreshContext(geniusUrl, currentPlace = effectivePlace)
                            }
                        }
                    }
                    outcome
                }
            }
        }
    }

    private companion object {
        const val TAG = "Manent:Assist"
    }
}
