package de.schichtwecker.app

import android.content.Context
import de.schichtwecker.app.uniffi.SchichtplanEngine
import java.util.Locale

/**
 * Thread-sicherer Singleton-Zugriff auf den Rust-Core ([SchichtplanEngine]).
 *
 * Speichert `state.json` ausschließlich im Device-Protected Storage
 * (`createDeviceProtectedStorageContext().filesDir`), damit `BootReceiver`, `AlarmReceiver`
 * und `AlarmService` auch im Direct-Boot-Modus (nach nächtlichem Neustart vor der ersten
 * PIN-Eingabe) uneingeschränkt funktionieren.
 */
object CoreHolder {
    @Volatile
    private var engine: SchichtplanEngine? = null

    fun get(context: Context): SchichtplanEngine {
        val app = context.applicationContext
        val instance = engine ?: synchronized(this) {
            engine ?: createEngine(app).also { engine = it }
        }
        LegacyMigrator.migrateIfUnlocked(app, instance)
        return instance
    }

    /** Aktualisiert die Systemsprache im Rust-Core (z. B. bei `ACTION_LOCALE_CHANGED`). */
    fun notifyLocaleChanged(context: Context) {
        val tag = Locale.getDefault().toLanguageTag()
        get(context).setSystemLanguage(tag)
    }

    private fun createEngine(app: Context): SchichtplanEngine {
        val deviceProtected = app.createDeviceProtectedStorageContext()
        // JNA greift beim Laden auf `jna.tmpdir` (sonst `java.io.tmpdir` im Credential-Encrypted
        // Storage) zu – im Direct-Boot-Modus vor der ersten PIN-Eingabe existiert nur `deviceProtected.cacheDir`.
        runCatching {
            val dpCache = deviceProtected.cacheDir
            if (!dpCache.exists()) dpCache.mkdirs()
            System.setProperty("jna.tmpdir", dpCache.absolutePath)
        }
        val storageDir = deviceProtected.filesDir.absolutePath
        val systemTag = Locale.getDefault().toLanguageTag()
        return SchichtplanEngine.open(storageDir, systemTag)
    }
}
