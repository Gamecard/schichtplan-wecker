package de.schichtwecker.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import de.schichtwecker.app.uniffi.SchichtplanEngine
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Einmalige, Direct-Boot-sichere Datenmigration von `schichtplan-wecker` v1.x (bis v1.21) auf v2.0.
 *
 * WICHTIG (Direct Boot):
 * Die alten `SharedPreferences("app_state")` und `SharedPreferences("schichtplan_prefs")` aus v1.21
 * liegen im Credential-Encrypted Storage. Vor dem ersten Entsperren nach einem Neustart
 * (`UserManager.isUserUnlocked == false`) wirft Android beim Zugriff darauf eine `IllegalStateException`.
 *
 * Deshalb prüft [migrateIfUnlocked] zwingend `isUserUnlocked == true`. Ist das Gerät noch gesperrt,
 * wird NICHT migriert, sondern ein dynamischer Receiver auf `Intent.ACTION_USER_UNLOCKED` registriert
 * (zusätzlich zu `BOOT_COMPLETED` im Manifest), der die Migration sofort nach dem Entsperren nachholt.
 */
object LegacyMigrator {
    private const val TAG = "SchichtplanAlarm"

    private const val LEGACY_STATE_PREFS = "app_state"
    private const val LEGACY_STATE_KEY = "state"

    private const val LEGACY_STORE_PREFS = "alarm_store"
    private const val LEGACY_STORE_KEY = "alarms"

    private const val LEGACY_OPTIONS_PREFS = "alarm_options"
    private const val LEGACY_UI_PREFS = "ui_prefs"
    private const val LEGACY_RINGTONE_PREFS = "schichtplan_prefs"

    @Volatile
    private var migrationVerifiedDone = false

    private val unlockReceiverRegistered = AtomicBoolean(false)

    data class LockedFallbackAlarm(
        val key: String,
        val message: String,
        val triggerUtcMs: Long,
        val requestCode: Int
    )

    /**
     * Führt die v1.21-Migration genau einmal aus, sobald das Gerät entsperrt ist.
     * @return `true`, wenn die Migration bereits abgeschlossen ist (vorher oder jetzt),
     *         `false`, wenn das Gerät noch im Direct-Boot-Lock ist und auf `ACTION_USER_UNLOCKED` wartet.
     */
    fun migrateIfUnlocked(context: Context, engine: SchichtplanEngine): Boolean {
        if (migrationVerifiedDone) return true

        val app = context.applicationContext
        if (engine.getState().migratedFromV1) {
            migrationVerifiedDone = true
            return true
        }

        val userManager = app.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) {
            Log.i(TAG, "Direct Boot aktiv (Gerät gesperrt) – v1-Migration wartet auf ACTION_USER_UNLOCKED")
            registerUnlockListenerOnce(app)
            return false
        }

        synchronized(this) {
            if (migrationVerifiedDone || engine.getState().migratedFromV1) {
                migrationVerifiedDone = true
                return true
            }
            return try {
                performMigrationUnlocked(app, engine)
                migrationVerifiedDone = true
                true
            } catch (e: Exception) {
                Log.e(TAG, "v1-Datenmigration fehlgeschlagen", e)
                false
            }
        }
    }

    /**
     * Direct-Boot-Notfall-Lesepfad: Falls die App vor dem allerersten Entsperren nach dem v2.0-Update
     * im gesperrten Zustand (`LOCKED_BOOT_COMPLETED`) startet, liest diese Funktion AUSSCHLIESSLICH
     * den bereits im Device-Protected Storage liegenden `alarm_store` aus v1.21.
     */
    fun peekLockedLegacyAlarm(context: Context, nowMs: Long): LockedFallbackAlarm? {
        return try {
            val deviceCtx = context.applicationContext.createDeviceProtectedStorageContext()
            val raw = deviceCtx.getSharedPreferences(LEGACY_STORE_PREFS, Context.MODE_PRIVATE)
                .getString(LEGACY_STORE_KEY, null) ?: return null
            val obj = JSONObject(raw)
            var earliest: LockedFallbackAlarm? = null
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val entry = obj.optJSONObject(k) ?: continue
                val millis = entry.optLong("millis", 0L)
                if (millis <= nowMs) continue
                if (earliest == null || millis < earliest.triggerUtcMs) {
                    earliest = LockedFallbackAlarm(
                        key = k,
                        message = entry.optString("message", "Wecker"),
                        triggerUtcMs = millis,
                        requestCode = entry.optInt("rc", AlarmCoordinator.SINGLE_ALARM_REQUEST_CODE)
                    )
                }
            }
            earliest
        } catch (e: Exception) {
            Log.w(TAG, "Konnte Device-Protected alarm_store im gesperrten Zustand nicht lesen", e)
            null
        }
    }

    private fun registerUnlockListenerOnce(app: Context) {
        if (!unlockReceiverRegistered.compareAndSet(false, true)) return
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                        Log.i(TAG, "ACTION_USER_UNLOCKED empfangen – starte zurückgestellte v1-Migration")
                        try {
                            app.unregisterReceiver(this)
                        } catch (_: Exception) {
                        }
                        AlarmCoordinator.syncNextAlarm(app)
                        ShiftWidget.refresh(app)
                    }
                }
            }
            ContextCompat.registerReceiver(
                app,
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            unlockReceiverRegistered.set(false)
            Log.w(TAG, "Konnte ACTION_USER_UNLOCKED-Receiver nicht registrieren", e)
        }
    }

    private fun performMigrationUnlocked(app: Context, engine: SchichtplanEngine) {
        val deviceCtx = app.createDeviceProtectedStorageContext()

        val legacyStateJson = app.getSharedPreferences(LEGACY_STATE_PREFS, Context.MODE_PRIVATE)
            .getString(LEGACY_STATE_KEY, null)

        // alarm_store lag ab v1.19 im Device-Protected Storage, davor im normalen App-Storage
        val legacyStoreJson = deviceCtx.getSharedPreferences(LEGACY_STORE_PREFS, Context.MODE_PRIVATE)
            .getString(LEGACY_STORE_KEY, null)
            ?: app.getSharedPreferences(LEGACY_STORE_PREFS, Context.MODE_PRIVATE)
                .getString(LEGACY_STORE_KEY, null)

        val optPrefs = deviceCtx.getSharedPreferences(LEGACY_OPTIONS_PREFS, Context.MODE_PRIVATE)
        val legacyOptionsJson = if (optPrefs.all.isNotEmpty()) {
            JSONObject().apply {
                if (optPrefs.contains("snooze_minutes")) put("snoozeMinutes", optPrefs.getInt("snooze_minutes", 5))
                if (optPrefs.contains("rising_volume")) put("risingVolume", optPrefs.getBoolean("rising_volume", false))
                if (optPrefs.contains("vibrate_only")) put("vibrateOnly", optPrefs.getBoolean("vibrate_only", false))
            }.toString()
        } else null

        val uiPrefs = deviceCtx.getSharedPreferences(LEGACY_UI_PREFS, Context.MODE_PRIVATE)
        val legacyLang = uiPrefs.getString("language", null)
        val legacyDesign = uiPrefs.getString("design", null)

        val ringPrefs = app.getSharedPreferences(LEGACY_RINGTONE_PREFS, Context.MODE_PRIVATE)
        val useCustomRing = ringPrefs.getBoolean("use_custom_ringtone", false)
        val ringUri = if (useCustomRing) ringPrefs.getString("ringtone_uri", null) else null
        val ringName = if (useCustomRing) ringPrefs.getString("ringtone_name", null) else null

        val nowMs = System.currentTimeMillis()
        val tzId = TimeZone.getDefault().id

        val report = engine.migrateFromV1(
            legacyAppStateJson = legacyStateJson,
            legacyAlarmStoreJson = legacyStoreJson,
            legacyAlarmOptionsJson = legacyOptionsJson,
            legacyLanguageSetting = legacyLang,
            legacyDesignSetting = legacyDesign,
            legacyRingtoneUri = ringUri,
            legacyRingtoneName = ringName,
            nowUtcMs = nowMs,
            tzId = tzId
        )

        if (report.performed) {
            cancelLegacyPendingIntents(app, report.legacyRequestCodesToCancel)
            Log.i(
                TAG,
                "v1-Migration abgeschlossen: ${report.migratedPatternDays} Mustertage, " +
                    "${report.migratedExceptions} Ausnahmen, ${report.migratedOverrides} Tausche, " +
                    "${report.migratedManualAlarms} Einzelwecker, ${report.legacyRequestCodesToCancel.size} Alt-Alarme entfernt"
            )
        }
    }

    private fun cancelLegacyPendingIntents(app: Context, requestCodes: List<Int>) {
        if (requestCodes.isEmpty()) return
        val alarmManager = app.getSystemService(AlarmManager::class.java) ?: return
        var canceled = 0
        for (rc in requestCodes) {
            val pi = PendingIntent.getBroadcast(
                app,
                rc,
                Intent(app, AlarmReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                alarmManager.cancel(pi)
                pi.cancel()
                canceled++
            }
        }
        Log.d(TAG, "$canceled alte PendingIntents aus v1.x beim AlarmManager abgeräumt")
    }
}
