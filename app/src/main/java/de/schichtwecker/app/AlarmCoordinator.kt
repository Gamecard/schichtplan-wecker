package de.schichtwecker.app

import android.app.AlarmManager
import android.app.AlarmManager.AlarmClockInfo
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import de.schichtwecker.app.uniffi.NextAlarmSpec
import java.util.Date
import java.util.TimeZone

/**
 * Zentrale Koordination zwischen Rust-Core und Androids [AlarmManager].
 *
 * Im Gegensatz zu v1.x (bis zu 350 gleichzeitige `PendingIntent`s) registriert v2.0 immer
 * **genau einen einzigen** nächsten Weckzeitpunkt per `AlarmManager.setAlarmClock()`.
 * Sobald dieser auslöst oder sich der Plan/die Zeitzone ändert, berechnet der Rust-Core
 * in < 1 ms den nächsten Wecker. Im Standby laufen keinerlei Hintergrunddienste (0 MB RAM).
 */
object AlarmCoordinator {
    private const val TAG = "SchichtplanAlarm"

    const val EXTRA_KEY = "alarmKey"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_SNOOZE_MINUTES = "snoozeMinutes"
    const val EXTRA_RISING_VOLUME = "risingVolume"
    const val EXTRA_VIBRATE_ONLY = "vibrateOnly"
    const val EXTRA_RINGTONE_URI = "ringtoneUri"

    const val SINGLE_ALARM_REQUEST_CODE = 200_001
    const val TEST_ALARM_REQUEST_CODE = 200_002
    const val TEST_ALARM_KEY = "test-alarm"

    /** `true`, falls der letzte Versuch, einen fälligen Wecker per `setAlarmClock()` zu registrieren, scheiterte. */
    @Volatile
    var lastArmFailed: Boolean = false
        private set

    /**
     * Berechnet den nächsten fälligen Weckzeitpunkt im Rust-Core und übergibt ihn an
     * `AlarmManager.setAlarmClock()` (bzw. entfernt den System-Wecker, wenn keiner ansteht).
     */
    @Synchronized
    fun syncNextAlarm(context: Context): NextAlarmSpec? {
        val app = context.applicationContext
        val engine = CoreHolder.get(app)
        val nowMs = System.currentTimeMillis()

        // Falls das Gerät nach einem Update noch im Direct-Boot-Lock steckt, bevor migriert werden durfte:
        if (!engine.getState().migratedFromV1) {
            val fallback = LegacyMigrator.peekLockedLegacyAlarm(app, nowMs)
            if (fallback != null) {
                val ok = armRawSystemAlarm(
                    context = app,
                    requestCode = SINGLE_ALARM_REQUEST_CODE,
                    triggerUtcMs = fallback.triggerUtcMs,
                    key = fallback.key,
                    message = fallback.message,
                    snoozeMinutes = 5,
                    risingVolume = false,
                    vibrateOnly = false,
                    ringtoneUri = null
                )
                lastArmFailed = !ok
            }
            return null
        }

        val tzId = TimeZone.getDefault().id
        var computeFailed = false
        val next = try {
            engine.computeNextAlarm(nowMs, tzId)
        } catch (e: Exception) {
            Log.e(TAG, "computeNextAlarm fehlgeschlagen (tz=$tzId)", e)
            computeFailed = true
            null
        }
        val armed = armOrCancel(app, next)
        lastArmFailed = computeFailed || (next != null && !armed)
        ShiftWidget.refresh(app)
        return next
    }

    /**
     * Wird von [AlarmReceiver] NACH dem Start von [AlarmService] aufgerufen:
     * Quittiert den ausgelösten Wecker im Rust-Core und plant direkt den übernächsten ein.
     */
    @Synchronized
    fun onAlarmFired(context: Context, firedKey: String?) {
        if (firedKey == null || firedKey == TEST_ALARM_KEY) return
        val app = context.applicationContext
        val engine = CoreHolder.get(app)
        if (!engine.getState().migratedFromV1) {
            syncNextAlarm(app)
            return
        }
        val tzId = TimeZone.getDefault().id
        val nowMs = System.currentTimeMillis()
        var computeFailed = false
        val next = try {
            engine.acknowledgeAlarmFired(firedKey, nowMs, tzId)
        } catch (e: Exception) {
            Log.e(TAG, "acknowledgeAlarmFired fehlgeschlagen für $firedKey", e)
            computeFailed = true
            null
        }
        val armed = armOrCancel(app, next)
        lastArmFailed = computeFailed || (next != null && !armed)
        ShiftWidget.refresh(app)
    }

    /** Plant einen Schlummer-Wecker über den Rust-Core ein und aktualisiert `setAlarmClock()`. */
    @Synchronized
    fun scheduleSnooze(context: Context, sourceKey: String, message: String): Boolean {
        val app = context.applicationContext
        val engine = CoreHolder.get(app)
        val tzId = TimeZone.getDefault().id
        val nowMs = System.currentTimeMillis()
        return try {
            val next = engine.scheduleSnooze(sourceKey, message, nowMs, tzId)
            val ok = armOrCancel(app, next)
            lastArmFailed = !ok
            ShiftWidget.refresh(app)
            ok
        } catch (e: Exception) {
            Log.e(TAG, "scheduleSnooze fehlgeschlagen für $sourceKey", e)
            lastArmFailed = true
            false
        }
    }

    /** Löst einen einmaligen Test-Wecker in 15 Sekunden aus (überschreibt nicht den Schichtwecker). */
    fun scheduleTestAlarm(context: Context): Boolean {
        val app = context.applicationContext
        val engine = CoreHolder.get(app)
        val state = engine.getState()
        val message = engine.translate("native.alarm.testMessage")
        return armRawSystemAlarm(
            context = app,
            requestCode = TEST_ALARM_REQUEST_CODE,
            triggerUtcMs = System.currentTimeMillis() + 15_000L,
            key = TEST_ALARM_KEY,
            message = message,
            snoozeMinutes = state.behavior.snoozeMinutes.toInt(),
            risingVolume = state.behavior.risingVolume,
            vibrateOnly = state.behavior.vibrateOnly,
            ringtoneUri = state.behavior.customRingtoneUri
        )
    }

    /** Plant einen Schlummer-Durchlauf für den 15-Sekunden-Testwecker ein, ohne `state.json` oder den Schichtwecker zu berühren. */
    fun scheduleTestSnooze(context: Context, message: String, snoozeMinutes: Int): Boolean {
        val app = context.applicationContext
        val state = CoreHolder.get(app).getState()
        val mins = snoozeMinutes.coerceIn(1, 60)
        return armRawSystemAlarm(
            context = app,
            requestCode = TEST_ALARM_REQUEST_CODE,
            triggerUtcMs = System.currentTimeMillis() + mins * 60_000L,
            key = TEST_ALARM_KEY,
            message = message,
            snoozeMinutes = mins,
            risingVolume = state.behavior.risingVolume,
            vibrateOnly = state.behavior.vibrateOnly,
            ringtoneUri = state.behavior.customRingtoneUri
        )
    }

    /** Entfernt den aktiven System-Wecker (z. B. bei „Alles zurücksetzen“). */
    @Synchronized
    fun cancelArmedAlarm(context: Context) {
        val app = context.applicationContext
        cancelByRequestCode(app, SINGLE_ALARM_REQUEST_CODE)
        cancelByRequestCode(app, TEST_ALARM_REQUEST_CODE)
        lastArmFailed = false
    }

    private fun armOrCancel(app: Context, spec: NextAlarmSpec?): Boolean {
        if (spec == null) {
            cancelByRequestCode(app, SINGLE_ALARM_REQUEST_CODE)
            Log.d(TAG, "Kein zukünftiger Wecker fällig – System-Wecker deaktiviert")
            return true
        }
        return armRawSystemAlarm(
            context = app,
            requestCode = SINGLE_ALARM_REQUEST_CODE,
            triggerUtcMs = spec.triggerUtcMs,
            key = spec.alarmKey,
            message = spec.message,
            snoozeMinutes = spec.behavior.snoozeMinutes.toInt(),
            risingVolume = spec.behavior.risingVolume,
            vibrateOnly = spec.behavior.vibrateOnly,
            ringtoneUri = spec.behavior.customRingtoneUri
        )
    }

    private fun armRawSystemAlarm(
        context: Context,
        requestCode: Int,
        triggerUtcMs: Long,
        key: String,
        message: String,
        snoozeMinutes: Int,
        risingVolume: Boolean,
        vibrateOnly: Boolean,
        ringtoneUri: String?
    ): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val fireIntent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra(EXTRA_KEY, key)
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_SNOOZE_MINUTES, snoozeMinutes)
            putExtra(EXTRA_RISING_VOLUME, risingVolume)
            putExtra(EXTRA_VIBRATE_ONLY, vibrateOnly)
            if (!ringtoneUri.isNullOrBlank()) putExtra(EXTRA_RINGTONE_URI, ringtoneUri)
        }
        val firePi = PendingIntent.getBroadcast(
            context,
            requestCode,
            fireIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showPi = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            alarmManager.setAlarmClock(AlarmClockInfo(triggerUtcMs, showPi), firePi)
            Log.d(TAG, "setAlarmClock geplant: key=$key um ${Date(triggerUtcMs)} ($triggerUtcMs)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "setAlarmClock fehlgeschlagen für $key", e)
            false
        }
    }

    private fun cancelByRequestCode(context: Context, requestCode: Int) {
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, AlarmReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(pi)
        pi.cancel()
    }
}
