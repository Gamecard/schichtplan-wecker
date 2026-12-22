package de.schichtwecker.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import android.widget.RemoteViews
import java.util.Calendar
import java.util.TimeZone

/**
 * Startbildschirm-Widget: Heutige & morgige Schicht + nächster Wecker direkt aus dem Rust-Core.
 *
 * Verwendet keinen periodischen Hintergrund-Timer (`updatePeriodMillis = 0`), sondern aktualisiert
 * sich nur bei Plan-/Wecker-Änderungen und einmal täglich kurz nach Mitternacht per nicht weckendem
 * `AlarmManager.RTC`-Alarm (~0 % Akkuverbrauch).
 */
class ShiftWidget : AppWidgetProvider() {

    companion object {
        private const val TAG = "SchichtplanAlarm"
        const val ACTION_MIDNIGHT = "de.schichtwecker.app.action.WIDGET_MIDNIGHT"

        /**
         * Zeichnet alle platzierten Widgets neu.
         * Darf NIE werfen: Vor dem ersten Entsperren nach einem Neustart (Direct Boot) sind Widgets
         * vom Android-System gesperrt (`getAppWidgetIds` wirft `IllegalStateException`) -> sofortiger Return.
         */
        fun refresh(context: Context) {
            try {
                val app = context.applicationContext
                if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
                val mgr = AppWidgetManager.getInstance(app) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(app, ShiftWidget::class.java))
                if (ids.isEmpty()) return
                val views = buildViews(app)
                ids.forEach { mgr.updateAppWidget(it, views) }
                scheduleMidnight(app)
            } catch (e: Exception) {
                Log.w(TAG, "Widget konnte nicht aktualisiert werden", e)
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val engine = CoreHolder.get(context)
            val summary = engine.getWidgetSummary(
                nowUtcMs = System.currentTimeMillis(),
                tzId = TimeZone.getDefault().id
            )

            val views = RemoteViews(context.packageName, R.layout.widget_shift)
            views.setTextViewText(R.id.widget_today, summary.todayLine)
            views.setTextViewText(R.id.widget_tomorrow, summary.tomorrowLine)
            views.setTextViewText(R.id.widget_alarm, summary.nextAlarmLine)

            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openIntent)
            return views
        }

        private fun midnightIntent(context: Context) = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ShiftWidget::class.java).setAction(ACTION_MIDNIGHT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        /** Nicht weckender Alarm kurz nach Mitternacht (wird erst zugestellt, wenn das Gerät ohnehin aufwacht). */
        private fun scheduleMidnight(context: Context) {
            val c = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 5)
                set(Calendar.MILLISECOND, 0)
            }
            context.getSystemService(AlarmManager::class.java)
                ?.set(AlarmManager.RTC, c.timeInMillis, midnightIntent(context))
        }
    }

    override fun onUpdate(context: Context, mgr: AppWidgetManager, appWidgetIds: IntArray) {
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_MIDNIGHT) refresh(context)
    }

    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(midnightIntent(context))
    }
}
