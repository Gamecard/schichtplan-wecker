package de.schichtwecker.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri

class AlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SchichtplanAlarm"
        const val CHANNEL_ID = "schichtplan_alarm_v4"
        const val AUDIBLE_CHANNEL_ID = "schichtplan_alarm_audible_v1"

        fun resolveAlarmSoundUri(context: Context, preferredCustomUri: String?): Uri? {
            val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
            if (unlocked && !preferredCustomUri.isNullOrBlank()) {
                try {
                    val parsed = preferredCustomUri.toUri()
                    context.contentResolver.openInputStream(parsed)?.close()
                    return parsed
                } catch (e: Exception) {
                    Log.w(TAG, "Eigener Klingelton nicht lesbar, falle auf Systemton zurück", e)
                }
            }
            return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }

        /**
         * Pflegt zwei Kanäle:
         * 1. [CHANNEL_ID] (lautlos): Standard, wenn [AlarmActivity] sichtbar ist und [AlarmService]
         *    den Weckton selbst per `MediaPlayer` (eigener Ton / ansteigende Lautstärke) abspielt.
         * 2. [AUDIBLE_CHANNEL_ID] (mit System-Weckton `USAGE_ALARM`): Wird auf Android 15/16+ genutzt,
         *    falls [AlarmActivity] im Hintergrund nicht öffnen darf (z. B. `USE_FULL_SCREEN_INTENT`
         *    verweigert oder Schlafenszeitmodus) – den Ton spielt dann `SystemUI` selbst ab und wird
         *    nicht von Androids `AudioHardening` stummgeschaltet.
         */
        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            listOf("alarm_channel", "schichtplan_alarm_v2", "schichtplan_alarm_v3", "schichtplan_alarm_custom")
                .forEach { nm.deleteNotificationChannel(it) }

            val (name, desc) = try {
                val engine = CoreHolder.get(context)
                engine.translate("native.channel.name") to engine.translate("native.channel.description")
            } catch (_: Exception) {
                "Schichtplan Wecker" to "Wecker bei Schichtbeginn"
            }

            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing != null) {
                if (existing.name?.toString() != name || existing.description != desc) {
                    existing.name = name
                    existing.description = desc
                    nm.createNotificationChannel(existing)
                }
            } else {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    name,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = desc
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(channel)
            }

            val audibleName = "$name (Fallback)"
            val existingAudible = nm.getNotificationChannel(AUDIBLE_CHANNEL_ID)
            if (existingAudible != null) {
                if (existingAudible.name?.toString() != audibleName || existingAudible.description != desc) {
                    existingAudible.name = audibleName
                    existingAudible.description = desc
                    nm.createNotificationChannel(existingAudible)
                }
            } else {
                val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val alarmAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val audibleChannel = NotificationChannel(
                    AUDIBLE_CHANNEL_ID,
                    audibleName,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = desc
                    setSound(alarmSound, alarmAttrs)
                    enableVibration(false)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(audibleChannel)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(AlarmCoordinator.EXTRA_KEY)
        val message = intent.getStringExtra(AlarmCoordinator.EXTRA_MESSAGE) ?: "Zeit aufzustehen!"
        val snoozeMin = intent.getIntExtra(AlarmCoordinator.EXTRA_SNOOZE_MINUTES, 5)
        val risingVol = intent.getBooleanExtra(AlarmCoordinator.EXTRA_RISING_VOLUME, false)
        val vibrateOnly = intent.getBooleanExtra(AlarmCoordinator.EXTRA_VIBRATE_ONLY, false)
        val ringtoneUri = intent.getStringExtra(AlarmCoordinator.EXTRA_RINGTONE_URI)

        Log.d(TAG, "AlarmReceiver.onReceive() key=$key")

        // 1. ZUERST sofort den Foreground-Service starten (nichts davor darf das Klingeln gefährden!)
        try {
            context.startForegroundService(
                AlarmService.startIntent(
                    context = context,
                    key = key ?: "alarm",
                    message = message,
                    snoozeMinutes = snoozeMin,
                    risingVolume = risingVol,
                    vibrateOnly = vibrateOnly,
                    ringtoneUri = ringtoneUri
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "AlarmService konnte nicht gestartet werden – Fallback auf Vollbild-Benachrichtigung", e)
            try {
                fallbackNotification(context, message)
            } catch (e2: Exception) {
                Log.e(TAG, "Fallback fehlgeschlagen", e2)
            }
        }

        // 2. DANACH im Rust-Core quittieren, nächsten Wecker in AlarmManager setzen & Widget aktualisieren
        try {
            AlarmCoordinator.onAlarmFired(context, key)
        } catch (e: Exception) {
            Log.e(TAG, "Nachplanung nach Auslösen fehlgeschlagen", e)
        }
    }

    private fun fallbackNotification(context: Context, message: String) {
        ensureNotificationChannel(context)
        val alarmIntent = Intent(context, AlarmActivity::class.java).apply {
            putExtra(AlarmCoordinator.EXTRA_MESSAGE, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            AlarmCoordinator.SINGLE_ALARM_REQUEST_CODE,
            alarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = try {
            CoreHolder.get(context).translate("native.notification.title")
        } catch (_: Exception) {
            "⏰ Schicht-Wecker"
        }
        val notification = NotificationCompat.Builder(context, AUDIBLE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
            .apply {
                flags = flags or Notification.FLAG_INSISTENT
            }
        context.getSystemService(NotificationManager::class.java)
            ?.notify(AlarmCoordinator.SINGLE_ALARM_REQUEST_CODE, notification)
        try {
            context.startActivity(alarmIntent)
        } catch (e: Exception) {
            Log.e(TAG, "startActivity im Fallback blockiert: ${e.message}")
        }
    }
}
