package de.schichtwecker.app

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.graphics.toColorInt
import androidx.lifecycle.lifecycleScope
import de.schichtwecker.app.databinding.ActivityAlarmBinding
import de.schichtwecker.app.uniffi.VisualDesign
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Schlanker nativer XML-Wecker-Bildschirm über dem Sperrbildschirm (0 MB Compose-Overhead).
 * Unterstützt Classic- und Anime-Design sowie den Window-Flag-Fallback für Android 8.0 (API 26).
 */
class AlarmActivity : ComponentActivity() {

    companion object {
        private const val TAG = "SchichtplanAlarm"

        @Volatile
        var isVisible = false
            private set
    }

    private lateinit var binding: ActivityAlarmBinding
    private var activeAnimator: ObjectAnimator? = null

    override fun onResume() {
        super.onResume()
        isVisible = true
        AlarmService.onAlarmScreenVisible()
    }

    override fun onPause() {
        isVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        activeAnimator?.cancel()
        activeAnimator = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Log.d(TAG, "AlarmActivity.onCreate()")

        configureLockscreenVisibility()

        binding = ActivityAlarmBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiStyles.applySystemBarsInsets(binding.alarmContent)

        val fallbackMessage = intent.getStringExtra(AlarmCoordinator.EXTRA_MESSAGE)
        if (AlarmService.ringing.value == null && fallbackMessage != null) {
            startForegroundService(AlarmService.startIntent(this, "fallback", fallbackMessage))
        }

        val engine = runCatching { CoreHolder.get(this) }.getOrNull()
        val state = runCatching { engine?.getState() }.getOrNull()
        val isAnime = state?.design == VisualDesign.ANIME

        applyDesignStyle(isAnime)

        val defaultDismiss = engine?.translate("native.alarm.dismiss") ?: "Aus"
        val appLocale = engine?.let { Locale.forLanguageTag(it.effectiveLanguageCode()) } ?: Locale.getDefault()
        binding.alarmBtnDismiss.text = defaultDismiss.uppercase(appLocale)

        binding.alarmBtnDismiss.setOnClickListener {
            sendAction(AlarmService.ACTION_DISMISS)
        }
        binding.alarmBtnSnooze.setOnClickListener {
            sendAction(AlarmService.ACTION_SNOOZE)
        }

        fun updateTexts(ringing: AlarmService.Ringing?) {
            val snoozeMin = ringing?.snoozeMinutes ?: state?.behavior?.snoozeMinutes?.toInt() ?: 5
            val msg = ringing?.message
                ?: fallbackMessage
                ?: engine?.translate("native.alarm.fallbackTitle")
                ?: "Wecker!"
            binding.alarmMessage.text = msg
            binding.alarmBtnSnooze.text = engine?.translatePlural("native.alarm.snooze", snoozeMin.toLong())
                ?: "Schlummern $snoozeMin Min."
        }

        updateTexts(AlarmService.ringing.value)

        lifecycleScope.launch {
            var seenRinging = AlarmService.ringing.value != null
            AlarmService.ringing.collect { current ->
                if (current != null) {
                    seenRinging = true
                    updateTexts(current)
                } else if (seenRinging || fallbackMessage == null) {
                    finish()
                }
            }
        }
    }

    private fun configureLockscreenVisibility() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            // Fallback für Android 8.0 (API 26)
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun applyDesignStyle(isAnime: Boolean) {
        activeAnimator?.cancel()
        if (isAnime) {
            binding.alarmRoot.setBackgroundResource(R.drawable.bg_alarm_root_anime)
            binding.alarmClassicIcon.visibility = View.GONE
            binding.alarmAnimeMascot.visibility = View.VISIBLE
            binding.alarmClockText.setTextColor("#FFD9EA".toColorInt())
            binding.alarmMessage.setTextColor("#F4EAF8".toColorInt())
            binding.alarmMessage.setBackgroundResource(R.drawable.bg_alarm_bubble_anime)
            binding.alarmBtnDismiss.setBackgroundResource(R.drawable.bg_alarm_dismiss_anime)
            binding.alarmBtnDismiss.setTextColor("#4A0A2B".toColorInt())
            binding.alarmBtnSnooze.setBackgroundResource(R.drawable.bg_alarm_snooze_anime)
            binding.alarmBtnSnooze.setTextColor("#CDBDFF".toColorInt())

            activeAnimator = ObjectAnimator.ofFloat(binding.alarmAnimeMascot, View.ROTATION, -7f, 7f).apply {
                duration = 280L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        } else {
            binding.alarmRoot.setBackgroundColor("#12131A".toColorInt())
            binding.alarmClassicIcon.visibility = View.VISIBLE
            binding.alarmAnimeMascot.visibility = View.GONE
            binding.alarmClockText.setTextColor("#B8C5FF".toColorInt())
            binding.alarmMessage.setTextColor("#8F909A".toColorInt())
            binding.alarmMessage.background = null
            binding.alarmBtnDismiss.setBackgroundResource(R.drawable.bg_alarm_dismiss_classic)
            binding.alarmBtnDismiss.setTextColor(Color.WHITE)
            binding.alarmBtnSnooze.setBackgroundResource(R.drawable.bg_alarm_snooze_classic)
            binding.alarmBtnSnooze.setTextColor("#B8C5FF".toColorInt())

            val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.95f, 1.05f)
            val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.95f, 1.05f)
            activeAnimator = ObjectAnimator.ofPropertyValuesHolder(binding.alarmClassicIcon, sx, sy).apply {
                duration = 1200L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
    }

    private fun sendAction(action: String) {
        startService(AlarmService.actionIntent(this, action))
        finish()
    }
}
