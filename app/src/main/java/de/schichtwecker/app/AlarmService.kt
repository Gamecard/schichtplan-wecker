package de.schichtwecker.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Spielt den Weckton und die Vibration als Foreground-Service (kompatibel ab Android 8.0 / API 26 bis API 36).
 */
class AlarmService : Service() {

    data class Ringing(
        val key: String,
        val message: String,
        val snoozeMinutes: Int,
        val risingVolume: Boolean,
        val vibrateOnly: Boolean,
        val ringtoneUri: String?
    )

    companion object {
        private const val TAG = "SchichtplanAlarm"
        private const val ACTION_START = "de.schichtwecker.app.action.START"
        const val ACTION_DISMISS = "de.schichtwecker.app.action.DISMISS"
        const val ACTION_SNOOZE = "de.schichtwecker.app.action.SNOOZE"

        private const val NOTIFICATION_ID_BASE = 4711
        private var notificationCounter = 0
        private const val AUTO_DISMISS_MS = 15 * 60 * 1000L
        private const val RISING_DURATION_MS = 60_000L
        private const val RISING_START = 0.05f
        private const val SOUND_FALLBACK_MS = 1500L

        private var instance: AlarmService? = null

        /** Vom Wecker-Bildschirm (`AlarmActivity.onResume`) aufgerufen, sobald er sichtbar ist (Android-16-Audio-Härtung). */
        fun onAlarmScreenVisible() {
            instance?.handleAlarmScreenVisible()
        }

        private val _ringing = MutableStateFlow<Ringing?>(null)
        val ringing: StateFlow<Ringing?> = _ringing.asStateFlow()

        fun startIntent(
            context: Context,
            key: String,
            message: String,
            snoozeMinutes: Int = 5,
            risingVolume: Boolean = false,
            vibrateOnly: Boolean = false,
            ringtoneUri: String? = null
        ) = Intent(context, AlarmService::class.java).apply {
            action = ACTION_START
            putExtra(AlarmCoordinator.EXTRA_KEY, key)
            putExtra(AlarmCoordinator.EXTRA_MESSAGE, message)
            putExtra(AlarmCoordinator.EXTRA_SNOOZE_MINUTES, snoozeMinutes)
            putExtra(AlarmCoordinator.EXTRA_RISING_VOLUME, risingVolume)
            putExtra(AlarmCoordinator.EXTRA_VIBRATE_ONLY, vibrateOnly)
            if (!ringtoneUri.isNullOrBlank()) putExtra(AlarmCoordinator.EXTRA_RINGTONE_URI, ringtoneUri)
        }

        fun actionIntent(context: Context, action: String) =
            Intent(context, AlarmService::class.java).setAction(action)
    }

    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var soundPending = false
    private var usingAudibleChannelFallback = false
    private val soundFallback = Runnable { startSoundIfPending() }
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoDismiss = Runnable {
        Log.w(TAG, "Auto-Dismiss nach 15 Min")
        stopRinging()
    }
    private var notificationId = NOTIFICATION_ID_BASE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val state = runCatching { CoreHolder.get(this).getState() }.getOrNull()
                val key = intent.getStringExtra(AlarmCoordinator.EXTRA_KEY) ?: "unbekannt"
                val defaultMsg = runCatching {
                    CoreHolder.get(this).translate("native.alarm.defaultMessage")
                }.getOrDefault("Zeit aufzustehen!")
                val msg = intent.getStringExtra(AlarmCoordinator.EXTRA_MESSAGE) ?: defaultMsg
                val snoozeMin = intent.getIntExtra(
                    AlarmCoordinator.EXTRA_SNOOZE_MINUTES,
                    state?.behavior?.snoozeMinutes?.toInt() ?: 5
                )
                val rising = intent.getBooleanExtra(
                    AlarmCoordinator.EXTRA_RISING_VOLUME,
                    state?.behavior?.risingVolume ?: false
                )
                val vibOnly = intent.getBooleanExtra(
                    AlarmCoordinator.EXTRA_VIBRATE_ONLY,
                    state?.behavior?.vibrateOnly ?: false
                )
                val ringUri = intent.getStringExtra(AlarmCoordinator.EXTRA_RINGTONE_URI)
                    ?: state?.behavior?.customRingtoneUri
                start(Ringing(key, msg, snoozeMin, rising, vibOnly, ringUri))
            }
            ACTION_SNOOZE -> snooze()
            ACTION_DISMISS -> stopRinging()
            else -> if (_ringing.value == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(spec: Ringing) {
        AlarmReceiver.ensureNotificationChannel(this)
        stopSound()
        usingAudibleChannelFallback = false
        _ringing.value = spec

        postForegroundNotification(spec, audibleFallback = false)

        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "schichtplan:alarm")
                ?.apply { acquire(AUTO_DISMISS_MS + 60_000L) }
        }

        startVibration()
        handler.removeCallbacks(autoDismiss)
        handler.postDelayed(autoDismiss, AUTO_DISMISS_MS)

        try {
            startActivity(alarmActivityIntent())
        } catch (e: Exception) {
            Log.w(TAG, "AlarmActivity nicht direkt aus Hintergrund startbar (FullScreenIntent übernimmt): ${e.message}")
        }

        if (!spec.vibrateOnly) {
            soundPending = true
            if (AlarmActivity.isVisible) {
                startSoundIfPending()
            } else {
                handler.postDelayed(soundFallback, SOUND_FALLBACK_MS)
            }
        }
    }

    private fun postForegroundNotification(spec: Ringing, audibleFallback: Boolean) {
        val previousId = notificationId
        notificationCounter = (notificationCounter + 1) % 1000
        notificationId = NOTIFICATION_ID_BASE + notificationCounter

        val notification = buildNotification(spec.message, spec.snoozeMinutes, audibleFallback)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(notificationId, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground fehlgeschlagen", e)
        }

        if (previousId != notificationId) {
            getSystemService(NotificationManager::class.java)?.cancel(previousId)
        }
    }

    private fun handleAlarmScreenVisible() {
        val current = _ringing.value ?: return
        if (soundPending) {
            startSoundIfPending()
        } else if (usingAudibleChannelFallback && !current.vibrateOnly && mediaPlayer == null) {
            // Nutzer hat die Benachrichtigung geöffnet -> AlarmActivity ist jetzt im Vordergrund:
            // SystemUI-Fallbackton ablösen und auf eigenen MediaPlayer (inkl. eigenem Klingelton) wechseln.
            usingAudibleChannelFallback = false
            postForegroundNotification(current, audibleFallback = false)
            requestAlarmFocus()
            startSound(soundCandidates(current.ringtoneUri), current.risingVolume)
        }
    }

    private fun startSoundIfPending() {
        val current = _ringing.value ?: return
        if (!soundPending) return
        soundPending = false
        handler.removeCallbacks(soundFallback)

        // Android 15/16+ Audio-Hardening schaltet `MediaPlayer` im Hintergrund stumm, wenn
        // `AlarmActivity` nicht sichtbar werden konnte (z. B. `USE_FULL_SCREEN_INTENT` verweigert,
        // Schlafenszeitmodus oder Handy entsperrt in anderer App). Über den hörbaren System-Kanal
        // mit `FLAG_INSISTENT` spielt `SystemUI` den Weckton zuverlässig in Dauerschleife ab.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            !AlarmActivity.isVisible &&
            canUseAudibleNotificationFallback()
        ) {
            Log.i(TAG, "AlarmActivity nicht sichtbar – starte AudioHardening-sicheren SystemUI-Weckton")
            usingAudibleChannelFallback = true
            postForegroundNotification(current, audibleFallback = true)
            return
        }

        requestAlarmFocus()
        startSound(soundCandidates(current.ringtoneUri), current.risingVolume)
    }

    private fun canUseAudibleNotificationFallback(): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val ch = nm.getNotificationChannel(AlarmReceiver.AUDIBLE_CHANNEL_ID) ?: return false
        return ch.importance != NotificationManager.IMPORTANCE_NONE && ch.sound != null
    }

    private fun requestAlarmFocus() {
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(alarmAttributes())
                .setOnAudioFocusChangeListener { }
                .build()
            val result = getSystemService(AudioManager::class.java)?.requestAudioFocus(req)
            focusRequest = req
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Log.w(TAG, "Audio-Fokus nicht erteilt ($result) – Ton läuft trotzdem")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio-Fokus nicht anforderbar: ${e.message}")
        }
    }

    private fun abandonAlarmFocus() {
        focusRequest?.let {
            try {
                getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it)
            } catch (_: Exception) {
            }
        }
        focusRequest = null
    }

    private fun alarmAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun snooze() {
        val current = _ringing.value
        if (current != null) {
            val ok = if (current.key == AlarmCoordinator.TEST_ALARM_KEY) {
                AlarmCoordinator.scheduleTestSnooze(this, current.message, current.snoozeMinutes)
            } else {
                AlarmCoordinator.scheduleSnooze(this, current.key, current.message)
            }
            if (!ok) Log.e(TAG, "Schlummern konnte nicht geplant werden")
        }
        stopRinging()
    }

    private fun stopRinging() {
        handler.removeCallbacks(autoDismiss)
        stopSound()
        _ringing.value = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacks(autoDismiss)
        stopSound()
        _ringing.value = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun alarmActivityIntent() = Intent(this, AlarmActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun buildNotification(
        message: String,
        snoozeMinutes: Int,
        audibleFallback: Boolean = false
    ): Notification {
        val fullScreen = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_BASE,
            alarmActivityIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun servicePi(action: String, rc: Int) = PendingIntent.getService(
            this,
            rc,
            actionIntent(this, action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val (title, dismissTxt, snoozeTxt) = try {
            val engine = CoreHolder.get(this)
            Triple(
                engine.translate("native.notification.title"),
                engine.translate("native.alarm.dismiss"),
                engine.translatePlural("native.alarm.snooze", snoozeMinutes.toLong())
            )
        } catch (_: Exception) {
            Triple("⏰ Schicht-Wecker", "Aus", "Schlummern $snoozeMinutes Min.")
        }

        val channelId = if (audibleFallback) {
            AlarmReceiver.AUDIBLE_CHANNEL_ID
        } else {
            AlarmReceiver.CHANNEL_ID
        }

        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullScreen, true)
            .setContentIntent(fullScreen)
            .setOngoing(true)
            .setOnlyAlertOnce(!audibleFallback)
            .addAction(0, dismissTxt, servicePi(ACTION_DISMISS, 1))
            .addAction(0, snoozeTxt, servicePi(ACTION_SNOOZE, 2))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
            .apply {
                if (audibleFallback) {
                    flags = flags or Notification.FLAG_INSISTENT
                }
            }
    }

    private fun createPlayer(uri: Uri, rising: Boolean, onFailed: () -> Unit): MediaPlayer {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(alarmAttributes())
            player.setDataSource(this, uri)
            player.isLooping = true
            if (rising) player.setVolume(RISING_START, RISING_START)
            player.setOnPreparedListener {
                it.start()
                if (rising) startRisingVolume(it)
            }
            player.setOnErrorListener { mp, what, extra ->
                Log.e(TAG, "Weckton nicht abspielbar ($what/$extra): $uri")
                if (mediaPlayer === mp) {
                    mediaPlayer = null
                    mp.release()
                    onFailed()
                }
                true
            }
            player.prepareAsync()
            return player
        } catch (e: Exception) {
            player.release()
            throw e
        }
    }

    private fun startRisingVolume(player: MediaPlayer) {
        val steps = 30
        val stepMs = RISING_DURATION_MS / steps
        for (i in 1..steps) {
            handler.postDelayed({
                if (mediaPlayer === player) {
                    val v = RISING_START + (1f - RISING_START) * i / steps
                    try {
                        player.setVolume(v, v)
                    } catch (_: Exception) {
                    }
                }
            }, stepMs * i)
        }
    }

    private fun soundCandidates(preferredCustomUri: String?): List<Uri> {
        val preferred = try {
            AlarmReceiver.resolveAlarmSoundUri(this, preferredCustomUri)
        } catch (e: Exception) {
            Log.e(TAG, "Weckton nicht ermittelbar", e)
            null
        }
        return listOfNotNull(
            preferred,
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ).distinct()
    }

    private fun startSound(candidates: List<Uri>, rising: Boolean) {
        val uri = candidates.firstOrNull()
        if (uri == null) {
            Log.e(TAG, "Kein Weckton abspielbar – nur Vibration")
            return
        }
        val rest = candidates.drop(1)
        try {
            mediaPlayer = createPlayer(uri, rising) { startSound(rest, rising) }
        } catch (e: Exception) {
            Log.e(TAG, "Weckton nicht ladbar: $uri", e)
            startSound(rest, rising)
        }
    }

    private fun resolveVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        }
    }

    private fun startVibration() {
        val vib = resolveVibrator() ?: return
        vibrator = vib
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 400, 800, 400, 800), 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vib.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vib.vibrate(effect, alarmAttributes())
        }
    }

    private fun stopSound() {
        handler.removeCallbacksAndMessages(null)
        try {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {
        }
        mediaPlayer = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
        soundPending = false
        usingAudibleChannelFallback = false
        abandonAlarmFocus()
    }
}
