package de.schichtwecker.app

import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.net.toUri
import de.schichtwecker.app.uniffi.SchichtplanEngine
import org.json.JSONObject

/**
 * Zuverlässigkeits-Check (kompatibel von Android 8.0 / API 26 bis Android 16 / API 36):
 * Prüft Systemeinstellungen, die Wecker verhindern oder verzögern können.
 */
object Reliability {

    enum class Level { CRIT, WARN, TIP }

    data class CheckRow(
        val id: String,
        val isGood: Boolean,
        val level: Level,
        val text: String,
        val target: String
    )

    data class Report(
        val checks: List<CheckRow>,
        val problemCount: Int,
        val hasCriticalProblem: Boolean,
        val firstCritical: CheckRow?,
        val isPowerSaveMode: Boolean,
        val summaryText: String
    )

    /**
     * Versionsabhängige Auswertung aller Zuverlässigkeits-Punkte mit lokalisierten Texten aus dem Rust-Core.
     */
    fun evaluateReport(context: Context, engine: SchichtplanEngine): Report {
        val rows = ArrayList<CheckRow>(6)

        // 1. Benachrichtigungen (App + Wecker-Kanal)
        val notifsOk = appNotificationsEnabled(context) && alarmChannelEnabled(context)
        rows.add(
            CheckRow(
                id = "notifications",
                isGood = notifsOk,
                level = Level.CRIT,
                text = engine.translate(if (notifsOk) "rel.notifications_ok" else "rel.notifications_bad"),
                target = "notifications"
            )
        )

        // 2. Exakte Alarme (ab Android 12 / API 31 prüf- und änderbar)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val exactOk = canScheduleExactAlarms(context)
            rows.add(
                CheckRow(
                    id = "exact",
                    isGood = exactOk,
                    level = Level.CRIT,
                    text = engine.translate(if (exactOk) "rel.exact_ok" else "rel.exact_bad"),
                    target = "exact_alarm"
                )
            )
        }

        // 3. Hintergrund-Akkubeschränkung & Standby-Gruppe (ab Android 9 / API 28)
        var bgRestricted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            bgRestricted = runCatching {
                context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted ?: false
            }.getOrDefault(false)
            rows.add(
                CheckRow(
                    id = "background",
                    isGood = !bgRestricted,
                    level = Level.CRIT,
                    text = engine.translate(if (!bgRestricted) "rel.background_ok" else "rel.background_bad"),
                    target = "app_battery"
                )
            )
        }

        // 4. Vollbild-Wecker über Sperrbildschirm (ab Android 14 / API 34 umschaltbar;
        //    auf Android 15/16+ wegen Audio-Hardening kritisch für eigene Klingeltöne & Sperrbildschirm)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fsOk = canUseFullScreenIntent(context)
            rows.add(
                CheckRow(
                    id = "fullscreen",
                    isGood = fsOk,
                    level = Level.CRIT,
                    text = engine.translate(if (fsOk) "rel.fullscreen_ok" else "rel.fullscreen_bad"),
                    target = "full_screen"
                )
            )
        }

        // 5. Standby-Bucket RESTRICTED (45), falls nicht schon backgroundRestricted aktiv ist
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !bgRestricted) {
            val bucket = runCatching {
                context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket ?: 0
            }.getOrDefault(0)
            if (bucket == UsageStatsManager.STANDBY_BUCKET_RESTRICTED) {
                rows.add(
                    CheckRow(
                        id = "bucket",
                        isGood = false,
                        level = Level.WARN,
                        text = engine.translate("rel.bucket_bad"),
                        target = "app_battery"
                    )
                )
            }
        }

        // 6. Akku-Optimierung (Empfehlung / TIP – zählt nicht als Fehler)
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm != null) {
            val ignoringOpt = runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
            rows.add(
                CheckRow(
                    id = "battery_opt",
                    isGood = ignoringOpt,
                    level = Level.TIP,
                    text = engine.translate(if (ignoringOpt) "rel.battery_opt_ok" else "rel.battery_opt_bad"),
                    target = "battery_optimization"
                )
            )
        }

        val problems = rows.filter { !it.isGood && it.level != Level.TIP }
        val firstCrit = problems.firstOrNull { it.level == Level.CRIT }
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val summary = if (problems.isEmpty()) {
            engine.translate("rel.all_ok")
        } else {
            engine.translatePlural("rel.problems", problems.size.toLong())
        }

        return Report(
            checks = rows,
            problemCount = problems.size,
            hasCriticalProblem = firstCrit != null,
            firstCritical = firstCrit,
            isPowerSaveMode = powerSave,
            summaryText = summary
        )
    }

    fun bucketName(bucket: Int): String = when (bucket) {
        5 -> "exempted"
        UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"
        UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "working_set"
        UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "frequent"
        UsageStatsManager.STANDBY_BUCKET_RARE -> "rare"
        UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "restricted"
        50 -> "never"
        else -> "unknown"
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() ?: true
        } else {
            true
        }
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() ?: true
        } else {
            true
        }
    }

    fun appNotificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: true

    fun alarmChannelEnabled(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return true
        val silentOk = nm.getNotificationChannel(AlarmReceiver.CHANNEL_ID)
            ?.let { it.importance != NotificationManager.IMPORTANCE_NONE } ?: true
        val audibleOk = nm.getNotificationChannel(AlarmReceiver.AUDIBLE_CHANNEL_ID)
            ?.let { it.importance != NotificationManager.IMPORTANCE_NONE } ?: true
        return silentOk && audibleOk
    }

    fun alarmPermissionIssue(context: Context): String = when {
        !canScheduleExactAlarms(context) -> "exact"
        !canUseFullScreenIntent(context) -> "fullscreen"
        else -> ""
    }

    fun statusJson(context: Context): String {
        val o = JSONObject()
        fun put(key: String, value: () -> Any) {
            try {
                o.put(key, value())
            } catch (e: Exception) {
                Log.w("SchichtplanAlarm", "Zuverlässigkeit: $key nicht lesbar", e)
            }
        }
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm != null) {
            put("powerSave") { pm.isPowerSaveMode }
            put("ignoringBatteryOptimizations") { pm.isIgnoringBatteryOptimizations(context.packageName) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            put("backgroundRestricted") {
                context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted ?: false
            }
            try {
                val usm = context.getSystemService(UsageStatsManager::class.java)
                if (usm != null) {
                    val bucket = usm.appStandbyBucket
                    o.put("standbyBucket", bucket)
                    o.put("standbyBucketName", bucketName(bucket))
                }
            } catch (e: Exception) {
                Log.w("SchichtplanAlarm", "Zuverlässigkeit: Standby-Gruppe nicht lesbar", e)
            }
        } else {
            o.put("backgroundRestricted", false)
        }
        put("canScheduleExactAlarms") { canScheduleExactAlarms(context) }
        var app: Boolean? = null
        var channel: Boolean? = null
        put("appNotificationsEnabled") { appNotificationsEnabled(context).also { app = it } }
        put("alarmChannelEnabled") { alarmChannelEnabled(context).also { channel = it } }
        if (app != null && channel != null) o.put("notificationsEnabled", app == true && channel == true)
        put("fullScreenIntentAllowed") { canUseFullScreenIntent(context) }
        return o.toString()
    }

    fun open(activity: Activity, target: String): Boolean {
        val channelOnly = target == "notifications" &&
            runCatching { appNotificationsEnabled(activity) && !alarmChannelEnabled(activity) }.getOrDefault(false)
        for (step in ReliabilityTargets.steps(target, channelOnly)) {
            val intent = Intent(step.action)
            if (step.packageData) intent.data = "package:${activity.packageName}".toUri()
            if (step.packageExtra) intent.putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            if (step.channelExtra) intent.putExtra(Settings.EXTRA_CHANNEL_ID, AlarmReceiver.CHANNEL_ID)
            try {
                activity.startActivity(intent)
                return true
            } catch (e: Exception) {
                Log.w("SchichtplanAlarm", "Einstellungsseite ${step.action} nicht verfügbar", e)
            }
        }
        return false
    }
}

object ReliabilityTargets {

    data class Step(
        val action: String,
        val packageData: Boolean = false,
        val packageExtra: Boolean = false,
        val channelExtra: Boolean = false
    )

    val TARGETS = setOf("battery_saver", "app_battery", "battery_optimization", "notifications", "full_screen", "exact_alarm")

    const val ACTION_APP_BATTERY_USAGE = "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL"
    private const val ACTION_MANAGE_FULL_SCREEN = "android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT"
    private const val ACTION_REQUEST_EXACT_ALARM = "android.settings.REQUEST_SCHEDULE_EXACT_ALARM"

    fun fromPermissionIssue(issue: String): String? = when (issue) {
        "exact" -> "exact_alarm"
        "fullscreen" -> "full_screen"
        else -> null
    }

    private val APP_DETAILS = Step(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageData = true)
    private val APP_NOTIFICATIONS = Step(Settings.ACTION_APP_NOTIFICATION_SETTINGS, packageExtra = true)

    fun steps(target: String, channelOnly: Boolean = false): List<Step> = when (target) {
        "battery_saver" -> listOf(
            Step(Settings.ACTION_BATTERY_SAVER_SETTINGS),
            Step(Intent.ACTION_POWER_USAGE_SUMMARY),
            APP_DETAILS
        )
        "app_battery" -> listOf(
            Step(ACTION_APP_BATTERY_USAGE, packageData = true),
            APP_DETAILS
        )
        "battery_optimization" -> listOf(
            Step(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Step(ACTION_APP_BATTERY_USAGE, packageData = true),
            APP_DETAILS
        )
        "notifications" -> (if (channelOnly) listOf(
            Step(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, packageExtra = true, channelExtra = true)
        ) else emptyList()) + listOf(APP_NOTIFICATIONS, APP_DETAILS)
        "full_screen" -> listOf(
            Step(ACTION_MANAGE_FULL_SCREEN, packageData = true),
            APP_DETAILS
        )
        "exact_alarm" -> listOf(
            Step(ACTION_REQUEST_EXACT_ALARM, packageData = true),
            APP_DETAILS
        )
        else -> emptyList()
    }
}
