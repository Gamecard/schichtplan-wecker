# Projekt: Schichtwecker (Android WebView App)

## WebView Overlay/Sheet Pattern (WICHTIG - NICHT ANDERS MACHEN)

**Problem:** `position:absolute; bottom:0; overflow-y:auto` funktioniert in Android WebView NICHT zuverlässig. Inhalte werden abgeschnitten statt scrollbar.

**Lösung (getestet und funktioniert):**
- Overlay: `position:fixed; inset:0; overflow-y:auto; -webkit-overflow-scrolling:touch`
- Animieren per `transform:translateY(100%)` ↔ `translateY(0)` (CSS-Transition)
- Öffnen/Schließen per CSS-Klasse `.open` (nicht `style.display`)
- Der Overlay selbst ist der Scroll-Container, das Sheet ist normales Block-Element
- `body.overflow='hidden'` wenn Sheet/Overlay offen, sonst Background-Scroll

**NICHT VERWENDEN:**
- ❌ `position:absolute; bottom:0; overflow-y:auto` auf Sheet
- ❌ `display:flex; justify-content:flex-end` auf Overlay
- ❌ `max-height:` + `overflow-y:auto` auf `position:fixed; bottom:0` Element
- ❌ `style.display='block'/'none'` zum Umschalten (stattdessen `.open`-Klasse)

## Projektstruktur

- **Kotlin**: `MainActivity.kt` (WebView + JS-Bridge), `AlarmScheduler.kt` (+ `AlarmStore`), `AlarmReceiver.kt`, `AlarmService.kt`, `AlarmActivity.kt`, `AlarmOptions.kt`, `BootReceiver.kt`, `ShiftWidget.kt`, `Reliability.kt` (Zuverlässigkeits-Check + feste Ziel-Liste der Systemseiten)
- **Web** (`app/src/main/assets/`): `index.html` (Struktur), `app.css` (Gestaltung), `app.js` (Logik, eine IIFE – Funktionen sind NICHT global, Tests bedienen die Oberfläche)
- **minSdk 36** (Android 16). Regel: nur Android-Versionen unterstützen, die noch ≥ 2 Jahre Sicherheitspatches bekommen (nachschlagen: endoflife.date/android, Android Security Bulletin). Stand 10/2026: gepatcht 14–17, ≥ 2 Jahre nur 16 und 17. Keine `Build.VERSION`-Abfragen für Versionen unter minSdk (Lint `ObsoleteSdkInt`)
- **Paket**: `de.schichtwecker.app`
- **App-Name**: Schichtwecker
- **Theme**: `Theme.Schichtwecker` (res/values, res/values-night), Compose: `SchichtweckerTheme` in `ui/theme/`

## Mehrsprachigkeit (seit 1.12)

- **Eine Datei pro Sprache:** `app/src/main/assets/lang/<code>.json` (de, en, tr, ru, pl). Flaches JSON, `_meta` = `{code, name (in der eigenen Sprache), englishName, version}`. Web-Oberfläche UND Kotlin lesen dieselben Dateien.
- **Neue Sprache:** `en.json` kopieren, `_meta` anpassen, Werte übersetzen – fertig (wird automatisch in der Sprachauswahl gelistet). Danach `cd tests && npm test`.
- **Schlüssel:** Punkt-Namensräume; `native.*` = Texte des Kotlin-Teils (Benachrichtigung, Wecker-Bildschirm, Widget, Toasts). Gemeinsam genutzt: `shift.1–4`, `weekday.short.0–6`, `month.long.0–11`.
- **Platzhalter** `{name}` müssen je Schlüssel in allen Sprachen gleich sein – Ausnahme Datumsvorlagen (`format.*`, `native.format.date`, `native.widget.date`).
- **Mehrzahl:** Suffixe `_zero/_one/_two/_few/_many/_other` nach CLDR (Web: `Intl.PluralRules`, Kotlin: `android.icu.text.PluralRules`). Russisch/Polnisch brauchen `_one/_few/_many/_other`.
- **Auflösung:** gewählte Sprache → en → de → Schlüssel. Einstellung „auto“ = Systemsprache, sonst en. „custom“ = vom Nutzer importierte Datei (gerätegeschützter Speicher, `filesDir/lang/custom.json`).
- **Sicherheit:** Sprachtexte werden escapt, nur `<b>` erlaubt (eigene Übersetzungen kommen von außen).
- **Interne Datenwerte bleiben deutsch** (`shiftName`, Ausnahme-Typen `Urlaub/Krank/Schulung`, AlarmKeys, Profilformat) – übersetzt wird nur die Anzeige. Feiertage intern als Kennung (`neujahr` …), Anzeige über `holiday.<id>`.
- **Feiertage DE/AT/CH (seit 31.10.2026):** `S.country` (`DE`|`AT`|`CH`, fehlt = `DE`) + Region in `S.bundesland` (Feldname aus Kompatibilität; AT: `B K NOE OOE S ST T V W`, CH: Kantonskürzel, Teilgebiete `AG-BD`, `AG-BG`, `AG-LM`, `AG-RF`, `AG-ZZ`, `AI-OB`, `FR-REF`, `NE-LL`, `SO-BU`). Regionen/Namen in `REGIONS`, Regeln + Quellen/Stand als Kommentar über `holidays(year, region, land)`. Region muss zum Land passen (`regionOk`), sonst Standard (`DEFAULT_REGION`: NW/W/ZH). Profil enthält `country`. Kennungen der Kantone stehen als Leerzeichen-Liste im CH-Block – `sprache.test.js` liest sie daraus. Tests: `tests/feiertage.test.js`
- **Kotlin:** `I18n.kt` (`I18n.t`, `I18n.plural`, `I18n.formatDate`); Spracheinstellung in `ui_prefs`/`language` im gerätegeschützten Speicher (Direct Boot).
- **JS-Brücke:** `listLanguages`, `getLanguageFile`, `getLanguageSetting`, `setLanguageSetting`, `getSystemLanguage`, `importLanguageFile` → Rückruf `window.onLanguageImported(ok, name)`.
- **Tests:** `tests/lang-bridge.js` (Mock der Sprach-Brücke), `tests/sprache.test.js`.

## Design-Umschalter (seit 1.12)

- Antippen der Versionsnummer `#appVersion` wechselt klassisch ↔ Anime (`S.design = 'classic'|'anime'`, Attribut `data-design="anime"` auf `<html>`).
- Anime-Design steht komplett in `app/src/main/assets/anime.css`, ALLE Regeln unter `html[data-design="anime"]` (Ausnahme: `@font-face`/`@keyframes`, die nur dort benutzt werden). Keine Dauer-Animationen (Akku), nur ein einmaliger Hüpfer des Maskottchens (Antippen/Einschalten), bei `prefers-reduced-motion` keiner.
- Kawaii-Teil (seit 1.12): eigenes, frei erfundenes Maskottchen „Weckerchen“ (Wecker mit Gesicht) als `assets/anime/mascot-{happy,sleepy,excited,wink,oops}.svg`, Schicht-Symbole mit Gesicht `assets/anime/shift-{free,early,late,night}.svg`. Runde Schrift „M PLUS Rounded 1c“ (OFL, `assets/anime/fonts/` inkl. `OFL.txt`) als WOFF2-Teilmenge (Latein inkl. tr/pl, Kyrillisch, Satzzeichen; ohne U+2026, das Zeichen ist dort japanisch mittig) – neue Zeichen in Sprachdateien/`app.js`/`index.html` ggf. nachsubsetten. Zeichen als Literal schreiben (nicht `\u2713`), sonst findet die Zeichenliste sie nicht. Subset je Schnitt: `pyftsubset MPLUSRounded1c-<Schnitt>.ttf --unicodes-file=unicodes.txt --flavor=woff2 --name-IDs='*' --no-hinting --layout-features=kern,liga` (unicodes = Zeichenliste ohne U+2026)
- Auftritte: Kopf (`#hdrMascot`), „Nächster Wecker“ als Sprechblase (`renderNextAnime`: schläfrig ohne Wecker/vor Nachtschicht, aufgeregt < 12 h), Tipp im Bereich Wecker, leere „Alle Wecker“-Liste, Toast (nur CSS `::before`, Text bleibt reiner Text), Einrichtung (`#wizMascot`/`#wizMascotTxt`). Texte unter `anime.*` in allen Sprachdateien
- Feste Anime-Elemente in index.html tragen `.an-only` (app.css: `display:none`, anime.css blendet ein); dynamische nur bei `isAnime()` erzeugen. Farbpunkte `.ld` tragen `data-shift="1–4"` (Anime: Symbol statt Punkt). Das klassische Design bleibt dadurch pixelgleich
- Nativ: `Android.setDesign('classic'|'anime')` (beim Start und Umschalten) → `I18n.design()` in den gerätegeschützten `ui_prefs`; `AlarmActivity` zeigt dann `AnimeAlarmScreen` mit `R.drawable.mascot_excited` (VectorDrawable, aus `mascot-excited.svg` erzeugt)

## Build & Lint

- Build: `./gradlew assembleDebug`
- APK: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `isMinifyEnabled = true`, `isShrinkResources = true`
- Release-Signierung lokal: Werte aus `keystore.properties` im Repo-Root (NICHT committen, in .gitignore); ohne die Datei baut Release unsigniert
- Release-Signierung in GitHub Actions (`.github/workflows/build.yml`, Job `release` bei Tag `v*`): nutzt die im Repo hinterlegten Actions-Secrets `KEYSTORE_BASE64` (Base64 von `release.jks`), `KEYSTORE_PASSWORD`, `KEY_ALIAS` und `KEY_PASSWORD`, prüft die fertige APK mit `apksigner verify` und veröffentlicht `Schichtwecker-<versionName>.apk` (legt das Release neu an, hängt die APK an ein bestehendes Release ohne APK an, oder lässt eine bereits hochgeladene gleichnamige APK unverändert)

## Bekannte Patterns

- AlarmKeys: `shift-YYYY-MM-DD-tN` (Schicht), `custom-YYYY-MM-DD` (Einzelwecker), `free-day-YYYY-MM-DD` (Freier Tag), `<key>#snooze` (Schlummern), `test-alarm`
- Schichttypen: 0=kein Eintrag, 1=Frei, 2=Früh, 3=Spät, 4=Nacht
- SNAMES[0]='' (leer, kein Eintrag), SNAMES[1]='Frei'
- Custom Klingelton: `ActivityResultContracts.OpenDocument("audio/*")` + `takePersistableUriPermission`

## Design-System: Material Design 3 (M3)

Die App nutzt Material Design 3 mit tonalen Paletten, abgeleitet vom Seed `#4758A8`.

### M3 Color Tokens
- Alle Farben als `--md-*` CSS-Variablen definiert (Light + Dark + System)
- `--bg` → `--md-background`, `--fg` → `--md-on-background`
- `--primary` → `--md-primary`, `--card` → `--md-surface-container-low`
- `--border` → `--md-outline-variant`, `--chip` → `--md-surface-container`

### M3 Typography Tokens
- `--t-display-lg/md/sm`, `--t-headline-lg/md/sm`, `--t-title-lg/md/sm`
- `--t-body-lg/md/sm`, `--t-label-lg/md/sm`
- Font: Roboto, Weight 500 für Titel, 400 für Body

### M3 Shape Tokens
- `--shape-xs:4px`, `--shape-sm:8px`, `--shape-md:12px`, `--shape-lg:16px`, `--shape-xl:28px`, `--shape-full:9999px`

### M3 Elevation
- 5-stufig: `--elev-0` bis `--elev-5` (tonal shadows, dunkel = stärkere Werte)

### M3 Motion Tokens
- `--motion-duration-short:200ms`, `--motion-duration-medium:350ms`, `--motion-duration-long:500ms`
- `--motion-easing-standard`, `--motion-easing-emphasized`, `--motion-easing-decelerated`

### Dark Mode (System)
- Die WebView beantwortet `prefers-color-scheme` nach dem App-Theme (`isLightTheme`), NICHT direkt nach der Systemeinstellung. Deshalb gibt es `res/values-night/themes.xml` mit dunklem Parent – ohne das bleibt „System“ immer hell

### CSS-Kompatibilität (WICHTIG)
- ❌ KEIN `color-mix()` verwenden — wird in älteren Android WebViews nicht unterstützt
- Stattdessen: feste rgba-Werte oder bestehende M3-Tokens nutzen
- ✅ `backdrop-filter:blur()` mit `-webkit-backdrop-filter` Fallback
- ✅ `color-mix()` wurde durch harte Fallback-Werte ersetzt

## Alarm-Architektur

### Ablauf
- JS ruft `Android.setAlarmForDate[Silent]` → `AlarmScheduler.schedule()` → `setAlarmClock()` + Eintrag im `AlarmStore` (SharedPreferences `alarm_store`, JSON je Schlüssel: Wanduhrzeit, Nachricht, requestCode)
- Auslösen: `AlarmReceiver` entfernt den Eintrag aus dem Store und startet `AlarmService` per `startForegroundService()` (setAlarmClock-Wecker dürfen das aus dem Hintergrund). Scheitert das → Fallback: Vollbild-Benachrichtigung + `AlarmActivity`, die den Service dann aus dem Vordergrund startet
- `AlarmService` (FGS-Typ `mediaPlayback`) spielt Ton (looping MediaPlayer, `USAGE_ALARM`) + Vibration, hält WakeLock, Auto-Dismiss nach 15 Min, Benachrichtigung mit Aktionen „Aus“ / „Schlummern“
- `AlarmActivity` ist NUR Oberfläche: beobachtet `AlarmService.ringing` (StateFlow) und schickt `ACTION_DISMISS`/`ACTION_SNOOZE` an den Service. Ein/Aus-Taste oder Home stoppen den Ton NICHT mehr
- `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`) → `AlarmScheduler.rescheduleAll()`; Wanduhr-Wecker werden in der aktuellen Zeitzone neu berechnet, verpasste verworfen

### Berechtigungen
- `setAlarmClock()` braucht ab Android 12 eine Exact-Alarm-Berechtigung → `USE_EXACT_ALARM` (automatisch erteilt für Wecker-Apps) + `SCHEDULE_EXACT_ALARM` als Rückfall. NICHT wieder entfernen – ohne sie wirft `setAlarmClock()` eine `SecurityException` und KEIN Wecker wird gesetzt
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `RECEIVE_BOOT_COMPLETED`, `USE_FULL_SCREEN_INTENT` (fehlt sie, erklärt ein Dialog beim Start, warum)

### Ton-Wiedergabe
- Notification-Kanal `schichtplan_alarm_v4` hat KEIN Sound/Vibration — sonst doppelter Ton. NICHT `setSilent(true)` an der Notification setzen (unterdrückt laut Gerätetest ggf. das Heads-up bei entsperrtem Handy; der Kanal ist ohnehin stumm).
- BAL-Sperre: Aus dem Hintergrund blockiert Android den direkten Start der `AlarmActivity` (Gerätetest Android 16). Bei gesperrtem Bildschirm übernimmt der Full-Screen-Intent (Vollbild), bei entsperrtem Handy erscheint ein Heads-up – der TON läuft in beiden Fällen, weil er im Service spielt. Es gibt nur noch EINEN Kanal (der alte `schichtplan_alarm_custom` wird gelöscht)

### Notification-Management
- Weckton: `startSound()` probiert eigener Ton → Standard-Weckton → Klingelton → Benachrichtigungston. Der `OnErrorListener` ist Pflicht: Eine lesbare, aber nicht abspielbare Datei scheitert erst in `prepareAsync()`, ohne ihn blieb der Wecker stumm
- `MainActivity` hat `configChanges` für Drehen/Größe (sonst lädt die WebView neu, Eingaben weg); `uiMode` bewusst NICHT
- ❌ NIEMALS `nm.cancelAll()` — löscht alle App-Notifications
- Die Alarm-Notification gehört zum Foreground-Service und verschwindet mit `stopForeground(STOP_FOREGROUND_REMOVE)`

### requestCodes & Schlummern
- requestCode = `key.hashCode() and 0x7fffffff` (wie in Altversionen → bestehende PendingIntents werden ersetzt statt verdoppelt); bei Kollision zählt `AlarmStore.requestCodeFor()` weiter. Der Code wird im Store gemerkt
- Schlummern = eigener Wecker unter `<key>#snooze` (Mehrfach-Schlummern überschreibt denselben Schlüssel). `cancel(key)` löscht immer auch `<key>#snooze` und den Alt-Code `900000 + hashCode`
- Alle Planungsfehler (auch `IllegalStateException` beim 500-Wecker-Limit) → `false`, kein Absturz

### activeAlarms (Datenstruktur, JS)
- Format: **Array** von `{ds, alarmKey, time, shiftName, auto}`; `auto:true` = vom Abgleich gesetzt (Schalter „automatisch wecken“), `false` = von Hand (Tages-Sheet)
- älteres Objekt-Format wird in `load()` migriert
- Start: `purgeExpiredAlarms()` → `syncWithNative()` (übernimmt einmalig Alt-Wecker in den Store, `Android.isStoreMigrated()`; danach fliegt aus der Liste, was nativ nicht mehr geplant ist) → `resyncAlarms({quiet:true})`

### Automatischer Abgleich (`resyncAlarms`)
- Soll-Liste = `expectedAlarmsFor(ds)` für 370 Tage (Schicht passt, Wecker-Art aktiviert, Ausnahmen, Feiertage, Wochentage, Zukunft)
- Auto-Wecker, die nicht mehr passen → gelöscht; geänderte Weckzeit → neu gesetzt. Manuelle Wecker (`auto:false`) werden NIE angefasst; heute schon fällige auch nicht (evtl. läuft Schlummern)
- Fehlende Wecker werden nur ergänzt, wenn `S.autoSchedule[art]` an ist (Arten 1–4 und `free`)
- `S.suppressed`: vom Nutzer gelöschte Schicht-/Frei-Wecker samt Vorwecker-Schlüssel, werden nicht wieder angelegt – auch wenn der gelöschte Wecker von Hand gestellt war oder es noch keinen Vorwecker gab
- Beim Start IMMER `armWindow()` (Bridge `syncAlarmWindow`), auch ohne Planänderung: Nach der Übertragung auf ein neues Handy liegen die Wecker im gesicherten `AlarmStore`, sind bei Android aber nicht gestellt (Emulator: 263 angezeigt, 0 scharf)
- `onAppResumed` → `refreshAfterPause()`: Die App bleibt tagelang im Speicher; bei Rückkehr nach Tageswechsel/Klingeln werden Liste, „heute“ und der 12-Monats-Vorrat aktualisiert
- Auslöser: jede Planänderung ruft `scheduleResync()` (800 ms gebündelt)
- `S.skipHolidaysShift` (Standard `false`): Schicht-Wecker an Feiertagen auslassen. Freie-Tage-Wecker lassen Feiertage immer aus

### Wecker-Bereich: EIN Schalter je Wecker-Art (WICHTIG)
- Pro Schicht (1–4) und für unbelegte Tage gibt es nur Uhrzeit + Schalter „automatisch wecken“ (`#ae1`–`#ae4`, `#freeAlarmEnabled`). KEIN „Alle stellen“ und kein Bestätigungsdialog mehr
- Die Merker `S.alarmEnabled[t]`/`S.autoSchedule[t]` bzw. `S.freeAlarm.enabled`/`S.autoSchedule.free` sind IMMER gleich. Ändern nur über die Setter `setShiftAuto(t,on)` / `setFreeAuto(on)` (setzen beide, heben `suppressed` der Art beim Einschalten auf, `resyncAlarms`, Rückgabe = Anzahl kommender Auto-Hauptwecker) und `setShiftTime(t,'HH:MM')` / `setFreeTime('HH:MM')` (gebündelter Abgleich). Die Einrichtung nutzt dieselben Setter – Namen/Parameter/Rückgaben nicht ändern
- Aus = automatische Wecker der Art werden entfernt, von Hand gestellte bleiben. An ohne passende Tage → ehrlicher Hinweis („Im Rhythmus gibt es keine Früh-Tage – erst unter Schichtplan eintragen“), der Schalter bleibt an; die Wecker kommen beim nächsten Abgleich von selbst. Unter jeder Zeile steht der Stand (`renderWeckerStatus`, „An – n Wecker gestellt“ / „Aus – …“)
- Migration (`normalizeAutoFlags` am Ende von `applyState`, also beim Laden UND beim Profil-Import): an = `alarmEnabled && autoSchedule`, beide Merker danach gleich. Ausnahme: `alarmEnabled` an, `autoSchedule` aus, aber kommende automatische Wecker der Art vorhanden (Versionen vor `autoSchedule`) → bleibt an, damit gestellte Wecker nicht verschwinden. Manuelle Wecker werden nie angefasst
- Bedienelemente nach Setter-Aufrufen per `syncWeckerUi()` angleichen (kein Neuaufbau → Fokus bleibt); `renderAlarmSettings`/`renderFreeAlarmSettings` nur beim Start und in `refreshAllUi`

### Zeitauswahl (`buildTimePicker`)
- EINE Komponente für alle Weckzeiten: Schicht-Zeilen, unbelegte Tage, Einzelwecker im Tages-Sheet, Einrichtung. `buildTimePicker(hhmm, onChange, {label, id})` → Uhrzeit-Chip (`.tchip`) mit `getTime()`/`setTime()`
- Chip antippen öffnet das Zeit-Fenster `#timeSheet` (`openTimeSheet(titel, hhmm, onApply)`): große Uhrzeit (antippen → Android-Uhr über `#tsNative`, `showPicker()`), −15/−5/+5/+15 mit Übertrag über Mitternacht, Abbrechen/Übernehmen. Erst „Übernehmen“ ruft onChange – Vertippen ändert keine Wecker. Zurück-Geste = Abbrechen. Fenster wird per Abstandshalter an den unteren Rand gesetzt (Overlay-Muster, kein flex-end)
- Chip-IDs: `tp<t>` (Schichten), `fatp` (unbelegte Tage), `sqt` (Tages-Sheet). Das versteckte `input.tnative` im Chip übernimmt Werte direkt (Einrichtung nutzt es als `wizTime<t>`). Schicht-Zeilen sind kompakt: Name + Stand | Chip | Schalter. Auswahl-Chips (Wochentage, Art im Sheet) = `.chiprow` mit `.sftbtn`/`.sftbtn-active` + `aria-pressed`, keine Inline-Styles

### Persistenz (WICHTIG)
- `save()` schreibt den Zustand ZUERST synchron nativ (`Android.saveState`, SharedPreferences `app_state`, `commit()`), danach in `localStorage`. `load()` bevorzugt `Android.loadState()`
- Grund (Gerätetest): Der localStorage der WebView schreibt verzögert. Wird die App direkt nach einer Änderung beendet (z. B. aus den „Letzten Apps" gewischt), ging die Änderung verloren – gelöschte Wecker kamen zurück
- `syncWithNative()` übernimmt beim Start Wecker, die nativ geplant, aber in `activeAlarms` unbekannt sind (`Android.getScheduledAlarms()`), damit es keine unsichtbaren, nicht löschbaren Wecker gibt

### Direct Boot (WICHTIG)
- Android-Handys starten nachts für Updates neu. Mit PIN kommt `BOOT_COMPLETED` erst nach dem ersten Entsperren – ohne Direct Boot würde bis dahin KEIN Wecker klingeln (im Gerätetest nachgewiesen)
- Deshalb: `AlarmStore` liegt im gerätegeschützten Speicher (`createDeviceProtectedStorageContext()`, einmalige Migration aus dem alten Speicher), `BootReceiver` hört auf `LOCKED_BOOT_COMPLETED`, `AlarmReceiver`/`AlarmService`/`AlarmActivity`/`BootReceiver` sind `directBootAware`
- Vor dem ersten Entsperren ist der eigene Klingelton nicht lesbar → Standard-Weckton (`getAlarmSoundUri` prüft `isUserUnlocked`)
- Vor dem ersten Entsperren sind auch Widgets nicht verfügbar: `AppWidgetManager.getAppWidgetIds` wirft dann `IllegalStateException` („User 0 must be unlocked for widgets to be available“). `ShiftWidget.refresh()` kehrt deshalb bei gesperrtem Nutzer sofort zurück und fängt alle Fehler ab – es darf NIE werfen, weil es aus `AlarmReceiver`, `BootReceiver` und `AlarmService` gerufen wird
- Reihenfolge im `AlarmReceiver` (WICHTIG): ZUERST `startForegroundService` (klingeln), DANACH Buchführung (`AlarmScheduler.onFired`, Widget). Nichts vor dem Start des Dienstes einfügen, das werfen kann
- Emulator-Test (29.11.2026, Android 16, PIN gesetzt): Wecker stellen → `adb reboot` → NICHT entsperren → Wecker klingelt (Dienst im Vordergrund, Ton, Wecker-Bildschirm), „Stop“ und „Schlummern“ ohne Absturz, nach dem Entsperren `BOOT_COMPLETED` ohne Absturz. Vor der Korrektur: Absturz in `BootReceiver` UND `AlarmReceiver`, Wecker blieb stumm. Im Log nach `FATAL EXCEPTION` suchen – dieser Test gehört zu jedem Release

### Profil (Sicherung)
- Einstellungen → „Profil sichern“/„Profil laden“: JSON-Datei über den System-Dateidialog (`CreateDocument`/`OpenDocument` in `MainActivity`, Rückruf `onProfileImported(text)`)
- Inhalt: `{app:"schichtwecker", format:2, exportedAt, theme, data:{Plan, Einstellungen, autoSchedule, suppressed, manualAlarms}}` – automatische Wecker werden NICHT gespeichert, sondern beim Laden per `resyncAlarms()` neu berechnet
- Import läuft durch `applyState()` (dieselben Prüfungen wie beim Laden, plus Bereinigung von Muster, Bundesland, Ausnahmen). Eigener Klingelton ist nicht übertragbar (Dateizugriff gilt nur auf dem Gerät)
- `format` erhöhen, wenn sich die Struktur inkompatibel ändert; neuere Formate werden abgelehnt. Aktuell `PROFILE_FORMAT` = 2 (seit 1.19, wegen Rhythmus bis 10 Wochen und „Rhythmus wiederholen“ aus 1.18) – geschrieben wird immer Format 2, Versionen bis 1.17 lehnen die Datei ab, statt den Plan als 6 Wochen in Endlosschleife zu lesen

### Aufbau der Oberfläche (seit 1.9)
- Drei Bereiche mit unterer Navigation (`#bottomNav`, `showTab('plan'|'wecker'|'schicht')`): **Plan** (`#tabPlan`: Kalender, nächste Wecker, Tages-Sheet), **Wecker** (`#tabWecker`: Schalter pro Schicht, freie Tage, Weck-Verhalten, Klingelton, Test-Alarm), **Schichtplan** (`#tabSchicht`: 1 Startwoche, 2 Rhythmus, 3 Feiertage, 4 Urlaub & Ausnahmen, Sichern & Exportieren, App)
- KEIN Einstellungs-Overlay mehr. Neue Funktionen gehören in den passenden Bereich, nicht in eine neue lose Karte
- Zurück-Geste: Dialog → Einrichtung (Schritt zurück) → Tages-Sheet → „Alle Wecker“ → anderer Bereich → Plan → App verlassen
- Urlaub/Krank/Schulung für einen Tag direkt im Tages-Sheet; dort auch „Ausnahme entfernen“
- Schnittstelle für Oberfläche/Einrichtung: `setShiftAuto`, `setShiftTime`, `setFreeAuto`, `setFreeTime`, `setPatternDay`, `setWeeksCount`, `applyStartDate`, `setPatternRepeat`

### Startseite: Wecker-Übersicht
- Unter dem Kalender nur die nächsten 3 Wecker (`A_PREVIEW`) + Zusammenfassung „n Wecker bis …“; Tippen öffnet den Tag. KEINE Löschknöpfe auf der Startseite
- „Alle Wecker ›“ öffnet `#alarmsOverlay` (gleiches Overlay-Muster wie die Einstellungen): nach Monaten gruppierte `<details>`, erster Monat offen, auf-/zugeklappte Monate bleiben beim Löschen erhalten (`openMonths`). Zurück-Geste schließt es
- Im Kalender ein dezenter Punkt (`.aind`) statt 🔔

### Geführte Einrichtung (ersetzt die frühere Text-Anleitung)
- Vollbild-Ebene `#wizBg.wiz-ov` nach dem Overlay-Muster (Ebene scrollt selbst, `.open`-Klasse, `body.overflow`), `z-index:150` (über Navigation/Sheet, unter Toast/Dialog). Navigation unten `position:sticky` innerhalb der Ebene
- Schritte: 1 Startwoche (KW + Jahr, Anzeige Mo–So) → 2 Rhythmus (Vorlagen `WIZ_TPLS` + Wochenraster, Tippen reihum leer→Frei→Früh→Spät→Nacht, Zellen `.pday[data-wi]` – NICHT `data-idx`, das gehört zu `#patGrid`) → 3 Weckzeiten (nur Schichtarten im Muster, `<input type="time">` + „automatisch wecken“) → 4 Bundesland → Abschluss (Zusammenfassung aus `upcomingAlarms()`, Hinweis Test-Alarm, „Zum Plan“ = Plan + Kalender im Monat der Startwoche)
- ENTWURF: Alle Eingaben liegen in `W` und werden erst mit „Einrichten“ (Schritt 4) übernommen (`wizApply`). „Überspringen“, Zurück-Geste und Schließen ändern also nichts. Übernommen wird nur, was sich gegenüber `S` geändert hat – ausschließlich über die Setter `applyStartDate`, `setWeeksCount`, `setPatternDay`, `setShiftTime`, `setShiftAuto`. `setShiftAuto` NUR bei geändertem Schalter rufen (`setShiftAuto(t,true)` leert `S.suppressed` dieser Art → gelöschte Wecker kämen zurück). Danach ausstehenden `scheduleResync` verwerfen und einmal still `resyncAlarms({quiet:true})`
- Vorbelegung beim erneuten Start: aktuelle Werte aus `S`; Vorlagen erst beim Antippen. „automatisch wecken“: Art schon im Muster → aktueller Stand (`autoSchedule && alarmEnabled`), neue Art → Schichten an, Frei aus
- Start automatisch, solange weder `S.wizardDone` noch der localStorage-Merker `schichtplan-wizard-done` gesetzt ist; sonst über `#startWizBtn` (Bereich Schichtplan → App). Schließen/Einrichten setzt beides
- Tests: `tests/einrichtung.test.js`

### Persistenz von Design und Einrichtung
- `S.theme` und `S.wizardDone` werden wie der übrige Zustand nativ gesichert (zusätzlich zu `localStorage`), weil `localStorage` bei Absturz/Stromverlust verloren gehen kann. Bestehende Installationen übernehmen den alten `localStorage`-Merker beim Start

### Wochenrhythmus-Eingabe
- Über dem Muster steht eine Kopfzeile Mo–So (`.pdh`), weil belegte Tage den Schichtnamen statt des Wochentags zeigen
- Schnellauswahl: Legenden-Einträge Frei/Früh/Spät/Nacht sind Buttons (`#patLegend .pick`, `patBrush`). Gewählt → Tag antippen setzt die Schicht, gleicher Tag nochmal → leer. Ohne Auswahl wechselt ein Tipp reihum (leer → Frei → Früh → Spät → Nacht). „Ausnahme“/„Feiertag“ sind NICHT wählbar (nur Erklärung)
- Ziehen (seit 1.18, ZUSÄTZLICH – Antippen bleibt unverändert): `attachPatDrag(box, o)` für `#patGrid` (`data-idx`) und die Einrichtung (`#wizBody`, `data-wi`). Ohne Legende: Tag `PAT_HOLD_MS` (350 ms) gedrückt halten → kurze Vibration → über Tage ziehen, sie bekommen die Schicht des ersten Tags (auch „leer“). Wer vorher wischt (> `PAT_MOVE_TOL` 8 px), scrollt die Seite wie bisher. Mit gewählter Legende: WAAGERECHT über Tage wischen setzt sofort die Pinsel-Schicht (kein Umschalten auf leer wie beim Antippen), dabei scrollt die Seite nicht; SENKRECHT wischen scrollt die Seite und setzt nichts (sonst überschreibt Scrollen mit vergessener Auswahl Tage); gedrückt halten + ziehen setzt die Pinsel-Schicht in jede Richtung. Entschieden wird bei der ersten Bewegung über `PAT_MOVE_TOL` (`decide`, aus `pointermove` und `touchmove`). Der erste Tag wird erst mitgesetzt, wenn ein zweiter erreicht ist (`paintTo`). Die Legenden-Auswahl wird beim Verlassen des Bereichs Schichtplan aufgehoben (`showTab`). Treffer per `elementFromPoint`; zwischen zwei Zeiger-Ereignissen wird der Weg alle `PAT_STEP` (10 px) abgetastet (`paintPath`), damit schnelles Wischen keine Tage auslässt. Zellen werden während des Ziehens nur umgefärbt (`patCellPaint`), gespeichert/abgeglichen wird einmal beim Loslassen. Der Klick nach dem Loslassen wird geschluckt (Capture-Listener) – aber nur, wenn über mindestens einen weiteren Tag gezogen wurde (halten und loslassen bleibt ein Antippen); der nächste `pointerdown` hebt die Sperre auf. `pointerup`/`pointercancel` hängen am Fenster (Maus außerhalb losgelassen), verglichen wird die `pointerId`, ein zweiter Finger (`isPrimary===false`) wird ignoriert. KEIN `setPointerCapture` (der Klick ginge sonst an das Raster statt an den Tag). `touchmove` non-passive mit `preventDefault` nur während des Ziehens bzw. beim waagerechten Wischen mit Legende. Stand 1.18 im Emulator geprüft (input motionevent: halten+senkrecht ziehen, schnelles Wischen scrollt, Legende+Wischen, Antippen); Richtungserkennung mit Legende am 29.11.2026 im Emulator (Android 16) mit echten Touch-Eingaben geprüft (`input swipe`/`input motionevent`): Legende+senkrecht scrollt und setzt nichts, Legende+waagerecht setzt ohne Scrollen, Legende+halten+senkrecht setzt, Antippen/kurz halten/Tipp direkt nach dem Wischen, Auswahl weg nach Bereichswechsel
- Wochen: 1 bis `MAX_WEEKS` (10), Standard bleibt 6. Gilt auch für die Einrichtung und beim Laden/Profil-Import (größere Werte → 10)
- „Rhythmus wiederholen“ (`S.patternRepeat`, Standard `true` = bisheriges Verhalten; Schalter `#patRepeat`, Erklärung `#patRepeatHint`, Setter `setPatternRepeat(on)`): `false` = Plan gilt einmal ab der Startwoche; ab Tag `weeksCount*7` liefert `getShift` Typ 0 wie vor dem Start (Wecker für „Tage ohne Eintrag“ gelten dort also wie vor dem Start). Im Profil enthalten (Format 2, siehe Profil). Ist ein einmaliger Plan abgelaufen (`planEndYmd()` < heute) und die Schicht steht im Rhythmus, nennen Schalter-Meldung und Stand im Bereich Wecker das Ende (`endedPlanDate`, Texte `wecker.toast_plan_ended`/`wecker.state_plan_ended`) statt „keine …-Tage im Rhythmus“. `#patRepeatHint` nennt das Enddatum – `applyStartDate` ruft deshalb `renderPatRepeat()`. Tests: `tests/rhythmus.test.js`

### Startwoche
- Standard: Auswahl per ISO-Kalenderwoche (`kwNum`/`kwYear`) → `S.startDate` = Montag der KW (`mondayOfIsoWeek`). Alternativ `S.startMode='date'`: Datumsauswahl, Label zeigt „Woche 1 = KW n“. Woche 1 beginnt immer am Montag der Woche von `startDate` (`mondayOf` in `getShift`)
- ISO-Wochenjahr beachten (`isoWeekYear`): 02.01.2027 liegt in KW 53/2026, 2026 hat 53 KW

### Schichttausch, Vorwecker, Weck-Verhalten
- `S.overrides` = `{"YYYY-MM-DD": 0..4}`: Schicht für einen Tag. `getShift()`: Ausnahme > Tausch > Muster. Vergangene Einträge löscht `purgeExpiredAlarms()`
- `S.preAlarmMin` (0/5/10/15/30/45/60): Vorwecker-Schlüssel `pre-<shift-Schlüssel>`, gehört zur selben Art wie der Hauptwecker (folgt deren Schalter „automatisch wecken“). Kann über Mitternacht auf den Vortag fallen → eigenes `ds` im Soll-Eintrag. Löschen eines Schicht-Weckers löscht seinen Vorwecker mit
- Schlummerzeit / ansteigende Lautstärke / nur Vibration liegen NATIV in `AlarmOptions` (gerätegeschützter Speicher, Direct Boot), Bridge `getAlarmOptions`/`setAlarmOptions`. Im Profil als `alarmOptions`

### Wecker-Limit (WICHTIG)
- Android erlaubt max. 500 gleichzeitige Wecker pro App (`IllegalStateException`). Mit Vorwecker kommen schnell >500 zusammen (im Test: 526)
- Deshalb: `AlarmStore` speichert ALLE, scharf beim AlarmManager sind nur die frühesten `AlarmScheduler.MAX_ARMED` (350). `place()` hält das Fenster beim Setzen ein, `refillWindow()` nach Löschen/Auslösen, `ensureWindow()` (Bridge `syncAlarmWindow`) nach Sammel-Abgleichen, `rescheduleAll()` nach Neustart
- `setAlarmForDate*` gibt `true` zurück, sobald gespeichert – auch wenn der Wecker erst später scharf wird

### Klingeln
- Jeder Wecker bekommt eine NEUE Benachrichtigungs-ID (`notificationId` im `AlarmService`). Bei gleicher ID behandelt SystemUI einen zweiten Wecker (z. B. Hauptwecker während der Vorwecker noch klingelt) als Update und zeigt KEIN Vollbild
- Vibration mit `VibrationAttributes.USAGE_ALARM` (ab 13) bzw. `AudioAttributes.USAGE_ALARM` – sonst unterdrückt Android sie bei „Bitte nicht stören“/Lautlos. Im DND-Modus „Totale Stille“ blockiert Android Wecker absichtlich komplett
- Fehlt die Vollbild- (14+) oder Exact-Alarm-Berechtigung (12/12L), zeigt die App oben einen roten Hinweis mit „Erlauben“ (`getAlarmPermissionIssue`/`openAlarmPermissionSettings`), Prüfung bei jeder Rückkehr in die App

### Zuverlässigkeits-Check (seit 1.16)
- Anlass: Im EXTREMEN Energiesparmodus (Pixel u. a.) pausiert Android alle Apps außer den „wichtigen Apps“ – kein Klingeln, keine Benachrichtigung. Das kann die App weder erkennen noch umgehen; nur der Nutzer kann Schichtwecker dort eintragen → fester Hinweis. Der normale Energiesparmodus stört `setAlarmClock()` NICHT (Wecker sind ausgenommen)
- Kotlin: `Reliability.kt` = EINE Quelle für alle Prüfungen (auch `getAlarmPermissionIssue` und den Vollbild-Dialog beim Start). `ReliabilityTargets` = feste Ziel-Liste ohne Android-Klassen (JVM-Test `ReliabilityTargetsTest`)
- Brücke `getReliabilityStatus()` → JSON `{powerSave, ignoringBatteryOptimizations, backgroundRestricted, standbyBucket (Zahl), standbyBucketName (exempted/active/working_set/frequent/rare/restricted/never/unknown), canScheduleExactAlarms, appNotificationsEnabled, alarmChannelEnabled (Kanal `schichtplan_alarm_v4` nicht IMPORTANCE_NONE; fehlt er noch = true), notificationsEnabled (= beide), fullScreenIntentAllowed}`. Nicht lesbare Punkte fehlen im JSON (Oberfläche blendet sie aus)
- Brücke `openSystemSettings(ziel)`, NUR diese Ziele (sonst ignoriert): `battery_saver` (ACTION_BATTERY_SAVER_SETTINGS → POWER_USAGE_SUMMARY), `app_battery` (Seite „Akkunutzung der App“ `android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL`, im SDK versteckt), `battery_optimization` (ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), `notifications` (App-Benachrichtigungen bzw. Kanal-Seite, wenn nur der Wecker-Kanal aus ist), `full_screen`, `exact_alarm`. Je Ziel Kandidaten der Reihe nach, letzter Rückfall immer App-Details. ❌ KEIN `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (Play-Richtlinie)
- Neu abfragen: `MainActivity.onResume` ruft `window.onAppResumed()`, zusätzlich `visibilitychange`, Öffnen des Bereichs Wecker, Sprach-/Designwechsel (`refreshReliability()` = eine Abfrage für roten Hinweis + Karte)
- Oberfläche (`REL_ITEMS` in app.js): Stufen `crit` (Benachrichtigungen aus, exakte Wecker fehlen, Akkunutzung „Eingeschränkt“) → roter Hinweis `#permWarn` im Plan + Hinweis `#relBadge` oben im Bereich Wecker; `warn` (Vollbild fehlt, Standby-Gruppe 45 = restricted) und `tip` (Akku-Optimierung an – Normalfall, zählt NICHT als Problem). Karte `#relCard` im Bereich Wecker (vor „Prüfen“): alles gut = eine positive Zeile, sonst Liste ✓/⚠ mit „Einstellungen öffnen“ (`data-rel-target`); Energiesparmodus an = Infozeile; darunter fest der Block „Extremer Energiesparmodus“ (`#relExtremeBtn` → `battery_saver`). Einrichtungs-Abschluss: `.wiz-extreme` + `#wizExtremeBtn`. Ohne Brücke: keine Prüfpunkte, keine Knöpfe, Hinweistext bleibt
- `#permWarn`: `exact`/`fullscreen` kommen weiter aus `getAlarmPermissionIssue` (Knopf „Erlauben“ → `openAlarmPermissionSettings`), die neuen kritischen Punkte aus dem Check (Knopf „Einstellungen öffnen“ → `openSystemSettings`). Texte `rel.*`, `wiz.extreme`; Tests `tests/zuverlaessigkeit.test.js` (Mock `withReliability` in `tests/lang-bridge.js`, steckt in jeder `withLang`-Brücke)

### Zurück-Geste
- `MainActivity.backCallback` fragt `window.handleBack()`: schließt Dialog → Einrichtung (einen Schritt zurück, auf Schritt 1 schließen, auf dem Abschluss „Zum Plan“) → Tages-Sheet → „Alle Wecker“ → anderer Bereich zurück zum Plan; erst wenn nichts offen ist, verlässt die App

### WebView-Kompatibilität
- Die WebView wird über den Play Store aktualisiert; die Fallbacks in `app.css` (`top/right/bottom/left` vor `inset`) stammen aus einem Test mit altem WebView und schaden nicht

### Widget
- `ShiftWidget` zeigt heute/morgen + nächsten Wecker. `app.js` schickt bei jedem `save()` 60 Tage Schichtnamen (`Android.updateWidget`), der nächste Wecker kommt aus dem `AlarmStore`
- KEIN `updatePeriodMillis` (Strom): Aktualisierung bei Änderungen, nach Wecker/Schlummern/Neustart und per nicht weckendem `AlarmManager.RTC`-Alarm kurz nach Mitternacht

### Kalender-Export
- `buildIcs()`: Früh/Spät/Nacht + Ausnahmen der nächsten 12 Monate als ganztägige Termine, gleiche Folgetage zusammengefasst, CRLF. Export über `Android.exportFile(text, name, mime)` (eigener `CreateDocument`-Dialog je MIME-Typ)

### Version
- `versionCode`/`versionName` NUR in `app/build.gradle.kts` pflegen und bei jeder ausgelieferten APK erhöhen. Die App zeigt die Version unten in den Einstellungen (`Android.getAppVersion()`)

### Reset-Verhalten
- „Alles zurücksetzen“ ruft `cancelAlarm()` je Wecker + `Android.cancelAllAlarms()` VOR `createDefaultState()`

### Rückgabewerte
- `setAlarmForDate` / `setAlarmForDateSilent` / `cancelAlarm` geben `Boolean` zurück; `cancelAlarm` zeigt KEINEN Toast (Meldung macht die Web-Oberfläche)

## Kalender-Icons

- `🔔` = Wecker TATSÄCHLICH gesetzt (via `activeAlarms`)
- ❌ KEINE halbtransparenten "Wecker stellbar"-Icons mehr (verwirrend für Nutzer)
- Kalendertage sind klickbar für Wecker-Einstellung ohne extra Icon-Hinweis

## Bekannte Bugs (behoben)

- ~~Doppelter Alarm-Ton~~ → setSound/setVibrate aus Notification entfernt
- ~~cancelAll() löscht alle Notifications~~ → cancel(requestCode)
- ~~Snooze-Key-Trunkierung~~ → (inzwischen ersetzt durch `<key>#snooze`)
- ~~color-mix() inkompatibel~~ → harte Fallback-Werte
- ~~activeAlarms erlaubt nur 1 Wecker/Tag~~ → Array-Struktur
- ~~Feiertage nicht ausgeschlossen~~ → prüfen in `expectedAlarmsFor`
- ~~DST off-by-one~~ → Uhrzeit 12:00 statt 0:00 in mondayOf/getShift
- ~~"Wecker stellbar"-Icons überall~~ → entfernt, nur noch echte Wecker-Icons
- ~~pendingWebView Memory Leak~~ → onDestroy() setzt auf null
- ~~setAlarmForDate Rückgabewert ignoriert~~ → prüft jetzt false
- ~~Reset löscht keine Android-Wecker~~ → cancelAlarm() vor createDefaultState()
- ~~Doppelter Ton via Channel-Sound~~ → Notification-Channel ohne setSound()/Vibration, ID auf v4 gebumpt
- ~~Buß-und-Bettag (SN) falsch, wenn 23.11. Mittwoch~~ → Rückwärtssuche ab 22.11. (16.–22.11. korrekt)
- ~~Klingelton-Anzeige nach Neustart falsch~~ → updateRingtoneUI() im INIT
- ~~save() verschluckt localStorage-Fehler~~ → Toast-Meldung bei Fehlern
- ~~SCHEDULE_EXACT_ALARM-Entfernung (15.09.2026) ließ setAlarmClock() mit SecurityException scheitern~~ → USE_EXACT_ALARM + SCHEDULE_EXACT_ALARM
- ~~Wecker nach Neustart verloren~~ → AlarmStore + BootReceiver
- ~~Ein/Aus-Taste schaltet Wecker stumm (onStop)~~ → Ton im AlarmService
- ~~Stummer Wecker bei entsperrtem Handy (Activity-Start blockiert)~~ → Ton im AlarmService, Notification mit contentIntent + Aktionen
- ~~Urlaub/Musteränderung/Abschalten lässt alte Wecker stehen~~ → resyncAlarms()
- ~~Schichtwecker an Feiertagen stillschweigend übersprungen~~ → Option, Standard: klingeln
- ~~Reformationstag fehlte in HB/HH/NI/SH, Mariä Himmelfahrt in SL~~ → ergänzt
- ~~Reset: Toast-Flut durch cancelAlarm()~~ → cancelAlarm ohne Toast
- ~~Zweites Schlummern nicht mehr löschbar~~ → Schlüssel `<key>#snooze`
- ~~Vollbild-Berechtigung: Einstellungen ohne Erklärung bei jedem Start~~ → Hinweisdialog
- ~~Wecker stumm + Absturz vor dem ersten Entsperren nach einem Neustart (Widget-Abfrage im `AlarmReceiver`/`BootReceiver` warf `IllegalStateException`)~~ → `ShiftWidget.refresh()` wirft nie, `AlarmReceiver` startet zuerst den Dienst

## Tests

- Web-Logik: `cd tests && npm install && npm test` (`run-all.js` führt alle `tests/*.test.js` aus; jsdom, nachgebaute Android-Bridge). `einrichtung.test.js`: geführte Einrichtung; `zuverlaessigkeit.test.js`: Zuverlässigkeits-Check (Karte, Hinweise, Ziele, ohne Brücke, alle Sprachen); `wecker.test.js`: Schalter „automatisch wecken“, Migration, Meldungen, Zeitauswahl, Einzelwecker; `webapp.test.js`: Urlaub, Weckzeit, Löschen, Feiertage, Profil-Export/-Import inkl. manipulierter Dateien, Waisen-Übernahme, Persistenz, Bereiche, Reset
- Vor jedem Release zusätzlich auf Gerät/Emulator: frische Installation, Dark Mode an/aus, Test-Alarm bei gesperrtem Bildschirm, Neustart MIT PIN ohne Entsperren
- `./gradlew lintDebug` muss ohne Fehler durchlaufen
- CI: `.github/workflows/build.yml` (Tests, Lint, Debug-APK bei jedem Push; signiertes GitHub-Release bei Tag `v<versionName>`)

## Build-Commands

```bash
./gradlew assembleDebug    # Debug APK bauen
./gradlew assembleRelease  # Release APK bauen (signing nötig)
```
## Energiespar-Tests (Emulator, 31.10.2026, Version 1.15)

- Test-Alarm (setAlarmClock) klingelt pünktlich bei: normal, normaler Energiesparmodus (`settings put global low_power 1`), Akkunutzung „Eingeschränkt“ (`cmd appops set <pkg> RUN_ANY_IN_BACKGROUND ignore`). Tiefer Doze ließ sich im Emulator nicht erzwingen (bleibt INACTIVE); setAlarmClock ist laut Doku ausgenommen.
- **Pausierte App** (`pm suspend <pkg>` = Pixel „Extremer Energiesparmodus“): AlarmReceiver bekommt den Alarm, aber AlarmActivity wird blockiert, Benachrichtigung ausgeblendet, Ton stumm → Wecker praktisch tot. Nur lösbar durch den Nutzer („Wichtige Apps“) → Hinweis im Zuverlässigkeits-Check und in der Einrichtung.
- Audio-Härtung (Android 16, „AudioHardening … would be muted“, derzeit nur Protokoll): Seit 1.17 startet AlarmService den Ton erst, wenn AlarmActivity sichtbar ist (`AlarmService.onAlarmScreenVisible()` aus `onResume`), spätestens nach 1,5 s (`SOUND_FALLBACK_MS`), und fordert Audio-Fokus (USAGE_ALARM) an. Gemessen: Bildschirm aus/gesperrt → keine Warnung mehr. Handy gerade in Benutzung (andere App vorne, Android zeigt nur Heads-up) → Warnung bleibt (Fokus „would be ignored“, Wiedergabe „would be muted“); von der App nicht lösbar, bei neuen Android-Versionen prüfen. Prüfen mit `adb shell dumpsys audio | grep AudioHardening`.
- Testablauf: Test-Alarm in der App auslösen, Zustand per adb setzen, Bildschirm aus, nach ~30 s prüfen, ob `AlarmActivity` angezeigt wurde (logcat „Displayed …AlarmActivity“).
