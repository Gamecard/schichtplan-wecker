//! FFI-kompatibles Domänen-Datenmodell für `schichtplan-core`.

use std::collections::HashMap;

use chrono::{Datelike, NaiveDate, NaiveTime, Timelike};
use serde::{Deserialize, Serialize};

/// Maximale Länge des Schichtrhythmus in Wochen (1..=10).
pub const MAX_WEEKS: u8 = 10;
/// Zulässige Vorwecker-Abstände in Minuten.
pub const ALLOWED_PRE_ALARM_MINUTES: [u8; 7] = [0, 5, 10, 15, 30, 45, 60];
/// Zulässige Schlummerzeiten in Minuten.
pub const ALLOWED_SNOOZE_MINUTES: [u8; 5] = [3, 5, 10, 15, 20];
/// Aktuelles Profil-Sicherungsformat (kompatibel mit v1.19–v1.21).
pub const PROFILE_FORMAT_VERSION: u32 = 2;

#[derive(Debug, thiserror::Error, uniffi::Error, PartialEq, Eq)]
pub enum CoreError {
    #[error("Ungültiges Datum: {year:04}-{month:02}-{day:02}")]
    InvalidDate { year: i32, month: u8, day: u8 },

    #[error("Ungültige Uhrzeit: {hour:02}:{minute:02}")]
    InvalidTime { hour: u8, minute: u8 },

    #[error("Unbekannte IANA-Zeitzone: {tz_id}")]
    InvalidTimeZone { tz_id: String },

    #[error("Ungültige Wochenanzahl {weeks} (erlaubt: 1..=10)")]
    InvalidWeeksCount { weeks: u8 },

    #[error("Ungültiger Muster-Index {index} (Länge: {len})")]
    InvalidPatternIndex { index: u16, len: u16 },

    #[error("Ungültige Region '{region}' für Land '{country}'")]
    InvalidRegion { country: String, region: String },

    #[error("Enddatum liegt vor Startdatum")]
    EndBeforeStart,

    #[error("Weckzeit liegt in der Vergangenheit")]
    AlarmInPast,

    #[error("Profil-Format {version} ist neuer als unterstützt ({max_supported})")]
    UnsupportedProfileFormat { version: u32, max_supported: u32 },

    #[error("Ungültige Sprachdatei: {detail}")]
    InvalidLanguageFile { detail: String },

    #[error("Speicherfehler: {detail}")]
    Storage { detail: String },

    #[error("Ungültiges Daten- oder Profilformat: {detail}")]
    Serialization { detail: String },
}

/// Kalenderdatum ohne Zeitzone (FFI-Repräsentation von `chrono::NaiveDate`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize, uniffi::Record)]
pub struct LocalDate {
    pub year: i32,
    pub month: u8,
    pub day: u8,
}

impl LocalDate {
    pub const fn new(year: i32, month: u8, day: u8) -> Self {
        Self { year, month, day }
    }

    pub fn to_naive(self) -> Result<NaiveDate, CoreError> {
        NaiveDate::from_ymd_opt(self.year, u32::from(self.month), u32::from(self.day)).ok_or(
            CoreError::InvalidDate {
                year: self.year,
                month: self.month,
                day: self.day,
            },
        )
    }

    pub fn from_naive(d: NaiveDate) -> Self {
        Self {
            year: d.year(),
            month: d.month() as u8,
            day: d.day() as u8,
        }
    }

    pub fn parse_ymd(s: &str) -> Result<Self, CoreError> {
        let trimmed = s.trim();
        let parts: Vec<&str> = trimmed.split('-').collect();
        if parts.len() != 3 || parts[0].len() != 4 || parts[1].len() != 2 || parts[2].len() != 2 {
            return Err(CoreError::Serialization {
                detail: format!("Ungültiges Datumsformat: {s}"),
            });
        }
        let d = NaiveDate::parse_from_str(trimmed, "%Y-%m-%d").map_err(|_| CoreError::Serialization {
            detail: format!("Ungültiges Kalenderdatum: {s}"),
        })?;
        Ok(Self::from_naive(d))
    }

    pub fn format_ymd(self) -> String {
        format!("{:04}-{:02}-{:02}", self.year, self.month, self.day)
    }

    pub fn format_ymd_compact(self) -> String {
        format!("{:04}{:02}{:02}", self.year, self.month, self.day)
    }
}

/// Wanduhrzeit `HH:MM` ohne Zeitzone (FFI-Repräsentation von `chrono::NaiveTime`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize, uniffi::Record)]
pub struct WallTime {
    pub hour: u8,
    pub minute: u8,
}

impl WallTime {
    pub const fn new(hour: u8, minute: u8) -> Self {
        Self { hour, minute }
    }

    pub fn to_naive(self) -> Result<NaiveTime, CoreError> {
        NaiveTime::from_hms_opt(u32::from(self.hour), u32::from(self.minute), 0).ok_or(
            CoreError::InvalidTime {
                hour: self.hour,
                minute: self.minute,
            },
        )
    }

    pub fn from_naive(t: NaiveTime) -> Self {
        Self {
            hour: t.hour() as u8,
            minute: t.minute() as u8,
        }
    }

    pub fn parse_hhmm(s: &str) -> Result<Self, CoreError> {
        let trimmed = s.trim();
        let Some((h_str, rest)) = trimmed.split_once(':') else {
            return Err(CoreError::Serialization {
                detail: format!("Ungültige Uhrzeit: {s}"),
            });
        };
        let m_str = rest.split(':').next().unwrap_or(rest);
        if h_str.is_empty() || h_str.len() > 2 || m_str.len() != 2 {
            return Err(CoreError::Serialization {
                detail: format!("Ungültiges Zeitformat: {s}"),
            });
        }
        let hour: u8 = h_str.parse().map_err(|_| CoreError::Serialization {
            detail: format!("Ungültige Stunde: {s}"),
        })?;
        let minute: u8 = m_str.parse().map_err(|_| CoreError::Serialization {
            detail: format!("Ungültige Minute: {s}"),
        })?;
        let wt = Self { hour, minute };
        wt.to_naive()?;
        Ok(wt)
    }

    pub fn format_hhmm(self) -> String {
        format!("{:02}:{:02}", self.hour, self.minute)
    }
}

/// Schichttyp (kompatibel mit v1.x Codes 0..=4).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum ShiftType {
    /// 0 = Kein Eintrag im Muster / vor Planbeginn / nach Ende eines Einmal-Plans.
    Empty,
    /// 1 = Freier Schicht-Tag.
    Free,
    /// 2 = Frühschicht.
    Early,
    /// 3 = Spätschicht.
    Late,
    /// 4 = Nachtschicht.
    Night,
}

impl ShiftType {
    pub fn from_v1_code(code: u8) -> Self {
        match code {
            1 => Self::Free,
            2 => Self::Early,
            3 => Self::Late,
            4 => Self::Night,
            _ => Self::Empty,
        }
    }

    pub fn to_v1_code(self) -> u8 {
        match self {
            Self::Empty => 0,
            Self::Free => 1,
            Self::Early => 2,
            Self::Late => 3,
            Self::Night => 4,
        }
    }

    pub fn cycle_next(self) -> Self {
        match self {
            Self::Empty => Self::Free,
            Self::Free => Self::Early,
            Self::Early => Self::Late,
            Self::Late => Self::Night,
            Self::Night => Self::Empty,
        }
    }

    pub fn i18n_key(self) -> Option<&'static str> {
        match self {
            Self::Empty => None,
            Self::Free => Some("shift.1"),
            Self::Early => Some("shift.2"),
            Self::Late => Some("shift.3"),
            Self::Night => Some("shift.4"),
        }
    }

    pub fn legacy_german_name(self) -> &'static str {
        match self {
            Self::Empty => "",
            Self::Free => "Frei",
            Self::Early => "Früh",
            Self::Late => "Spät",
            Self::Night => "Nacht",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum StartMode {
    IsoWeek,
    ExactDate,
}

impl StartMode {
    pub fn as_v1_str(self) -> &'static str {
        match self {
            Self::IsoWeek => "kw",
            Self::ExactDate => "date",
        }
    }

    pub fn from_v1_str(s: &str) -> Self {
        if s == "date" {
            Self::ExactDate
        } else {
            Self::IsoWeek
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum Country {
    De,
    At,
    Ch,
}

impl Country {
    pub fn code(self) -> &'static str {
        match self {
            Self::De => "DE",
            Self::At => "AT",
            Self::Ch => "CH",
        }
    }

    pub fn from_code_or_default(code: Option<&str>) -> Self {
        match code {
            Some("AT") => Self::At,
            Some("CH") => Self::Ch,
            _ => Self::De,
        }
    }

    pub fn default_region(self) -> &'static str {
        match self {
            Self::De => "NW",
            Self::At => "W",
            Self::Ch => "ZH",
        }
    }

    pub fn i18n_key(self) -> &'static str {
        match self {
            Self::De => "country.de",
            Self::At => "country.at",
            Self::Ch => "country.ch",
        }
    }
}

/// Ein Bundesland bzw. Kanton/Teilgebiet für die Regionsauswahl in der UI.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RegionOption {
    pub code: String,
    pub label: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum ExceptionKind {
    Vacation,
    Sick,
    Training,
    Other,
}

impl ExceptionKind {
    pub fn from_legacy_type(raw: &str) -> (Self, Option<String>) {
        match raw {
            "Urlaub" => (Self::Vacation, None),
            "Krank" => (Self::Sick, None),
            "Schulung" => (Self::Training, None),
            other => {
                let truncated: String = other.chars().take(40).collect();
                (Self::Other, Some(truncated))
            }
        }
    }

    pub fn to_legacy_type(self, custom_label: Option<&str>) -> String {
        match self {
            Self::Vacation => "Urlaub".to_string(),
            Self::Sick => "Krank".to_string(),
            Self::Training => "Schulung".to_string(),
            Self::Other => custom_label.unwrap_or("Ausnahme").to_string(),
        }
    }
}

/// Mehrtägige oder eintägige Ausnahme (Urlaub, Krank, Schulung).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ShiftException {
    pub id: String,
    pub start_date: LocalDate,
    pub end_date: LocalDate,
    pub kind: ExceptionKind,
    pub custom_label: Option<String>,
}

/// Automatischer Wecker für eine bestimmte Schichtart (1..=4).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ShiftAlarmRule {
    pub enabled: bool,
    pub time: WallTime,
}

/// Automatischer Wecker für unbelegte Tage (`ShiftType::Empty`) ohne Feiertag.
/// `weekdays`: `0 = Montag ..= 6 = Sonntag`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct FreeDayAlarmConfig {
    pub enabled: bool,
    pub time: WallTime,
    pub weekdays: Vec<u8>,
}

/// Automatischer Wecker für gesetzliche Feiertage.
/// Ist `enabled == true`, werden an Feiertagen alle anderen automatischen Wecker
/// (Schichtwecker inkl. Vorwecker sowie unbelegte Tage) deaktiviert.
/// Ist `time == Some(t)`, klingelt stattdessen dieser Feiertags-Wecker um `t`.
/// Ist `time == None` („Keine Zeit“), klingelt an Feiertagen kein automatischer Wecker.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize, uniffi::Record)]
pub struct HolidayAlarmConfig {
    pub enabled: bool,
    pub time: Option<WallTime>,
}

/// Manuell gesetzter Einzelwecker (bzw. manuell überschriebener Schichtwecker).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ManualAlarm {
    pub alarm_key: String,
    pub date: LocalDate,
    pub time: WallTime,
    pub label: String,
}

/// Aktiver Schlummer-Wecker (fester UTC-Zeitpunkt nach Drücken von „Schlummern“).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct ActiveSnooze {
    pub snooze_key: String,
    pub source_key: String,
    pub trigger_utc_ms: i64,
    pub message: String,
}

/// Weck-Verhalten für `AlarmService` (Direct-Boot-lesbar im Device-Protected Storage).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AlarmBehavior {
    pub snooze_minutes: u8,
    pub rising_volume: bool,
    pub vibrate_only: bool,
    pub custom_ringtone_uri: Option<String>,
    pub custom_ringtone_name: Option<String>,
}

impl Default for AlarmBehavior {
    fn default() -> Self {
        Self {
            snooze_minutes: 5,
            rising_volume: false,
            vibrate_only: false,
            custom_ringtone_uri: None,
            custom_ringtone_name: None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum ThemeMode {
    System,
    Light,
    Dark,
}

impl ThemeMode {
    pub fn as_v1_str(self) -> &'static str {
        match self {
            Self::System => "system",
            Self::Light => "light",
            Self::Dark => "dark",
        }
    }

    pub fn from_v1_str(s: &str) -> Self {
        match s {
            "light" => Self::Light,
            "dark" => Self::Dark,
            _ => Self::System,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum VisualDesign {
    Classic,
    Anime,
}

impl VisualDesign {
    pub fn as_v1_str(self) -> &'static str {
        match self {
            Self::Classic => "classic",
            Self::Anime => "anime",
        }
    }

    pub fn from_v1_str(s: &str) -> Self {
        if s == "anime" {
            Self::Anime
        } else {
            Self::Classic
        }
    }
}

/// Gesamter persistierter Anwendungszustand (`state.json` im Device-Protected Storage).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct AppState {
    pub schema_version: u32,
    pub migrated_from_v1: bool,
    pub start_date: Option<LocalDate>,
    pub start_mode: StartMode,
    pub weeks_count: u8,
    pub pattern_repeat: bool,
    pub pattern: Vec<ShiftType>,
    pub country: Country,
    pub region_code: String,
    pub exceptions: Vec<ShiftException>,
    /// Schichttausche einzelner Tage (`"YYYY-MM-DD" -> ShiftType`).
    pub day_overrides: HashMap<String, ShiftType>,
    pub free_shift_alarm: ShiftAlarmRule,
    pub early_shift_alarm: ShiftAlarmRule,
    pub late_shift_alarm: ShiftAlarmRule,
    pub night_shift_alarm: ShiftAlarmRule,
    pub free_day_alarm: FreeDayAlarmConfig,
    #[serde(default)]
    pub holiday_alarm: HolidayAlarmConfig,
    pub skip_holidays_for_shifts: bool,
    pub pre_alarm_minutes: u8,
    pub manual_alarms: Vec<ManualAlarm>,
    /// Vom Nutzer gezielt gelöschte Auto-Wecker-Keys (z. B. `"shift-2027-01-04-t2"`).
    pub suppressed_keys: Vec<String>,
    pub active_snooze: Option<ActiveSnooze>,
    pub behavior: AlarmBehavior,
    /// `"auto"`, `"custom"` oder eingebauter Sprachcode (`"de"`, `"en"`, `"tr"`, `"ru"`, `"pl"`).
    pub language_setting: String,
    pub theme: ThemeMode,
    pub design: VisualDesign,
    pub wizard_done: bool,
    /// Automatische GitHub-Update-Prüfung beim Öffnen der App (nur `github`-Variante, max. 1× täglich).
    #[serde(default = "default_true")]
    pub auto_check_updates: bool,
    /// Zeitstempel (UTC-ms) der letzten automatischen Update-Prüfung.
    #[serde(default)]
    pub last_update_check_utc_ms: i64,
}

const fn default_true() -> bool {
    true
}

impl Default for AppState {
    fn default() -> Self {
        Self {
            schema_version: 2,
            migrated_from_v1: false,
            start_date: None,
            start_mode: StartMode::IsoWeek,
            weeks_count: 6,
            pattern_repeat: true,
            pattern: vec![ShiftType::Empty; 6 * 7],
            country: Country::De,
            region_code: "NW".to_string(),
            exceptions: Vec::new(),
            day_overrides: HashMap::new(),
            free_shift_alarm: ShiftAlarmRule {
                enabled: false,
                time: WallTime::new(7, 0),
            },
            early_shift_alarm: ShiftAlarmRule {
                enabled: false,
                time: WallTime::new(5, 30),
            },
            late_shift_alarm: ShiftAlarmRule {
                enabled: false,
                time: WallTime::new(13, 0),
            },
            night_shift_alarm: ShiftAlarmRule {
                enabled: false,
                time: WallTime::new(21, 0),
            },
            free_day_alarm: FreeDayAlarmConfig {
                enabled: false,
                time: WallTime::new(7, 0),
                weekdays: vec![0, 1, 2, 3, 4],
            },
            holiday_alarm: HolidayAlarmConfig::default(),
            skip_holidays_for_shifts: false,
            pre_alarm_minutes: 0,
            manual_alarms: Vec::new(),
            suppressed_keys: Vec::new(),
            active_snooze: None,
            behavior: AlarmBehavior::default(),
            language_setting: "auto".to_string(),
            theme: ThemeMode::System,
            design: VisualDesign::Classic,
            wizard_done: false,
            auto_check_updates: true,
            last_update_check_utc_ms: 0,
        }
    }
}

impl AppState {
    pub fn rule_for_shift(&self, shift: ShiftType) -> Option<ShiftAlarmRule> {
        match shift {
            ShiftType::Free => Some(self.free_shift_alarm),
            ShiftType::Early => Some(self.early_shift_alarm),
            ShiftType::Late => Some(self.late_shift_alarm),
            ShiftType::Night => Some(self.night_shift_alarm),
            ShiftType::Empty => None,
        }
    }

    pub fn set_rule_for_shift(&mut self, shift: ShiftType, rule: ShiftAlarmRule) {
        match shift {
            ShiftType::Free => self.free_shift_alarm = rule,
            ShiftType::Early => self.early_shift_alarm = rule,
            ShiftType::Late => self.late_shift_alarm = rule,
            ShiftType::Night => self.night_shift_alarm = rule,
            ShiftType::Empty => {}
        }
    }
}

// ============================================================================
// Ausgabe-Records für AlarmManager, Kalender, i18n & Widget
// ============================================================================

/// Dokumentation, wie eine Wanduhrzeit bei der Zeitzonen-Auflösung behandelt wurde.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DstResolution {
    /// Eindeutiger lokaler Zeitpunkt (`LocalResult::Single`).
    Exact,
    /// Doppelte Stunde bei Herbst-Zeitumstellung (`LocalResult::Ambiguous` -> früheres Auftreten gewählt).
    AmbiguousEarliest,
    /// Übersprungene Stunde bei Frühjahrs-Zeitumstellung (`LocalResult::None` -> auf ersten gültigen Zeitpunkt vorgerückt).
    GapShifted { effective_time: WallTime },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AlarmTriggerKind {
    Shift { shift: ShiftType, is_pre_alarm: bool },
    FreeDay,
    Holiday,
    ManualCustom,
    Snooze,
}

/// Spezifikation eines berechneten Weckzeitpunkts für Androids `AlarmManager.setAlarmClock()`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NextAlarmSpec {
    pub alarm_key: String,
    pub trigger_utc_ms: i64,
    pub wall_date: LocalDate,
    pub wall_time: WallTime,
    pub dst_resolution: DstResolution,
    pub kind: AlarmTriggerKind,
    /// Lokalisierter Anzeigename (z. B. `"Früh"` / `"Early"` / `"Vorwecker Früh"`).
    pub display_name: String,
    /// Lokalisierter Benachrichtigungstext (z. B. `"Früh (09.11.2026)"`).
    pub message: String,
    pub is_auto: bool,
    pub behavior: AlarmBehavior,
}

impl NextAlarmSpec {
    /// Effektive lokale Wanduhrzeit (berücksichtigt `GapShifted` bei Frühjahrs-Sommerzeitsprung).
    pub fn effective_wall_time(&self) -> WallTime {
        match self.dst_resolution {
            DstResolution::GapShifted { effective_time } => effective_time,
            _ => self.wall_time,
        }
    }
}

/// Informationen über ein verfügbares GitHub-Release-Update (`github`-Build-Variante).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GithubUpdateInfo {
    pub tag_name: String,
    pub version_name: String,
    pub asset_name: String,
    pub download_url: String,
    pub asset_size_bytes: u64,
    /// Erwarteter SHA-256-Hex-Digest (64 Zeichen) aus dem GitHub-API-Feld `digest`, falls vorhanden.
    pub sha256_hex: Option<String>,
    pub release_notes: String,
    pub html_url: String,
}

/// Berechneter Tagesstatus für Kalender, Tages-Sheet und Widget.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct DayScheduleInfo {
    pub date: LocalDate,
    /// ISO-Wochentag (`0 = Montag ..= 6 = Sonntag`).
    pub weekday_mon0: u8,
    pub iso_week: u8,
    pub iso_week_year: i32,
    pub shift: ShiftType,
    pub shift_label: String,
    pub is_swapped: bool,
    pub exception: Option<ShiftException>,
    pub exception_label: Option<String>,
    pub holiday_id: Option<String>,
    pub holiday_label: Option<String>,
    /// Geplante Weckzeiten an diesem Kalendertag (für Punkt-Indikator & Tages-Sheet).
    pub scheduled_alarm_times: Vec<WallTime>,
}

/// Eine Wochenzeile im Monatskalender (KW + bis zu 7 Zellen, `None` = leere Randzelle).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CalendarWeekRow {
    pub iso_week: u8,
    pub cells: Vec<Option<DayScheduleInfo>>,
}

/// Komplettes, fertig lokalisiertes Monatsblatt für die native Kalender-Ansicht.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MonthCalendarView {
    pub year: i32,
    pub month: u8,
    pub title: String,
    pub weekday_headers: Vec<String>,
    pub kw_header: String,
    pub today: LocalDate,
    pub weeks: Vec<CalendarWeekRow>,
}

/// Zusammenfassung für das Startbildschirm-Widget (`ShiftWidget`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WidgetSummary {
    pub today_line: String,
    pub tomorrow_line: String,
    pub next_alarm_line: String,
    pub next_alarm: Option<NextAlarmSpec>,
}

/// Verfügbare Sprache für das Sprachauswahl-Menü.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct LanguageOption {
    pub code: String,
    pub display_name: String,
}

/// Ergebnis eines iCalendar-Exports (`.ics`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct IcsExportResult {
    pub file_name: String,
    pub ics_content: String,
    pub event_count: u32,
}

/// Ergebnis der einmaligen v1.21-Datenmigration beim Store-Update.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MigrationReport {
    pub performed: bool,
    pub migrated_pattern_days: u32,
    pub migrated_exceptions: u32,
    pub migrated_overrides: u32,
    pub migrated_manual_alarms: u32,
    pub rescued_active_snooze: bool,
    pub legacy_request_codes_to_cancel: Vec<i32>,
}
