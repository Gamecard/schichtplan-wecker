package de.schichtwecker.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat

class AlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SchichtplanAlarm"
        const val CHANNEL_ID = "schichtplan_alarm_v4"

        fun getAlarmSoundUri(context: Context): Uri {
            // Vor dem ersten Entsperren sind eigene Einstellungen und Dateien nicht lesbar
            // → Standard-Weckton
            val unlocked = context.getSystemService(android.os.UserManager::class.java).isUserUnlocked
            if (unlocked && MainActivity.usesCustomRingtone(context)) {
                val custom = MainActivity.getCustomRingtoneUri(context)
                if (!custom.isNullOrEmpty()) {
                    try {
                        val parsed = Uri.parse(custom)
                        context.contentResolver.openInputStream(parsed)?.close()
                        return parsed
                    } catch (e: Exception) {
                        Log.w(TAG, "Eigener Klingelton nicht lesbar, falle auf Standard zurück", e)
                    }
                }
            }
            return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }

        /**
         * Ein einziger Kanal OHNE Sound/Vibration: den Ton spielt [AlarmService] selbst
         * (looping MediaPlayer) – sonst doppelter Alarm-Ton.
         * Name/Beschreibung folgen der App-Sprache: Gibt es den Kanal schon, werden nur diese
         * beiden aktualisiert (gleiche ID – Ton, Wichtigkeit und Nutzer-Einstellungen bleiben).
         */
        fun ensureNotificationChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            listOf("alarm_channel", "schichtplan_alarm_v2", "schichtplan_alarm_v3", "schichtplan_alarm_custom")
                .forEach { nm.deleteNotificationChannel(it) }
            val name = I18n.t(context, "native.channel.name")
            val desc = I18n.t(context, "native.channel.description")
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing != null) {
                if (existing.name?.toString() != name || existing.description != desc) {
                    existing.name = name
                    existing.description = desc
                    nm.createNotificationChannel(existing)
                }
                return
            }
            val channel = NotificationChannel(
                CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = desc
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(AlarmScheduler.EXTRA_KEY)
        val message = intent.getStringExtra(AlarmScheduler.EXTRA_MESSAGE)
            ?: I18n.t(context, "native.alarm.defaultMessage")
        val requestCode = intent.getIntExtra(AlarmScheduler.EXTRA_REQUEST_CODE, 0)
        Log.d(TAG, "AlarmReceiver.onReceive() key=$key rc=$requestCode")

        // ZUERST klingeln – nichts davor darf den Start verhindern (ein Fehler in der Buchführung
        // oder im Widget ließ den Wecker sonst stumm, z. B. vor dem ersten Entsperren nach einem Neustart).
        // Der Ton läuft im Foreground-Service: unabhängig davon, ob die Activity sichtbar ist,
        // ob Android den Activity-Start aus dem Hintergrund zulässt oder ob der Nutzer die
        // Ein/Aus-Taste drückt. setAlarmClock()-Wecker dürfen einen FGS aus dem Hintergrund starten.
        try {
            context.startForegroundService(
                AlarmService.startIntent(context, key ?: "legacy-$requestCode", message, requestCode)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AlarmService konnte nicht gestartet werden – Fallback auf Activity", e)
            try { fallback(context, message, requestCode) } catch (e2: Exception) {
                Log.e(TAG, "Fallback fehlgeschlagen", e2)
            }
        }

        // Danach die Buchführung: Eintrag aus dem Store nehmen, Fenster auffüllen, Widget neu zeichnen
        try { AlarmScheduler.onFired(context, key) } catch (e: Exception) {
            Log.e(TAG, "Buchführung nach dem Auslösen fehlgeschlagen", e)
        }
        ShiftWidget.refresh(context)
    }

    /** Notlösung ohne Service: Vollbild-Benachrichtigung + direkter Activity-Start. */
    private fun fallback(context: Context, message: String, requestCode: Int) {
        ensureNotificationChannel(context)
        val alarmIntent = Intent(context, AlarmActivity::class.java).apply {
            putExtra(AlarmScheduler.EXTRA_MESSAGE, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            context, requestCode, alarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(I18n.t(context, "native.notification.title"))
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(requestCode, notification)
        try { context.startActivity(alarmIntent) } catch (e: Exception) {
            Log.e(TAG, "startActivity fehlgeschlagen: ${e.message}")
        }
    }
}
