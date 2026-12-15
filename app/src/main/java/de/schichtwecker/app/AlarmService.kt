package de.schichtwecker.app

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
 * Spielt den Weckton als Foreground-Service. Die [AlarmActivity] ist nur noch die Oberfläche:
 * Schließt sie sich (Ein/Aus-Taste, Home), klingelt der Wecker weiter, bis „Aus“ oder
 * „Schlummern“ gedrückt wird (Activity oder Benachrichtigung) oder nach 15 Minuten.
 */
class AlarmService : Service() {

    data class Ringing(val key: String, val message: String, val snoozeMinutes: Int)

    companion object {
        private const val TAG = "SchichtplanAlarm"
        private const val ACTION_START = "de.schichtwecker.app.action.START"
        const val ACTION_DISMISS = "de.schichtwecker.app.action.DISMISS"
        const val ACTION_SNOOZE = "de.schichtwecker.app.action.SNOOZE"
        private const val NOTIFICATION_ID_BASE = 4711
        private var notificationCounter = 0
        private const val AUTO_DISMISS_MS = 15 * 60 * 1000L
        private const val RISING_START = 0.05f
        /** Spätester Tonstart, falls der Wecker-Bildschirm nicht erscheint (z. B. Handy in Benutzung). */
        private const val SOUND_FALLBACK_MS = 1500L

        /** Laufender Dienst – damit [onAlarmScreenVisible] den Ton ohne Intent anstoßen kann. */
        private var instance: AlarmService? = null

        /**
         * Vom Wecker-Bildschirm aufgerufen, sobald er sichtbar ist (onResume). Der Ton startet
         * erst dann: Android 16 („Audio-Härtung“) behandelt Wiedergabe einer App, die nicht im
         * Vordergrund ist, als Hintergrund-Ton und will sie künftig stummschalten.
         */
        fun onAlarmScreenVisible() { instance?.startSoundIfPending() }

        private val _ringing = MutableStateFlow<Ringing?>(null)
        /** Aktuell klingelnder Wecker (null = Ruhe) – die AlarmActivity beobachtet das. */
        val ringing: StateFlow<Ringing?> = _ringing.asStateFlow()

        fun startIntent(context: Context, key: String, message: String, requestCode: Int) =
            Intent(context, AlarmService::class.java).apply {
                action = ACTION_START
                putExtra(AlarmScheduler.EXTRA_KEY, key)
                putExtra(AlarmScheduler.EXTRA_MESSAGE, message)
                putExtra(AlarmScheduler.EXTRA_REQUEST_CODE, requestCode)
            }

        fun actionIntent(context: Context, action: String) =
            Intent(context, AlarmService::class.java).setAction(action)
    }

    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    /** true, solange ein Wecker klingeln soll, der Ton aber noch nicht gestartet ist. */
    private var soundPending = false
    private val soundFallback = Runnable { startSoundIfPending() }
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val autoDismiss = Runnable {
        Log.w(TAG, "Auto-Dismiss nach 15 Min")
        stopRinging()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(
                intent.getStringExtra(AlarmScheduler.EXTRA_KEY) ?: "unbekannt",
                intent.getStringExtra(AlarmScheduler.EXTRA_MESSAGE)
                    ?: I18n.t(this, "native.alarm.defaultMessage")
            )
            ACTION_SNOOZE -> snooze()
            ACTION_DISMISS -> stopRinging()
            else -> if (_ringing.value == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    /** ID der aktuellen Wecker-Benachrichtigung. Jeder Wecker bekommt eine neue, damit
     *  SystemUI ihn als NEUE Benachrichtigung behandelt und den Vollbild-Wecker zeigt –
     *  auch wenn der vorige (z. B. Vorwecker) noch klingelt. */
    private var notificationId = NOTIFICATION_ID_BASE

    private fun start(key: String, message: String) {
        AlarmReceiver.ensureNotificationChannel(this)
        val previousId = notificationId
        notificationCounter = (notificationCounter + 1) % 1000
        notificationId = NOTIFICATION_ID_BASE + notificationCounter
        // startForeground muss nach startForegroundService() sofort erfolgen
        try {
            startForeground(
                notificationId, buildNotification(message),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } catch (e: Exception) {
            // Lieber ohne Vordergrund-Status klingeln als gar nicht
            Log.e(TAG, "startForeground fehlgeschlagen", e)
        }
        // Benachrichtigung eines noch laufenden Weckers entfernen (die neue hat eine neue ID)
        if (previousId != notificationId) getSystemService(NotificationManager::class.java)?.cancel(previousId)
        // Ein neuer Wecker ersetzt einen noch laufenden
        stopSound()
        _ringing.value = Ringing(key, message, AlarmOptions.snoozeMinutes(this))

        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "schichtplan:alarm")
                .apply { acquire(AUTO_DISMISS_MS + 60_000L) }
        }
        startVibration()
        handler.removeCallbacks(autoDismiss)
        handler.postDelayed(autoDismiss, AUTO_DISMISS_MS)

        try {
            startActivity(alarmActivityIntent())
        } catch (e: Exception) {
            // Kein Problem: Die Vollbild-Benachrichtigung zeigt die Activity bzw. Heads-up.
            Log.w(TAG, "AlarmActivity nicht direkt startbar: ${e.message}")
        }
        // Ton erst, wenn der Wecker-Bildschirm sichtbar ist (onAlarmScreenVisible) – spätestens
        // nach SOUND_FALLBACK_MS. „Nur Vibration“: kein Ton (Vibration läuft immer).
        if (!AlarmOptions.vibrateOnly(this)) {
            soundPending = true
            handler.postDelayed(soundFallback, SOUND_FALLBACK_MS)
            // Bildschirm schon sichtbar (z. B. zweiter Wecker, während der erste klingelt)?
            if (_ringing.value != null && AlarmActivity.isVisible) startSoundIfPending()
        }
    }

    /** Startet den Ton genau einmal pro Wecker (Bildschirm sichtbar oder Ersatz-Zeitpunkt). */
    private fun startSoundIfPending() {
        if (!soundPending || _ringing.value == null) return
        soundPending = false
        handler.removeCallbacks(soundFallback)
        requestAlarmFocus()
        startSound()
    }

    /** Meldet den Ton als Wecker-Ton an (Audio-Fokus) – andere Wiedergabe pausiert solange. */
    private fun requestAlarmFocus() {
        try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(alarmAttributes())
                .setOnAudioFocusChangeListener { }
                .build()
            val result = getSystemService(AudioManager::class.java).requestAudioFocus(req)
            focusRequest = req
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) Log.w(TAG, "Audio-Fokus nicht erteilt ($result) – Ton läuft trotzdem")
        } catch (e: Exception) {
            Log.w(TAG, "Audio-Fokus nicht anforderbar: ${e.message}")
        }
    }

    private fun abandonAlarmFocus() {
        focusRequest?.let {
            try { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) } catch (_: Exception) {}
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
            val ok = AlarmScheduler.scheduleAt(
                this, AlarmScheduler.snoozeKeyOf(current.key),
                System.currentTimeMillis() + current.snoozeMinutes * 60_000L,
                current.message
            )
            if (!ok) Log.e(TAG, "Schlummern konnte nicht geplant werden")
            ShiftWidget.refresh(this)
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

    private fun buildNotification(message: String): android.app.Notification {
        val fullScreen = PendingIntent.getActivity(
            this, NOTIFICATION_ID_BASE, alarmActivityIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun servicePi(action: String, rc: Int) = PendingIntent.getService(
            this, rc, actionIntent(this, action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, AlarmReceiver.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(I18n.t(this, "native.notification.title"))
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(fullScreen, true)
            .setContentIntent(fullScreen)
            .setOngoing(true)
            .addAction(0, I18n.t(this, "native.alarm.dismiss"), servicePi(ACTION_DISMISS, 1))
            .addAction(
                0, I18n.plural(this, "native.alarm.snooze", AlarmOptions.snoozeMinutes(this)),
                servicePi(ACTION_SNOOZE, 2)
            )
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** [onFailed]: Datei lesbar, aber nicht abspielbar (beschädigt, unbekanntes Format) – das meldet Android erst später. */
    private fun createPlayer(uri: Uri, onFailed: () -> Unit): MediaPlayer {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(alarmAttributes())
            player.setDataSource(this, uri)
            player.isLooping = true
            val rising = AlarmOptions.risingVolume(this)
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

    /** Lautstärke in Schritten von leise auf voll (innerhalb der Alarm-Lautstärke des Systems). */
    private fun startRisingVolume(player: MediaPlayer) {
        val steps = 30
        val stepMs = AlarmOptions.RISING_DURATION_MS / steps
        for (i in 1..steps) {
            handler.postDelayed({
                if (mediaPlayer === player) {
                    val v = RISING_START + (1f - RISING_START) * i / steps
                    try { player.setVolume(v, v) } catch (_: Exception) {}
                }
            }, stepMs * i)
        }
    }

    /** Eigener Ton bzw. Standard-Weckton, danach die übrigen Systemtöne – ein Wecker darf nicht stumm bleiben. */
    private fun soundCandidates(): List<Uri> {
        // Darf nie werfen: Scheitert schon die Auswahl des eigenen Tons, bleiben die Systemtöne
        val preferred = try { AlarmReceiver.getAlarmSoundUri(this) } catch (e: Exception) {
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

    /** Spielt den ersten abspielbaren Ton; scheitert einer (sofort oder beim Laden), kommt der nächste. */
    private fun startSound(candidates: List<Uri> = soundCandidates()) {
        val uri = candidates.firstOrNull()
        if (uri == null) {
            Log.e(TAG, "Kein Weckton abspielbar – nur Vibration")
            return
        }
        val rest = candidates.drop(1)
        try {
            mediaPlayer = createPlayer(uri) { startSound(rest) }
        } catch (e: Exception) {
            Log.e(TAG, "Weckton nicht ladbar: $uri", e)
            startSound(rest)
        }
    }

    private fun startVibration() {
        vibrator = getSystemService(VibratorManager::class.java).defaultVibrator
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 400, 800, 400, 800), 0)
        // Als Wecker-Vibration kennzeichnen – sonst kann Android sie im Lautlos-/„Bitte nicht
        // stören“-Modus oder bei reduzierter Vibration unterdrücken (wichtig bei „Nur vibrieren“)
        vibrator?.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
    }

    private fun stopSound() {
        // Laufende Lautstärke-Rampe und Auto-Dismiss verwerfen (start() setzt Auto-Dismiss neu)
        handler.removeCallbacksAndMessages(null)
        try { mediaPlayer?.let { if (it.isPlaying) it.stop(); it.release() } } catch (_: Exception) {}
        mediaPlayer = null
        try { vibrator?.cancel() } catch (_: Exception) {}
        vibrator = null
        soundPending = false
        abandonAlarmFocus()
    }
}
