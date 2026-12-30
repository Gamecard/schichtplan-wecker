# Schichtwecker

Eine extrem schlanke, zuverlässige Android-App zur Verwaltung von Schichtplänen mit Wecker-Funktion – aufgebaut auf einem **Rust-Core** mit typsicherer **Mozilla-UniFFI**-Brücke und einer nativen **Kotlin-XML-Oberfläche** (ohne WebView, ohne JavaScript-Stack, ohne Hintergrunddienste).

## Funktionen

- **Geführte Einrichtung** – Beim ersten Start in vier Schritten fertig: Startwoche, Rhythmus (mit Vorlagen wie Früh/Spät im Wochenwechsel), Weckzeiten, Land/Region – danach ist der Wecker scharf; jederzeit erneut über „Einrichtung starten“ aufrufbar
- **Schichtkalender** – Monatsansicht mit ISO-Kalenderwochen, Feiertagen, Ausnahmen und Schichtfarben (Frei, Früh, Spät, Nacht)
- **Wochenrhythmus (1–10 Wochen)** – Woche 1 per Kalenderwoche oder Datum wählbar; schnelle Eingabe über Pinsel-Legende + Antippen, waagerechtes Wischen oder Gedrückthalten & Ziehen; Schalter „Rhythmus wiederholen“ (ausgeschaltet gilt der Plan einmalig)
- **Wecker pro Schicht** – Uhrzeit je Schichtart und ein Schalter „automatisch wecken“: hält den nächsten Wecker für die kommenden 12 Monate automatisch aktuell (Rhythmus, Ausnahmen, Schichttausch, Weckzeit, Feiertage)
- **Einzelwecker** – Für genau einen Tag direkt aus dem Tages-Dialog im Kalender stellbar
- **Wecker für unbelegte Tage** – Eigene Weckzeit mit frei wählbaren Wochentagen für Tage ohne Schichteintrag
- **Ausnahmen & Urlaub** – Urlaub, Krank oder Schulung für einzelne Tage oder Zeiträume
- **Schichttausch** – Schicht an einem einzelnen Tag ändern (Tag im Kalender antippen); Wecker passen sich sofort an
- **Weck-Verhalten** – Schlummerzeit (3–20 Min), Vorwecker (5–60 Min), langsam ansteigende Lautstärke, nur Vibration, eigener Klingelton
- **Zuverlässigkeits-Check** – Versionsabhängige 1-Tap-Prüfung und Direktlinks zu den Android-Systemeinstellungen (Exakte Wecker, Benachrichtigungen, Vollbild-Anzeige auf dem Sperrbildschirm, Akku-Einstellungen)
- **Startbildschirm-Widget** – Heutige und morgige Schicht sowie nächster Wecker auf einen Blick
- **Profil sichern & laden** – Kompletter Plan und Einstellungen als JSON-Datei (Format 2, kompatibel mit v1.19+)
- **Kalender-Export** – Schichten und Ausnahmen der nächsten 12 Monate als `.ics`-Datei
- **Feiertage (DE / AT / CH)** – Automatische Berechnung für Deutschland (16 Bundesländer), Österreich (9 Bundesländer) und die Schweiz (26 Kantone inkl. 35 Teilgebieten)
- **Mehrsprachig** – Deutsch, Englisch, Türkisch, Russisch, Polnisch sowie Import eigener Sprachdateien (`custom.json`)
- **Design** – Helles/dunkles Material-3-Design (Edge-to-Edge) sowie verstecktes „Weckerchen“-Anime-Design (Antippen der Versionsnummer)
- **In-App-GitHub-Updater (`github`-APK-Variante)** – Direkte Update-Suche über GitHub Releases (manuell per Button oder abschaltbar max. 1× täglich beim Öffnen) mit SHA-256-Prüfsummenverifikation; das Play-Store-Bundle (`play`-Variante) bleibt komplett ohne Self-Updater und ohne Internet-Berechtigung
- **Nahtloses Upgrade von v1.x** – Einmalige, Direct-Boot-sichere Migration übernimmt bestehende Schichtpläne, Urlaube, Weckzeiten und Einstellungen aus v1.21 verlustfrei und räumt alte v1-PendingIntents restlos auf

## Architektur & Technologie

- **Rust Core (`rust-core/`):**
  - Gesamte Geschäftslogik in Rust (`chrono`, `chrono-tz`, `serde`, `serde_json`): Schichtrhythmus, Ausnahmen, Feiertage (DE/AT/CH), Lokalisierung/Pluralregeln, Profil-Import/-Export, `.ics`-Generator und zustandslose UI-ViewModels.
  - **Zeitzonen- & Zeitumstellungs-sicher (DST):** Schichten und Weckzeiten werden strikt als lokale Wanduhrzeit (`NaiveDate` / `NaiveTime`) gespeichert und erst für Androids `AlarmManager` über `chrono-tz` in UTC-Millisekunden aufgelöst (`LocalResult::Ambiguous` wählt das frühere Auftreten, `LocalResult::None` rückt auf den ersten gültigen Zeitpunkt nach dem Sprung vor).
  - **Atomare Direct-Boot-Persistenz:** Zustand liegt als kompaktes `state.json` im gerätegeschützten Speicher (`DeviceProtectedStorageContext`), geschrieben über ` state.json.tmp` → `fsync` → `.bak` → atomares `rename`. Dadurch funktioniert der Wecker nach einem nächtlichen Neustart auch **vor** der ersten PIN-Eingabe (`LOCKED_BOOT_COMPLETED`).
- **FFI-Brücke (`Mozilla UniFFI 0.33`):**
  - Typsichere Kotlin-Bindings direkt aus dem Rust-Crate (`#[uniffi::export]`), kein handgeschriebenes JNI, mit `java_8_compatible = true` für volle Abwärtskompatibilität ab Android 8.0.
- **Thin Native Kotlin Shell (`app/`):**
  - Klassische Android XML-Views (`ViewBinding` + `RecyclerView`), kein WebView, kein JavaScript, kein Jetpack Compose.
  - **1-Alarm-Prinzip (`AlarmCoordinator`):** Keine Hintergrundprozesse (~0 % Akku und 0 MB RAM im Standby). Im `AlarmManager` ist zu jedem Zeitpunkt **exakt ein** `setAlarmClock()` registriert; nach Auslösen, Schlummern, Neustart, Update (`MY_PACKAGE_REPLACED`) oder Zeit-/Zeitzonenwechsel wird sofort der nächste fällige Wecker berechnet und gesetzt.
  - `AlarmService` (Foreground-Service `mediaPlayback`) für Weckton/Vibration und `AlarmActivity` über dem Sperrbildschirm (inkl. Window-Flag-Fallback für Android 8.0).

## Mindestanforderung

- **Android 8.0 (API 26)+** (`targetSdk = 36`, `compileSdk = 36.1`)
- Unterstützte 64-Bit-ABIs: `arm64-v8a` und `x86_64` (16-KB-ELF-Page-Alignment für Android 15/16+)

## Projektstruktur

```text
schichtplan-wecker/
├── Cargo.toml                          # Rust-Workspace
├── rust-core/                          # Gesamte Geschäftslogik (Rust + UniFFI)
│   ├── Cargo.toml
│   ├── uniffi.toml                     # Android- & API-26-kompatible Kotlin-Codegen
│   └── src/
│       ├── lib.rs                      # UniFFI-Exports (SchichtplanCore)
│       ├── model.rs                    # Datenmodell (AppState, Schichten, Regeln)
│       ├── time_tz.rs                  # DST-sichere Wanduhr-zu-UTC-Auflösung
│       ├── holidays.rs                 # Feiertagsberechnung DE / AT / CH
│       ├── schedule.rs                 # Schicht- & Nächster-Wecker-Engine
│       ├── ui_views.rs                 # Zustandslose ViewModels für Kalender & Tabs
│       ├── i18n.rs                     # Mehrsprachigkeit & CLDR-Pluralregeln
│       ├── backup_ics.rs               # Profil-Backup (Format 2) & .ics-Export
│       ├── storage.rs                  # Atomare JSON-Persistenz + Backup-Fallback
│       ├── migration.rs                # Verlustfreie v1.x → v2.0 Datenmigration
│       └── bin/uniffi-bindgen.rs       # Lokaler Kotlin-Bindings-Generator
├── app/
│   ├── build.gradle.kts                # Android-Build inkl. Cargo-NDK & UniFFI-Tasks
│   ├── proguard-rules.pro              # R8-Regeln für JNA & UniFFI
│   └── src/
│       ├── main/
│       │   ├── assets/lang/            # Sprachdateien (de, en, tr, ru, pl)
│       │   ├── java/de/schichtwecker/app/
│       │   │   ├── CoreHolder.kt       # Singleton-Zugriff auf Rust-Core & Migration
│       │   │   ├── LegacyMigrator.kt   # Direct-Boot-sichere v1.21-Migration & Cleanup
│       │   │   ├── AlarmCoordinator.kt # 1-Alarm-Synchronisation (setAlarmClock)
│       │   │   ├── AlarmReceiver.kt    # Wecker-Auslöser → startet AlarmService
│       │   │   ├── AlarmService.kt     # Foreground-Service: Ton, Vibration, Snooze
│       │   │   ├── AlarmActivity.kt    # Vollbild-Wecker über Sperrbildschirm
│       │   │   ├── BootReceiver.kt     # Re-Sync bei Boot, Direct Boot, Update, TZ
│       │   │   ├── Reliability.kt      # Zuverlässigkeits-Prüfung & System-Intents
│       │   │   ├── ShiftWidget.kt      # Homescreen-Widget + Mitternachts-Refresh
│       │   │   ├── MainActivity.kt     # Schlanke XML-Hauptoberfläche (3 Tabs)
│       │   │   ├── OverlayController.kt# Tages-Sheet, Zeitwahl, Wizard, Alle Wecker
│       │   │   ├── RhythmGridRenderer.kt # Wochenraster inkl. Wisch-/Zieh-Gesten
│       │   │   ├── AllAlarmsAdapter.kt # RecyclerView-Adapter für Wecker-Vorschau
│       │   │   └── UiStyles.kt         # Programmatische M3-Shapes & Edge-to-Edge
│       │   ├── res/                    # Native XML-Layouts, M3-Farben, VectorDrawables
│       │   └── AndroidManifest.xml
│       └── test/java/de/schichtwecker/app/
│           ├── ReliabilityTargetsTest.kt
│           └── RustCoreFfiTest.kt      # JVM-Integrationstest über echte UniFFI-Brücke
├── .github/workflows/build.yml         # CI: Rust-Tests, Unit-Tests, Lint, APK/AAB-Release
└── gradle/libs.versions.toml
```

## Tests und Build

Voraussetzungen lokal:
- JDK 21
- Rust-Toolchain (`rustup`) mit den Android-Targets `aarch64-linux-android` und `x86_64-linux-android`
- Android SDK (`compileSdk 36.1`) + Android NDK (`28.x` oder neuer)

Wichtige Befehle:

```bash
# 1. Rust-Core Unit-Tests & Clippy (inkl. Sommer-/Winterzeit, Schaltjahr, Feiertage, Migration, GitHub-Updater)
cargo test --locked
cargo clippy --all-targets --locked -- -D warnings

# 2. Kotlin/UniFFI-JVM-Tests & Android-Lint (github + play, Debug + Release-Vital)
./gradlew testGithubDebugUnitTest testPlayDebugUnitTest lintGithubDebug lintPlayDebug lintVitalGithubRelease lintVitalPlayRelease

# 3. Debug-APK bauen (kompiliert Rust-Core für arm64-v8a & x86_64 automatisch mit)
./gradlew assembleGithubDebug

# 4. Signierte GitHub-Release-APK (mit Updater) & Play-Store App-Bundle (AAB, ohne Updater) bauen
./gradlew assembleGithubRelease bundlePlayRelease
```

GitHub Actions (`.github/workflows/build.yml`) führt bei jedem Push und Pull Request `cargo test --locked`, `cargo clippy`, Unit-Tests, Lint für beide Varianten und `assembleGithubDebug` mit Cargo- und Gradle-Caching aus. Bei einem Versions-Tag `v<versionName>` (z. B. `v2.2.0`) baut und verifiziert der `release`-Job zusätzlich die signierte GitHub-Release-APK sowie das `.aab`-Bundle für Google Play und veröffentlicht `Schichtwecker-<versionName>.apk` als GitHub-Release.

## Release-Signierung

Die Release-Signierung liest ihre Werte aus `keystore.properties` im Repo-Root (nicht eingecheckt):

```properties
storeFile=release.jks
storePassword=...
keyAlias=release
keyPassword=...
```

Ohne `keystore.properties` wird Release unsigniert gebaut. Für GitHub Actions werden dieselben vier Werte als Repository-Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) hinterlegt.

## Lizenz

Dieser Code steht unter der **PolyForm Noncommercial License 1.0.0** (vollständiger Text: [LICENSE.md](LICENSE.md), Original: https://polyformproject.org/licenses/noncommercial/1.0.0).

Kurz gesagt (verbindlich ist nur der Lizenztext):

- **Erlaubt** – für nicht-kommerzielle Zwecke: den Code ansehen, privat nutzen, verändern und weitergeben, z. B. für Hobby, Lernen oder Forschung (einschließlich gemeinnütziger Organisationen, Bildungseinrichtungen, öffentlicher Forschung und Behörden).
- **Nicht erlaubt** – jede kommerzielle Nutzung: den Code oder eine darauf aufbauende App verkaufen, mit Werbung oder In-App-Käufen Geld verdienen oder ihn in einem Unternehmen zu Geschäftszwecken einsetzen.
- Bei jeder Weitergabe müssen die Lizenzbedingungen und die Zeile `Required Notice: …` aus `LICENSE.md` mitgegeben werden.
- Die Lizenz gibt **keine Rechte am Namen „Schichtwecker“ oder am Logo**.

Enthaltene Open-Source-Bibliotheken behalten ihre jeweiligen Lizenzen (Rust-Crates `chrono`, `chrono-tz`, `serde`, `serde_json`, `thiserror`, `uniffi` unter MIT/Apache-2.0, `jna` unter Apache-2.0 / LGPL-2.1+ Dual-Lizenz sowie AndroidX-/Material-/Kotlin-Bibliotheken unter Apache-2.0; einsehbar in der App unter *Schichtplan → App → Open-Source-Lizenzen*).
