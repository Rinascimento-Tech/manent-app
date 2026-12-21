// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import it.manentlabs.app.R

/**
 * The ongoing notification shown while voice commands listen through a headset.
 * Low-priority, silent, with a single action to turn voice-command listening off.
 */
internal object VoiceListenNotification {
    const val ID = 0x7EC1
    private const val CHANNEL = "manent_voice_headset"

    fun build(context: Context, headsetName: String?): Notification {
        ensureChannel(context)
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(
            context,
            VoiceListenService.ACTION_STOP.hashCode(),
            VoiceListenService.stopIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (!headsetName.isNullOrBlank()) {
            context.getString(R.string.voice_headset_notification_listening, headsetName)
        } else {
            context.getString(R.string.voice_headset_notification_waiting)
        }
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_recording_mic)
            .setContentTitle(context.getString(R.string.voice_title))
            .setContentText(text)
            .setContentIntent(launch)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.recording_turn_off), stop)
            .build()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.voice_headset_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.voice_headset_channel_description)
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
