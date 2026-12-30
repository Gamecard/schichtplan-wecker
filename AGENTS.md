# Projekt: Schichtwecker v2.0+ (Rust Core + Mozilla UniFFI + Thin Native Kotlin XML)

## Architektur-Grundsätze (WICHTIG – NICHT BRECHEN)

1. **Rust-Core-First (`rust-core/`):**
   - Die **gesamte** Geschäftslogik liegt in Rust (`chrono`, `chrono-tz`, `serde`, `serde_json`, `uniffi`): Schichtrhythmus (1–10 Wochen, Einmal-Plan), Schichttausch (`day_overrides`), Ausnahmen/Urlaub, Feiertage (DE/AT/CH inkl. 35 CH-Teilgebiete), Berechnung des nächsten Weckzeitpunkts, Mehrsprachigkeit/CLDR-Pluralregeln, Profil-Backup (Format 2), `.ics`-Export, Einmal-Migration von v1.x und zustandslose UI-ViewModels (`ui_views.rs`).
   - **Keine Geschäftslogik in Kotlin duplizieren!** Die Kotlin-Schicht ist eine dünne, zustandslose Darstellungsschicht und Brücke zu Android-Systemdiensten (`AlarmManager`, `ForegroundService`, `AppWidgetManager`, `WindowInsets`, System-Einstellungen).
2. **Kein WebView, kein JavaScript, kein Jetpack Compose:**
   - Die Oberfläche besteht ausschließlich aus schlanken, klassischen Android XML-Views (`ViewBinding` + `RecyclerView` + programmatische Material-3-Drawables in `UiStyles.kt`).
   - Zielkorridor: **~20–45 MB RAM** bei geöffneter App und **0 MB RAM / ~0 % Akku** im Standby (keine dauerhaften Hintergrundprozesse).
3. **1-Alarm-Prinzip (`AlarmCoordinator.kt`):**
   - Es wird zu jedem Zeitpunkt **immer nur exakt 1 aktiver Wecker** per `AlarmManager.setAlarmClock()` (Request-Code `200001`) registriert – niemals hunderte Vorrats-PendingIntents (kein Konflikt mit Androids 500-Alarm-Limit).
   - **Pflicht nach jeder Zustandsänderung** (Schicht, Rhythmus, Ausnahme, Tausch, Weckzeit, Einzelwecker, Sprache, Profil-Import, Reset, Snooze, Dismiss): sofort `AlarmCoordinator.sync(context)` und `ShiftWidget.refresh(context)` aufrufen (bzw. `syncAfterStateChange()` in `MainActivity`).
4. **Zeitzonen- & Zeitumstellungs-Sicherheit (`rust-core/src/time_tz.rs`):**
   - Schichten und Weckzeiten werden strikt als lokale Wanduhrzeit (`LocalDate` / `WallTime` → `chrono::NaiveDate` / `NaiveTime`) gespeichert – **niemals** als vorberechnete UTC-Timestamps!
   - Erst für den `AlarmManager` rechnet der Rust-Core die Wanduhrzeit mit `chrono-tz` und der aktuellen Android-Systemzeitzone (`TimeZone.getDefault().id`) in UTC-Millisekunden um:
     - `LocalResult::Ambiguous(early, _late)` (Herbst-Zeitumstellung, doppelte Stunde): wählt deterministisch `early`.
     - `LocalResult::None` (Frühjahrs-Zeitumstellung, übersprungene Stunde): rückt minutengenau auf den ersten gültigen Zeitpunkt nach dem Sprung vor (z. B. `02:30` → `03:00 CEST`).

## SDK, ABIs & UniFFI-Konfiguration

- **Paket:** `de.schichtwecker.app` (unverändert gegenüber v1.x für nahtlose Store-/APK-Upgrades)
- **SDK:** `minSdk = 26` (Android 8.0), `targetSdk = 36`, `compileSdk = 36.1`
- **ABIs:** `arm64-v8a` (`aarch64-linux-android`) und `x86_64` (`x86_64-linux-android`), gebaut gegen API-26-NDK-Clang-Linker (`aarch64-linux-android26-clang`, `x86_64-linux-android26-clang`) mit **16-KB-ELF-Page-Alignment** (`-Wl,-z,max-page-size=16384`).
- **`rust-core/uniffi.toml` (KRITISCH für `minSdk = 26`):**
  - `android = true` und `java_8_compatible = true` müssen gesetzt bleiben! Ohne `java_8_compatible = true` generiert UniFFI `java.lang.ref.Cleaner` (API 33) und `Reference.reachabilityFence` (API 28), was auf Android 8.0–12 crasht und `lintDebug` (`NewApi`) bricht.
- **`Cargo.toml` `[profile.release]`:**
  - `strip = "debuginfo"` verwenden – **niemals** `strip = true`! Komplettes Symbol-Stripping im Cargo-Schritt entfernt die eingebetteten UniFFI-Metadaten (`uniffi-bindgen` schlägt fehl); das finale Stripping der `.so`-Dateien übernimmt das Android Gradle Plugin (`stripReleaseDebugSymbols`).
- **Manifest-Komponentennamen beibehalten:**
  - `MainActivity`, `AlarmReceiver`, `BootReceiver`, `AlarmService`, `AlarmActivity`, `ShiftWidget` behalten exakt ihre Klassennamen aus v1.x, damit bestehende Homescreen-Widgets beim Update erhalten bleiben und `LegacyMigrator` alte v1-PendingIntents exakt matchen und canceln kann.

## Persistenz, Direct Boot & v1.21-Migration (KRITISCH)

- **Speicherort (`state.json`):**
  - Der gesamte App-Zustand liegt im gerätegeschützten Speicher: `context.createDeviceProtectedStorageContext().filesDir/state.json`.
  - Geschrieben wird ausschließlich atomar in `rust-core/src/storage.rs` (`state.json.tmp` → `sync_all()` → bestehende Datei nach `state.json.bak` sichern → atomares `rename` → Verzeichnis-Sync). Ist `state.json` nach einem harten Stromausfall korrupt, fällt `storage.rs` automatisch auf `state.json.bak` zurück.
- **Direct-Boot-Sicherheit bei der v1.21-Migration (`LegacyMigrator.kt`):**
  - Alte v1.21-Daten lagen teilweise im Credential-Encrypted Storage (`app_state.xml`, `schichtplan_prefs.xml`) und teilweise im Device-Protected Storage (`alarm_store.xml`, `alarm_options.xml`, `ui_prefs.xml`).
  - **Zwingende Regel:** `LegacyMigrator.migrateIfNeeded()` darf Credential-Encrypted `SharedPreferences` **nur** anfassen, wenn `UserManager.isUserUnlocked == true` ist!
  - Startet das Handy nach einem Update direkt in den Direct-Boot-Modus (`LOCKED_BOOT_COMPLETED` vor der ersten PIN-Eingabe), liest `CoreHolder` höchstens einen temporären In-Memory-Notfallwecker aus dem Device-Protected `alarm_store.xml` (ohne `state.json` unvollständig festzuschreiben!), registriert einen dynamischen `ACTION_USER_UNLOCKED`-Listener und führt die vollständige Einmal-Migration erst nach dem Entsperren aus.
  - Bei der Migration cancelt `LegacyMigrator` sämtliche alten `v1.21`-PendingIntents (alle Request-Codes + Snooze-Hashes aus `alarm_store.xml`), sodass **0 Geisteralarme** zurückbleiben.
- **Direct Boot im Betrieb:**
  - `BootReceiver` reagiert auf `LOCKED_BOOT_COMPLETED`, `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET` und `TIMEZONE_CHANGED`.
  - `AlarmReceiver` startet **zuerst** `AlarmService` per `startForegroundService()` (Ton hat Vorrang!) und führt erst danach `core.onAlarmFired(...)`, `AlarmCoordinator.sync(...)` und `ShiftWidget.refresh(...)` aus.
  - `ShiftWidget.refresh()` kehrt bei `!userManager.isUserUnlocked` sofort zurück und fängt alle Exceptions ab (`AppWidgetManager` wirft vor dem ersten Entsperren `IllegalStateException`).
  - Eigene Klingelton-URIs (`content://...`) sind vor dem ersten Entsperren nicht lesbar → `AlarmService` prüft `isUserUnlocked` und fällt im Direct Boot sauber auf den System-Weckton zurück.

## Klingeln, Vollbild-Anzeige & API-26-Kompatibilität

- **Ton & Vibration (`AlarmService.kt`):**
  - Foreground-Service (`mediaPlayback`), hält `PARTIAL_WAKE_LOCK`, Auto-Dismiss nach 15 Minuten.
  - Notification-Kanal `schichtplan_alarm_v4` bleibt lautlos (kein Kanal-Sound/Vibration, aber **kein** `setSilent(true)` setzen, damit Heads-up auf entsperrtem Gerät erscheint); jeder Alarm erhält eine eigene `notificationId`.
  - Audio nutzt `AudioAttributes.USAGE_ALARM` mit `OnErrorListener`-Fallback-Kette (eigener Ton → Standard-Weckton → Klingelton → Benachrichtigungston) und Audio-Hardening-Handshake (`onAlarmScreenVisible()`, Fallback nach 1,5 s).
  - Kann `AlarmActivity` auf Android 15/16+ (API 35+) nicht sichtbar werden (z. B. `USE_FULL_SCREEN_INTENT` nach APK-Installation verweigert, Schlafenszeitmodus oder Handy in einer anderen App entsperrt), schaltet `AlarmService` nach 1,5 s automatisch auf den hörbaren Fallback-Kanal `schichtplan_alarm_audible_v1` mit `Notification.FLAG_INSISTENT` um, sodass `SystemUI` den Weckton ohne `AudioHardening`-Stummschaltung in Dauerschleife abspielt (und beim Öffnen von `AlarmActivity` nahtlos an den `MediaPlayer` übergibt).
- **Sperrbildschirm (`AlarmActivity.kt`):**
  - Ab API 27 (`Build.VERSION_CODES.O_MR1`): `setShowWhenLocked(true)` + `setTurnScreenOn(true)` + `KeyguardManager.requestDismissKeyguard(...)`.
  - Auf API 26 (Android 8.0): Window-Flag-Fallback (`FLAG_SHOW_WHEN_LOCKED`, `FLAG_TURN_SCREEN_ON`, `FLAG_DISMISS_KEYGUARD`) + `FLAG_KEEP_SCREEN_ON`.

## Oberfläche & Design-System (XML + Edge-to-Edge)

- **Drei Hauptbereiche (`MainActivity.kt`):**
  1. **Plan (`tab_plan.xml`):** Nächster-Wecker-Banner, Zuverlässigkeits-Warnung, Monatskalender mit KW-Spalte, Schichtfarben, Feiertags-/Ausnahme-Markierung und Wecker-Indikatorpunkt, Vorschau der nächsten 3 Wecker + „Alle Wecker ›“.
  2. **Wecker (`tab_wecker.xml`):** Zuverlässigkeits-Karte (`Reliability.kt`), Uhrzeit + EIN Schalter „automatisch wecken“ pro Schichtart (1–4) sowie für unbelegte Tage (inkl. Wochentag-Chips), Vorwecker, Schlummerzeit, ansteigende Lautstärke, nur Vibration, Klingelton-Auswahl (`OpenDocument("audio/*")` + `takePersistableUriPermission`), 10-Sekunden-Testwecker.
  3. **Schichtplan (`tab_schicht.xml`):** Startwoche (ISO-KW oder Datum), Rhythmus-Editor (`RhythmGridRenderer.kt`: 1–10 Wochen, Pinsel-Legende, Waagerecht-Wischen & 350-ms-Halten+Ziehen, „Rhythmus wiederholen“), Feiertage (Land DE/AT/CH + Region/Teilgebiet + „Schichtwecker an Feiertagen auslassen“), Urlaub & Ausnahmen, Profil sichern/laden (Format 2), `.ics`-Export, Sprache, Theme, Einrichtung starten, Open-Source-Lizenzen, Alles zurücksetzen.
- **Overlays & Sheets (`OverlayController.kt`):**
  - Tages-Sheet (`sheet_day.xml`), Zeitauswahl (`sheet_time_picker.xml` mit `−15/−5/+5/+15` & System-Uhrdialog), Alle Wecker (`overlay_all_alarms.xml` mit `AllAlarmsAdapter` / `RecyclerView`), Geführte Einrichtung (`overlay_wizard.xml`, Entwurfsmodus – erst „Einrichten“ übernimmt Änderungen), Lizenzen (`overlay_licenses.xml`).
  - Zurück-Reihenfolge (`OnBackPressedCallback`): Zeitauswahl → Einrichtung (Schritt zurück) → Tages-Sheet → Lizenzen → Alle Wecker → anderer Tab zurück zu Plan → App schließen.
- **Edge-to-Edge (`targetSdk = 36`):**
  - `WindowCompat.setDecorFitsSystemWindows(window, false)` ist aktiv. Kopfzeile, untere Navigation und alle Sheets/Overlays verarbeiten `WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()` über `ViewCompat.setOnApplyWindowInsetsListener`, damit auf Android 15/16+ nichts unter Status- oder Gestenleiste rutscht.
- **Design-Umschalter („Weckerchen“):**
  - Antippen der Versionsnummer unten unter *Schichtplan → App* schaltet zwischen `VisualDesign.CLASSIC` und `VisualDesign.ANIME` um (native VectorDrawables `R.drawable.mascot_{happy,sleepy,wink,oops,excited}`, Pastell-Akzente, keine Dauer-Animationen).

## Mehrsprachigkeit (`app/src/main/assets/lang/`)

- Eingebaute Sprachen: `de.json`, `en.json`, `tr.json`, `ru.json`, `pl.json` + Import einer eigenen Datei (`filesDir/lang/custom.json` im Device-Protected Storage).
- Geladen und aufgelöst im Rust-Core (`rust-core/src/i18n.rs`): gewählte Sprache → `en` → `de` → Schlüsselname, inkl. CLDR-Pluralregeln (`_zero`, `_one`, `_two`, `_few`, `_many`, `_other` für u. a. Russisch/Polnisch).
- Interne Datenwerte (Profil-Format 2, Ausnahme-Typen `Urlaub/Krank/Schulung`, Feiertags-IDs, Alarm-Keys) bleiben sprachunabhängig stabil; übersetzt wird nur die Anzeige.

## Zuverlässigkeits-Check (`Reliability.kt`)

- Prüft versionsabhängig:
  - Exakte Alarme (`AlarmManager.canScheduleExactAlarms()`, API 31+)
  - App-Benachrichtigungen & Wecker-Kanal `schichtplan_alarm_v4` (API 26+ / Runtime-Permission API 33+)
  - Vollbild-Anzeige auf dem Sperrbildschirm (`NotificationManager.canUseFullScreenIntent()`, API 34+)
  - Hintergrund-Einschränkung (`ActivityManager.isBackgroundRestricted()`, API 28+), App-Standby-Bucket, Energiesparmodus und Akku-Optimierung (kein `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, Play-Richtlinien-konform).
- `ReliabilityTargets` kapselt die Intent-Kandidatenlisten ohne Android-Abhängigkeit (getestet in `ReliabilityTargetsTest.kt`), letzter Fallback ist immer die App-Detailseite.

## Build-Varianten (`github` vs. `play`), Tests & CI

- **Zwei Product-Flavors (`distribution` in `app/build.gradle.kts`, identische `applicationId` & Signatur):**
  - **`github` (`isDefault = true`, für GitHub-Release-APKs):** Enthält in `app/src/github/` `INTERNET`, `REQUEST_INSTALL_PACKAGES`, `FileProvider` und `AppUpdater.kt` (prüft `api.github.com/repos/Gamecard/schichtplan-wecker/releases/latest`, Auswertung/SemVer/Domain-Whitelist/24h-Cooldown in `rust-core/src/updater.rs`, verifiziert SHA-256 gegen GitHubs `digest`-Feld und startet den System-Paketinstaller).
  - **`play` (für Google-Play-App-Bundle `.aab`):** Enthält in `app/src/play/java/de/schichtwecker/app/AppUpdater.kt` ein reines No-Op (`IS_SUPPORTED = false`) und **weder** `INTERNET` **noch** `REQUEST_INSTALL_PACKAGES` (100 % Google-Play-Richtlinien-konform & offline).

```bash
# Rust-Core Unit-Tests & Clippy (DST Frühling/Herbst, Schaltjahr, Feiertage DE/AT/CH, Migration, Backup/ICS, GitHub-Updater)
cargo test --locked
cargo clippy --all-targets --locked -- -D warnings

# JVM-Unit-Tests (inkl. echtem UniFFI-Roundtrip in RustCoreFfiTest) & Android-Lint für beide Flavors
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest lintGithubDebug lintPlayDebug lintVitalGithubRelease lintVitalPlayRelease

# Debug-APK bauen (führt generateUniFFIBindings & buildRustAndroidJniLibs automatisch aus)
./gradlew assembleGithubDebug

# Signierte GitHub-Release-APK (mit GitHub-Updater) & Play-Store App-Bundle (AAB, ohne Updater) bauen
./gradlew assembleGithubRelease bundlePlayRelease
```

- **Versionierung:** `versionCode` und `versionName` ausschließlich in `app/build.gradle.kts` pflegen (v2.0.0 startet bei `versionCode = 200`).
- **CI (`.github/workflows/build.yml`):** Führt auf jedem Push/PR `cargo test --locked`, `cargo clippy --all-targets --locked -- -D warnings`, Unit-Tests & Lint für beide Flavors sowie `assembleGithubDebug` aus; bei Tag `v*` baut und signiert der `release`-Job `assembleGithubRelease` (APK) + `bundlePlayRelease` (AAB), prüft Signaturen (`apksigner` + `jarsigner`) sowie die Freiheit des Play-Bundles von `INTERNET`/`REQUEST_INSTALL_PACKAGES` und veröffentlicht das GitHub-Release.
