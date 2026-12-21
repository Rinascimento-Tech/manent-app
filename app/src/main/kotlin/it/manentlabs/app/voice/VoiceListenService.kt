// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import it.manentlabs.app.voice.headset.HeadsetAudio
import it.manentlabs.app.voice.routes.VoiceSettings
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the app in the foreground with the microphone service type while voice
 * commands are set to listen through a headset, so Android does not silence
 * [HeadsetAudio] when the screen locks or the app goes to the background.
 */
@AndroidEntryPoint
class VoiceListenService : LifecycleService() {
    @Inject lateinit var voiceCommands: VoiceCommands
    @Inject lateinit var headset: HeadsetAudio
    @Inject lateinit var settings: VoiceSettings

    private var observing = false
    private var lastStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> {
                if (!enterForeground()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (!observing) {
                    observing = true
                    observe()
                }
            }
            ACTION_STOP -> {
                settings.setEnabled(false)
                leave()
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(
                this,
                VoiceListenNotification.ID,
                VoiceListenNotification.build(this, headset.connected.value?.name),
                type,
            )
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not enter foreground for headset voice commands", e)
            false
        }
    }

    private fun observe() {
        val notifications = getSystemService(NotificationManager::class.java)
        lifecycleScope.launch {
            headset.connected.collect { info ->
                if (voiceCommands.headsetForegroundNeeded.value) {
                    notifications.notify(
                        VoiceListenNotification.ID,
                        VoiceListenNotification.build(this@VoiceListenService, info?.name),
                    )
                }
            }
        }
        lifecycleScope.launch {
            voiceCommands.headsetForegroundNeeded.collect { needed ->
                if (!needed && !voiceCommands.headsetForegroundNeeded.value) leave()
            }
        }
    }

    private fun leave() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    companion object {
        private const val TAG = "Manent:VoiceService"
        internal const val ACTION_START = "it.manentlabs.app.voice.START"
        internal const val ACTION_STOP = "it.manentlabs.app.voice.STOP"

        fun canStart(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        fun start(context: Context) {
            if (!canStart(context)) return
            val intent = Intent(context, VoiceListenService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: RuntimeException) {
                // On Android 14+, starting a microphone FGS from the background is refused;
                // it will start the next time the app comes to the foreground.
                Log.w(TAG, "Could not start headset voice service now", e)
            }
        }

        internal fun stopIntent(context: Context): Intent =
            Intent(context, VoiceListenService::class.java).setAction(ACTION_STOP)
    }
}
