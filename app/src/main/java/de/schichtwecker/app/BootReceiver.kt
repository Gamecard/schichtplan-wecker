package de.schichtwecker.app

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Plant den nächsten Wecker über den Rust-Core neu ein:
 * - `LOCKED_BOOT_COMPLETED` (Direct Boot vor erstem Entsperren; v1-Migration wartet dabei strikt auf Entsperrung!)
 * - `BOOT_COMPLETED` / `USER_UNLOCKED` (nach erstem Entsperren -> holt ggf. offene v1-Migration sofort nach)
 * - `MY_PACKAGE_REPLACED` (direkt nach App-/Store-Update -> migriert v1.21-Daten & setzt den neuen 1-Alarm-Wecker)
 * - `TIME_SET` / `TIMEZONE_CHANGED` (Wanduhrzeit in neuer Zeitzone / Systemzeit DST-sicher neu berechnen)
 * - `LOCALE_CHANGED` (Systemsprache aktualisieren, Kanalname, Wecker-Text & Widget erneuern)
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                val next = AlarmCoordinator.syncNextAlarm(context)
                Log.d("SchichtplanAlarm", "BootReceiver (${intent.action}): nächster Wecker = ${next?.alarmKey ?: "keiner"}")
            }
            Intent.ACTION_LOCALE_CHANGED -> {
                CoreHolder.notifyLocaleChanged(context)
                runCatching { AlarmReceiver.ensureNotificationChannel(context) }
                AlarmCoordinator.syncNextAlarm(context)
            }
        }
    }
}
