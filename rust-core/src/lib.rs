//! `schichtplan-core` – Zeitzonen- und Zeitumstellungs-sicherer Rust-Kern für `schichtplan-wecker`.
//!
//! Exportiert über Mozilla UniFFI (`#[uniffi::export]`) eine typsichere, zustandshaltende
//! Schnittstelle (`SchichtplanEngine`) für die schlanke Android-Kotlin-App.

pub mod backup_ics;
pub mod holidays;
pub mod i18n;
pub mod migration;
pub mod model;
pub mod schedule;
pub mod storage;
pub mod time_tz;
pub mod ui_views;
pub mod updater;

use std::path::Path;
use std::sync::RwLock;

pub use crate::model::{
    ALLOWED_PRE_ALARM_MINUTES, ALLOWED_SNOOZE_MINUTES, ActiveSnooze, AlarmBehavior,
    AlarmTriggerKind, AppState, CalendarWeekRow, CoreError, Country, DayScheduleInfo,
    DstResolution, ExceptionKind, FreeDayAlarmConfig, GithubUpdateInfo, HolidayAlarmConfig,
    IcsExportResult, LanguageOption, LocalDate, MAX_WEEKS, ManualAlarm, MigrationReport,
    MonthCalendarView, NextAlarmSpec, PROFILE_FORMAT_VERSION, RegionOption, ShiftAlarmRule,
    ShiftException, ShiftType, StartMode, ThemeMode, VisualDesign, WallTime, WidgetSummary,
};

pub use crate::ui_views::{
    AlarmListItem, AlarmMonthGroup, AllAlarmsView, DaySheetView, ExceptionRowView,
    FreeDayAlarmRowView, HeaderAndNavView, HolidayAlarmRowView, MinuteChoice, PlanTabView,
    SchichtTabView, ShiftAlarmRowView, WeckerTabView, WizardDraft, WizardShiftTimeRow,
    WizardTemplateCard, WizardView,
};
use crate::holidays::{is_valid_region, localized_regions, sanitize_region};
use crate::i18n::{
    LangTable, MAX_CUSTOM_LANG_BYTES, Translator, export_language_template_json, is_valid_lang_code,
    list_available_languages,
};
use crate::schedule::{
    DEFAULT_HORIZON_DAYS, build_month_calendar, build_widget_summary, collect_upcoming_alarms,
    evaluate_day, plan_end_date,
};
use crate::storage::{
    StoragePaths, load_state_with_fallback, persist_state_atomic, read_custom_language_raw,
    write_custom_language_atomic,
};
use crate::time_tz::{
    iso_weeks_in_year, local_date_at, monday_of_iso_week, monday_of_week, parse_tz,
    resolve_wall_clock_to_utc_ms,
};

uniffi::setup_scaffolding!();

struct EngineInner {
    state: AppState,
    system_lang_tag: String,
    custom_lang: Option<LangTable>,
}

impl EngineInner {
    fn translator(&self) -> Translator {
        Translator::resolve(
            &self.state.language_setting,
            &self.system_lang_tag,
            self.custom_lang.clone(),
        )
    }
}

/// Zentrale, thread-sichere Rust-Engine für die Thin Kotlin Shell.
#[derive(uniffi::Object)]
pub struct SchichtplanEngine {
    paths: StoragePaths,
    inner: RwLock<EngineInner>,
}

impl SchichtplanEngine {
    /// Stellt sicher, dass `start_date` niemals unbeabsichtigt `None` bleibt (z. B. nach
    /// Überspringen des Einrichtungs-Assistenten oder beim Update einer betroffenen v2.0.0-Installation).
    fn ensure_start_date(&self, now_utc_ms: i64, tz: chrono_tz::Tz) {
        let missing = self
            .inner
            .read()
            .expect("RwLock vergiftet")
            .state
            .start_date
            .is_none();
        if !missing {
            return;
        }
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        if guard.state.start_date.is_none() {
            let today = local_date_at(now_utc_ms, tz);
            let initial = match guard.state.start_mode {
                StartMode::IsoWeek => LocalDate::from_naive(monday_of_week(today)),
                StartMode::ExactDate => LocalDate::from_naive(today),
            };
            guard.state.start_date = Some(initial);
            let _ = persist_state_atomic(&self.paths, &guard.state);
        }
    }
}

#[uniffi::export]
impl SchichtplanEngine {
    /// Öffnet oder initialisiert die Engine im angegebenen Verzeichnis.
    /// Unter Android zwingend `context.createDeviceProtectedStorageContext().filesDir.absolutePath`
    /// übergeben, damit Direct Boot (Wecker nach nächtlichem Reboot vor PIN-Eingabe) funktioniert!
    #[uniffi::constructor]
    pub fn open(storage_dir: String, system_lang_tag: String) -> Result<Self, CoreError> {
        let paths = StoragePaths::new(Path::new(&storage_dir))?;
        let state = load_state_with_fallback(&paths);
        let custom_lang = read_custom_language_raw(&paths, MAX_CUSTOM_LANG_BYTES)
            .and_then(|raw| LangTable::parse_json("custom", &raw).ok());

        Ok(Self {
            paths,
            inner: RwLock::new(EngineInner {
                state,
                system_lang_tag,
                custom_lang,
            }),
        })
    }

    /// Erzeugt eine reine In-Memory-Instanz (ohne Datei-I/O, ideal für Tests).
    #[uniffi::constructor]
    pub fn new_in_memory(system_lang_tag: String) -> Self {
        Self {
            paths: StoragePaths::in_memory(),
            inner: RwLock::new(EngineInner {
                state: AppState::default(),
                system_lang_tag,
                custom_lang: None,
            }),
        }
    }

    /// Aktualisiert das System-Sprachtag (z. B. nach `Intent.ACTION_LOCALE_CHANGED`).
    pub fn set_system_language(&self, system_lang_tag: String) {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.system_lang_tag = system_lang_tag;
    }

    /// Liefert eine vollständige Momentaufnahme des aktuellen Zustands.
    pub fn get_state(&self) -> AppState {
        self.inner.read().expect("RwLock vergiftet").state.clone()
    }

    // ── Wecker-Berechnung & AlarmManager-Lebenszyklus ──────────────────────

    /// Berechnet den EINEN nächsten Weckzeitpunkt für Androids `AlarmManager.setAlarmClock()`.
    pub fn compute_next_alarm(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<Option<NextAlarmSpec>, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        if let Some(first) =
            collect_upcoming_alarms(&guard.state, now_utc_ms, tz, 60, &tr).into_iter().next()
        {
            return Ok(Some(first));
        }
        Ok(
            collect_upcoming_alarms(&guard.state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, &tr)
                .into_iter()
                .next(),
        )
    }

    /// Liste aller kommenden Wecker innerhalb von `horizon_days` (max. 370 Tage).
    pub fn list_upcoming_alarms(
        &self,
        now_utc_ms: i64,
        tz_id: String,
        horizon_days: u16,
    ) -> Result<Vec<NextAlarmSpec>, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(collect_upcoming_alarms(
            &guard.state,
            now_utc_ms,
            tz,
            horizon_days.min(DEFAULT_HORIZON_DAYS),
            &tr,
        ))
    }

    /// Quittiert einen ausgelösten Wecker (`AlarmReceiver` NACH Start des `AlarmService`),
    /// bereinigt abgelaufene Snooze-/Einzelwecker/Tausche und liefert sofort den nächsten `NextAlarmSpec`.
    pub fn acknowledge_alarm_fired(
        &self,
        fired_key: String,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<Option<NextAlarmSpec>, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let today_naive = local_date_at(now_utc_ms, tz);
        let today_ymd = LocalDate::from_naive(today_naive).format_ymd();
        let min_override_ymd = LocalDate::from_naive(
            today_naive
                .checked_sub_days(chrono::Days::new(400))
                .unwrap_or(today_naive),
        )
        .format_ymd();
        let mut dirty = false;

        if guard
            .state
            .active_snooze
            .as_ref()
            .is_some_and(|s| s.snooze_key == fired_key || s.trigger_utc_ms <= now_utc_ms)
        {
            guard.state.active_snooze = None;
            dirty = true;
        }

        let before_manual = guard.state.manual_alarms.len();
        guard.state.manual_alarms.retain(|m| {
            if m.alarm_key == fired_key {
                return false;
            }
            match (m.date.to_naive(), m.time.to_naive()) {
                (Ok(d), Ok(t)) => resolve_wall_clock_to_utc_ms(d, t, tz).utc_ms > now_utc_ms,
                _ => false,
            }
        });
        if guard.state.manual_alarms.len() != before_manual {
            dirty = true;
        }

        // Abgelaufene Unterdrückungen & vergangene Tausche bereinigen
        let before_sup = guard.state.suppressed_keys.len();
        guard
            .state
            .suppressed_keys
            .retain(|k| extract_ymd_from_key(k).is_none_or(|ymd| ymd >= today_ymd.as_str()));
        if guard.state.suppressed_keys.len() != before_sup {
            dirty = true;
        }

        // Vergangene Schichttausche bleiben ~400 Tage für Kalender-Rückblick / Stundenzettel erhalten.
        let before_ov = guard.state.day_overrides.len();
        guard
            .state
            .day_overrides
            .retain(|ymd, _| ymd.as_str() >= min_override_ymd.as_str());
        if guard.state.day_overrides.len() != before_ov {
            dirty = true;
        }

        if dirty {
            persist_state_atomic(&self.paths, &guard.state)?;
        }

        let tr = guard.translator();
        Ok(
            collect_upcoming_alarms(&guard.state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, &tr)
                .into_iter()
                .next(),
        )
    }

    /// Plant einen Schlummer-Wecker (`#snooze`) ab `now_utc_ms` ein und liefert den nächsten Wecker zurück.
    pub fn schedule_snooze(
        &self,
        source_key: String,
        message: String,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<NextAlarmSpec, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let mins = i64::from(guard.state.behavior.snooze_minutes.clamp(1, 60));
        let trigger_utc_ms = now_utc_ms + mins * 60_000;
        let base = source_key.strip_suffix("#snooze").unwrap_or(&source_key);
        let snooze_key = format!("{base}#snooze");

        guard.state.active_snooze = Some(ActiveSnooze {
            snooze_key,
            source_key: base.to_string(),
            trigger_utc_ms,
            message,
        });
        persist_state_atomic(&self.paths, &guard.state)?;

        let tr = guard.translator();
        let next = collect_upcoming_alarms(&guard.state, now_utc_ms, tz, 60, &tr)
            .into_iter()
            .next()
            .expect("soeben eingeplanter Snooze liegt garantiert in der Zukunft");
        Ok(next)
    }

    // ── Schichtplan-, Urlaub-, Tausch- & Wecker-Mutationen ─────────────────

    pub fn set_start_date(&self, date: LocalDate, mode: StartMode) -> Result<(), CoreError> {
        let naive = date.to_naive()?;
        let normalized = match mode {
            StartMode::IsoWeek => LocalDate::from_naive(monday_of_week(naive)),
            StartMode::ExactDate => date,
        };
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.start_date = Some(normalized);
        guard.state.start_mode = mode;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_start_iso_week(&self, iso_year: i32, iso_week: u8) -> Result<LocalDate, CoreError> {
        let monday = monday_of_iso_week(iso_year, iso_week)?;
        let local_monday = LocalDate::from_naive(monday);
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.start_date = Some(local_monday);
        guard.state.start_mode = StartMode::IsoWeek;
        persist_state_atomic(&self.paths, &guard.state)?;
        Ok(local_monday)
    }

    pub fn get_iso_weeks_in_year(&self, iso_year: i32) -> u8 {
        iso_weeks_in_year(iso_year)
    }

    pub fn get_plan_end_date(&self) -> Option<LocalDate> {
        let guard = self.inner.read().expect("RwLock vergiftet");
        plan_end_date(&guard.state).map(LocalDate::from_naive)
    }

    pub fn set_pattern(
        &self,
        weeks_count: u8,
        mut pattern: Vec<ShiftType>,
        repeat: bool,
    ) -> Result<(), CoreError> {
        if !(1..=MAX_WEEKS).contains(&weeks_count) {
            return Err(CoreError::InvalidWeeksCount { weeks: weeks_count });
        }
        pattern.resize(usize::from(weeks_count) * 7, ShiftType::Empty);
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.weeks_count = weeks_count;
        guard.state.pattern = pattern;
        guard.state.pattern_repeat = repeat;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_pattern_day(&self, index: u16, shift: ShiftType) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let len = guard.state.pattern.len();
        if usize::from(index) >= len {
            return Err(CoreError::InvalidPatternIndex {
                index,
                len: len as u16,
            });
        }
        guard.state.pattern[usize::from(index)] = shift;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_pattern_repeat(&self, repeat: bool) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.pattern_repeat = repeat;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_day_override(
        &self,
        date: LocalDate,
        shift: Option<ShiftType>,
    ) -> Result<(), CoreError> {
        date.to_naive()?;
        let ymd = date.format_ymd();
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        match shift {
            Some(s) => {
                guard.state.day_overrides.insert(ymd, s);
            }
            None => {
                guard.state.day_overrides.remove(&ymd);
            }
        }
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn add_exception(
        &self,
        id: String,
        start_date: LocalDate,
        end_date: LocalDate,
        kind: ExceptionKind,
        custom_label: Option<String>,
    ) -> Result<(), CoreError> {
        let s = start_date.to_naive()?;
        let e = end_date.to_naive()?;
        if e < s {
            return Err(CoreError::EndBeforeStart);
        }
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.exceptions.push(ShiftException {
            id,
            start_date,
            end_date,
            kind,
            custom_label,
        });
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn remove_exception(&self, id: String) -> Result<bool, CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let before = guard.state.exceptions.len();
        guard.state.exceptions.retain(|e| e.id != id);
        let removed = guard.state.exceptions.len() != before;
        if removed {
            persist_state_atomic(&self.paths, &guard.state)?;
        }
        Ok(removed)
    }

    pub fn set_region(&self, country: Country, region_code: String) -> Result<(), CoreError> {
        let clean = if region_code.is_empty() {
            country.default_region().to_string()
        } else if is_valid_region(country, &region_code) {
            region_code
        } else {
            return Err(CoreError::InvalidRegion {
                country: country.code().to_string(),
                region: region_code,
            });
        };
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.country = country;
        guard.state.region_code = clean;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn list_regions_for_country(&self, country: Country) -> Vec<RegionOption> {
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        localized_regions(country, &tr)
    }

    pub fn set_shift_alarm(
        &self,
        shift: ShiftType,
        enabled: bool,
        time: WallTime,
    ) -> Result<(), CoreError> {
        time.to_naive()?;
        if shift == ShiftType::Empty {
            return Ok(());
        }
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard
            .state
            .set_rule_for_shift(shift, ShiftAlarmRule { enabled, time });
        if enabled {
            let suffix = format!("-t{}", shift.to_v1_code());
            guard
                .state
                .suppressed_keys
                .retain(|k| !k.ends_with(&suffix));
        }
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_free_day_alarm(&self, mut config: FreeDayAlarmConfig) -> Result<(), CoreError> {
        config.time.to_naive()?;
        config.weekdays.retain(|&d| d <= 6);
        config.weekdays.sort_unstable();
        config.weekdays.dedup();

        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let enabled = config.enabled;
        guard.state.free_day_alarm = config;
        if enabled {
            guard
                .state
                .suppressed_keys
                .retain(|k| !k.starts_with("free-day-"));
        }
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_holiday_alarm(&self, config: HolidayAlarmConfig) -> Result<(), CoreError> {
        if let Some(t) = config.time {
            t.to_naive()?;
        }
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.holiday_alarm = config;
        if config.enabled {
            guard
                .state
                .suppressed_keys
                .retain(|k| !k.starts_with("holiday-"));
        }
        persist_state_atomic(&self.paths, &guard.state)
    }

    /// Stellt einen manuellen Wecker für ein einzelnes Datum (`selected_shift`: `None` / `Empty` -> `"custom-YYYY-MM-DD"`,
    /// `1..=4` -> `"shift-YYYY-MM-DD-tN"`). Prüft, ob die Weckzeit in der Zukunft liegt.
    pub fn set_manual_alarm(
        &self,
        date: LocalDate,
        time: WallTime,
        selected_shift: Option<ShiftType>,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<String, CoreError> {
        let nd = date.to_naive()?;
        let nt = time.to_naive()?;
        let tz = parse_tz(&tz_id)?;
        let resolved = resolve_wall_clock_to_utc_ms(nd, nt, tz);
        if resolved.utc_ms <= now_utc_ms {
            return Err(CoreError::AlarmInPast);
        }

        let ymd = date.format_ymd();
        let (key, label) = match selected_shift {
            Some(s) if s != ShiftType::Empty => (
                format!("shift-{ymd}-t{}", s.to_v1_code()),
                s.legacy_german_name().to_string(),
            ),
            _ => (format!("custom-{ymd}"), "Einzelwecker".to_string()),
        };

        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard
            .state
            .manual_alarms
            .retain(|m| !(m.date == date && m.alarm_key == key));
        guard.state.manual_alarms.push(ManualAlarm {
            alarm_key: key.clone(),
            date,
            time,
            label,
        });
        guard.state.suppressed_keys.retain(|k| k != &key);
        persist_state_atomic(&self.paths, &guard.state)?;
        Ok(key)
    }

    /// Löscht einen manuellen Wecker bzw. unterdrückt einen automatischen Schicht-/Frei-Wecker
    /// (inkl. zugehörigem Vorwecker `pre-<key>` und evtl. laufendem `#snooze`, exakt wie in v1.21).
    pub fn delete_or_suppress_alarm(&self, alarm_key: String) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let base_key = alarm_key
            .strip_suffix("#snooze")
            .unwrap_or(&alarm_key)
            .to_string();

        guard
            .state
            .manual_alarms
            .retain(|m| m.alarm_key != base_key);

        if guard
            .state
            .active_snooze
            .as_ref()
            .is_some_and(|s| s.snooze_key == alarm_key || s.source_key == base_key)
        {
            guard.state.active_snooze = None;
        }

        let mut add_suppressed = |k: String| {
            if !guard.state.suppressed_keys.contains(&k) {
                guard.state.suppressed_keys.push(k);
            }
        };

        if base_key.starts_with("shift-")
            || base_key.starts_with("pre-shift-")
            || base_key.starts_with("free-day-")
            || base_key.starts_with("holiday-")
        {
            add_suppressed(base_key.clone());
        }
        if base_key.starts_with("shift-") {
            add_suppressed(format!("pre-{base_key}"));
        }

        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_alarm_behavior(
        &self,
        mut behavior: AlarmBehavior,
        pre_alarm_minutes: u8,
        skip_holidays_for_shifts: bool,
    ) -> Result<(), CoreError> {
        if !ALLOWED_SNOOZE_MINUTES.contains(&behavior.snooze_minutes) {
            behavior.snooze_minutes = 5;
        }
        let clean_pre = if ALLOWED_PRE_ALARM_MINUTES.contains(&pre_alarm_minutes) {
            pre_alarm_minutes
        } else {
            0
        };
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.behavior = behavior;
        guard.state.pre_alarm_minutes = clean_pre;
        guard.state.skip_holidays_for_shifts = skip_holidays_for_shifts;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_appearance(
        &self,
        theme: ThemeMode,
        design: VisualDesign,
        wizard_done: bool,
    ) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.theme = theme;
        guard.state.design = design;
        guard.state.wizard_done = wizard_done;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn set_custom_ringtone(
        &self,
        uri: Option<String>,
        display_name: Option<String>,
    ) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.behavior.custom_ringtone_uri = uri.filter(|s| !s.trim().is_empty());
        guard.state.behavior.custom_ringtone_name = display_name.filter(|s| !s.trim().is_empty());
        persist_state_atomic(&self.paths, &guard.state)
    }

    /// Schaltet das Farbschema reihum (`System -> Light -> Dark -> System`) und gibt den neuen Modus zurück.
    pub fn cycle_theme(&self) -> Result<ThemeMode, CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let next = match guard.state.theme {
            ThemeMode::System => ThemeMode::Light,
            ThemeMode::Light => ThemeMode::Dark,
            ThemeMode::Dark => ThemeMode::System,
        };
        guard.state.theme = next;
        persist_state_atomic(&self.paths, &guard.state)?;
        Ok(next)
    }

    /// Schaltet das versteckte Design (`Classic <-> Anime`) um und liefert `(neues_design, toast_text)`.
    pub fn toggle_visual_design(&self) -> Result<String, CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let next = match guard.state.design {
            VisualDesign::Classic => VisualDesign::Anime,
            VisualDesign::Anime => VisualDesign::Classic,
        };
        guard.state.design = next;
        persist_state_atomic(&self.paths, &guard.state)?;
        let tr = guard.translator();
        let key = match next {
            VisualDesign::Anime => "design.anime_on",
            VisualDesign::Classic => "design.classic_on",
        };
        Ok(tr.t(key, &[]))
    }

    /// Schaltet den automatischen Wecker einer Schicht um und liefert direkt die lokalisierte Toast-Meldung.
    pub fn set_shift_auto_with_toast(
        &self,
        shift: ShiftType,
        enabled: bool,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<String, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        if let Some(mut rule) = guard.state.rule_for_shift(shift) {
            rule.enabled = enabled;
            guard.state.set_rule_for_shift(shift, rule);
            if enabled {
                let suffix = format!("-t{}", shift.to_v1_code());
                guard.state.suppressed_keys.retain(|k| !k.ends_with(&suffix));
            }
            persist_state_atomic(&self.paths, &guard.state)?;
        }
        let tr = guard.translator();
        Ok(ui_views::build_shift_toggle_toast(
            &guard.state,
            shift,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    /// Schaltet den automatischen Wecker für unbelegte Tage um und liefert direkt die lokalisierte Toast-Meldung.
    pub fn set_free_day_auto_with_toast(
        &self,
        enabled: bool,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<String, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.free_day_alarm.enabled = enabled;
        if enabled {
            guard
                .state
                .suppressed_keys
                .retain(|k| !k.starts_with("free-day-"));
        }
        persist_state_atomic(&self.paths, &guard.state)?;
        let tr = guard.translator();
        Ok(ui_views::build_free_day_toggle_toast(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    /// Schaltet den automatischen Feiertags-Wecker um und liefert direkt die lokalisierte Toast-Meldung.
    pub fn set_holiday_auto_with_toast(
        &self,
        enabled: bool,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<String, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.holiday_alarm.enabled = enabled;
        if enabled {
            guard
                .state
                .suppressed_keys
                .retain(|k| !k.starts_with("holiday-"));
        }
        persist_state_atomic(&self.paths, &guard.state)?;
        let tr = guard.translator();
        Ok(ui_views::build_holiday_toggle_toast(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    // ── Zustandslose ViewModels für die native Android-UI ──────────────────

    pub fn get_header_and_nav_view(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<HeaderAndNavView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(ui_views::build_header_and_nav(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    pub fn get_plan_tab_view(
        &self,
        year: i32,
        month: u8,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<PlanTabView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        ui_views::build_plan_tab_view(&guard.state, year, month, now_utc_ms, tz, &tr)
    }

    pub fn get_all_alarms_view(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<AllAlarmsView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(ui_views::build_all_alarms_view(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    pub fn get_day_sheet_view(
        &self,
        date: LocalDate,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<DaySheetView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        ui_views::build_day_sheet_view(&guard.state, date, now_utc_ms, tz, &tr)
    }

    pub fn get_wecker_tab_view(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<WeckerTabView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(ui_views::build_wecker_tab_view(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    pub fn get_schicht_tab_view(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<SchichtTabView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(ui_views::build_schicht_tab_view(
            &guard.state,
            guard.custom_lang.as_ref(),
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    pub fn get_wizard_initial_draft(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<WizardDraft, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        Ok(ui_views::create_initial_wizard_draft(
            &guard.state,
            now_utc_ms,
            tz,
        ))
    }

    pub fn apply_wizard_template(&self, draft: WizardDraft, template_id: String) -> WizardDraft {
        ui_views::apply_template_to_wizard_draft(draft, &template_id)
    }

    pub fn get_wizard_view(
        &self,
        draft: WizardDraft,
        step: u8,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<WizardView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(ui_views::build_wizard_view(
            &guard.state,
            &draft,
            step,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    pub fn commit_wizard_draft(&self, draft: WizardDraft) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        ui_views::commit_wizard_draft_to_state(&mut guard.state, &draft)?;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn mark_wizard_seen(&self) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        if !guard.state.wizard_done {
            guard.state.wizard_done = true;
            persist_state_atomic(&self.paths, &guard.state)?;
        }
        Ok(())
    }

    pub fn format_date(&self, template_key: String, date: LocalDate) -> String {
        let guard = self.inner.read().expect("RwLock vergiftet");
        guard.translator().format_local_date(&template_key, date)
    }

    pub fn reset_all(&self, now_utc_ms: i64, tz_id: String) -> Result<(), CoreError> {
        let tz = parse_tz(&tz_id)?;
        let today = LocalDate::from_naive(local_date_at(now_utc_ms, tz));
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let lang = guard.state.language_setting.clone();
        guard.state = AppState {
            migrated_from_v1: true,
            start_date: Some(today),
            language_setting: lang,
            wizard_done: true,
            ..AppState::default()
        };
        persist_state_atomic(&self.paths, &guard.state)
    }

    // ── Kalender, Tages-Info & Widget ──────────────────────────────────────

    pub fn get_month_calendar(
        &self,
        year: i32,
        month: u8,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<MonthCalendarView, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        build_month_calendar(&guard.state, year, month, now_utc_ms, tz, &tr)
    }

    pub fn get_day_info(&self, date: LocalDate) -> Result<DayScheduleInfo, CoreError> {
        let nd = date.to_naive()?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(evaluate_day(&guard.state, nd, &tr, None))
    }

    pub fn get_widget_summary(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<WidgetSummary, CoreError> {
        let tz = parse_tz(&tz_id)?;
        self.ensure_start_date(now_utc_ms, tz);
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(build_widget_summary(&guard.state, now_utc_ms, tz, &tr))
    }

    // ── Lokalisierung (i18n) ───────────────────────────────────────────────

    pub fn list_languages(&self) -> Vec<LanguageOption> {
        let guard = self.inner.read().expect("RwLock vergiftet");
        list_available_languages(guard.custom_lang.as_ref())
    }

    pub fn set_language_setting(&self, code: String) -> Result<(), CoreError> {
        if code != "auto" && code != "custom" && !is_valid_lang_code(&code) {
            return Err(CoreError::InvalidLanguageFile {
                detail: format!("Unzulässiger Sprachcode: {code}"),
            });
        }
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.language_setting = code;
        persist_state_atomic(&self.paths, &guard.state)
    }

    /// Prüft und importiert eine benutzerdefinierte Sprachdatei (`custom.json`) und aktiviert `"custom"`.
    /// Gibt den Anzeigenamen der importierten Sprache zurück.
    pub fn import_custom_language(&self, raw_json: String) -> Result<String, CoreError> {
        let table = LangTable::parse_json("custom", &raw_json)?;
        let display_name = table.display_name.clone();
        write_custom_language_atomic(&self.paths, &raw_json)?;

        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.custom_lang = Some(table);
        guard.state.language_setting = "custom".to_string();
        persist_state_atomic(&self.paths, &guard.state)?;
        Ok(display_name)
    }

    pub fn export_language_template(&self) -> Result<String, CoreError> {
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        export_language_template_json(&tr.effective_code, guard.custom_lang.as_ref())
    }

    pub fn translate(&self, key: String) -> String {
        let guard = self.inner.read().expect("RwLock vergiftet");
        guard.translator().t(&key, &[])
    }

    pub fn translate_plural(&self, key: String, count: i64) -> String {
        let guard = self.inner.read().expect("RwLock vergiftet");
        guard.translator().t_plural(&key, count, &[])
    }

    /// Liefert den aktuell aufgelösten Sprachcode (z. B. `"de"`, `"en"`, `"tr"`, `"ru"`, `"pl"`).
    pub fn effective_language_code(&self) -> String {
        let guard = self.inner.read().expect("RwLock vergiftet");
        guard.translator().base_lang
    }

    // ── GitHub-Release-Updater (`github`-Variante) ─────────────────────────

    pub fn set_auto_check_updates(&self, enabled: bool) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.auto_check_updates = enabled;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn should_auto_check_updates(&self, now_utc_ms: i64) -> bool {
        let guard = self.inner.read().expect("RwLock vergiftet");
        updater::should_run_auto_update_check(&guard.state, now_utc_ms)
    }

    pub fn record_update_check(&self, now_utc_ms: i64) -> Result<(), CoreError> {
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        guard.state.last_update_check_utc_ms = now_utc_ms;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn evaluate_github_release(
        &self,
        current_version: String,
        release_json: String,
    ) -> Result<Option<GithubUpdateInfo>, CoreError> {
        updater::evaluate_github_release_json(&current_version, &release_json)
    }

    // ── Profil-Backup (Format 2) & Kalender-Export (.ics) ──────────────────

    pub fn export_profile_json(&self, now_utc_ms: i64, tz_id: String) -> Result<String, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        backup_ics::export_profile_json(&guard.state, now_utc_ms, tz)
    }

    pub fn import_profile_json(
        &self,
        raw_json: String,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<(), CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let imported = backup_ics::import_profile_json(&guard.state, &raw_json, now_utc_ms, tz)?;
        guard.state = imported;
        persist_state_atomic(&self.paths, &guard.state)
    }

    pub fn export_ics_calendar(
        &self,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<IcsExportResult, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let guard = self.inner.read().expect("RwLock vergiftet");
        let tr = guard.translator();
        Ok(backup_ics::export_ics_calendar(
            &guard.state,
            now_utc_ms,
            tz,
            &tr,
        ))
    }

    // ── Einmalige v1.21-Datenmigration ─────────────────────────────────────

    #[allow(clippy::too_many_arguments)]
    pub fn migrate_from_v1(
        &self,
        legacy_app_state_json: Option<String>,
        legacy_alarm_store_json: Option<String>,
        legacy_alarm_options_json: Option<String>,
        legacy_language_setting: Option<String>,
        legacy_design_setting: Option<String>,
        legacy_ringtone_uri: Option<String>,
        legacy_ringtone_name: Option<String>,
        now_utc_ms: i64,
        tz_id: String,
    ) -> Result<MigrationReport, CoreError> {
        let tz = parse_tz(&tz_id)?;
        let mut guard = self.inner.write().expect("RwLock vergiftet");
        let report = migration::run_v1_migration(
            &mut guard.state,
            legacy_app_state_json.as_deref(),
            legacy_alarm_store_json.as_deref(),
            legacy_alarm_options_json.as_deref(),
            legacy_language_setting.as_deref(),
            legacy_design_setting.as_deref(),
            legacy_ringtone_uri.as_deref(),
            legacy_ringtone_name.as_deref(),
            now_utc_ms,
            tz,
        )?;
        if report.performed {
            guard.state.region_code =
                sanitize_region(guard.state.country, &guard.state.region_code);
            persist_state_atomic(&self.paths, &guard.state)?;
        }
        Ok(report)
    }
}

fn extract_ymd_from_key(key: &str) -> Option<&str> {
    let bytes = key.as_bytes();
    if bytes.len() < 10 {
        return None;
    }
    for i in 0..=(bytes.len() - 10) {
        let slice = &bytes[i..i + 10];
        if slice[4] == b'-'
            && slice[7] == b'-'
            && slice[0..4].iter().all(u8::is_ascii_digit)
            && slice[5..7].iter().all(u8::is_ascii_digit)
            && slice[8..10].iter().all(u8::is_ascii_digit)
        {
            return std::str::from_utf8(slice).ok();
        }
    }
    None
}

// ============================================================================
// Umfassende Unit-Tests (DST, Schaltjahr, Feiertage DE/AT/CH, i18n, Backup, Migration)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::holidays::holidays_for_year;
    use chrono::{Datelike, NaiveDate, NaiveTime};

    fn assert_holiday_list(country: Country, region: &str, year: i32, expected_csv: &str) {
        let got_map = holidays_for_year(year, country, region);
        let got_formatted: Vec<String> = got_map
            .into_iter()
            .map(|(dt, id)| format!("{:02}-{:02} {id}", dt.month(), dt.day()))
            .collect();
        let expected_formatted: Vec<String> = expected_csv
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect();
        assert_eq!(
            got_formatted, expected_formatted,
            "Feiertags-Abweichung für {:?}/{region} {year}",
            country
        );
    }

    #[test]
    fn dst_spring_forward_gap_advances_to_first_valid_instant() {
        let tz = parse_tz("Europe/Berlin").unwrap();
        // Sonntag, 28.03.2027: 02:00 MEZ -> 03:00 MESZ (+02:00). 02:30 existiert nicht!
        let date = NaiveDate::from_ymd_opt(2027, 3, 28).unwrap();
        let time = NaiveTime::from_hms_opt(2, 30, 0).unwrap();

        let resolved = resolve_wall_clock_to_utc_ms(date, time, tz);
        assert_eq!(
            resolved.dst_resolution,
            DstResolution::GapShifted {
                effective_time: WallTime::new(3, 0)
            }
        );
        let expected_utc = chrono::DateTime::parse_from_rfc3339("2027-03-28T01:00:00Z")
            .unwrap()
            .timestamp_millis();
        assert_eq!(resolved.utc_ms, expected_utc);
    }

    #[test]
    fn dst_autumn_fallback_ambiguous_picks_earliest_occurrence() {
        let tz = parse_tz("Europe/Berlin").unwrap();
        // Sonntag, 31.10.2027: 02:30 existiert zweimal (00:30 UTC in MESZ und 01:30 UTC in MEZ).
        let date = NaiveDate::from_ymd_opt(2027, 10, 31).unwrap();
        let time = NaiveTime::from_hms_opt(2, 30, 0).unwrap();

        let resolved = resolve_wall_clock_to_utc_ms(date, time, tz);
        assert_eq!(resolved.dst_resolution, DstResolution::AmbiguousEarliest);
        let expected_earliest_utc = chrono::DateTime::parse_from_rfc3339("2027-10-31T00:30:00Z")
            .unwrap()
            .timestamp_millis();
        assert_eq!(resolved.utc_ms, expected_earliest_utc);
    }

    #[test]
    fn timezone_change_recomputes_same_wall_clock_in_new_zone() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine.set_start_iso_week(2027, 1).unwrap(); // Mo 2027-01-04
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(6, 0))
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2027-01-04T00:00:00Z")
            .unwrap()
            .timestamp_millis();
        let berlin = engine
            .compute_next_alarm(now_ms, "Europe/Berlin".to_string())
            .unwrap()
            .unwrap();
        let tokyo = engine
            .compute_next_alarm(now_ms, "Asia/Tokyo".to_string())
            .unwrap()
            .unwrap();

        // In Tokyo (UTC+9) ist am 04.01. um 00:00 UTC bereits 09:00 Uhr morgens -> 06:00 am 04.01. ist vorbei,
        // nächster Wecker ist 05.01. 06:00 JST (2027-01-04T21:00:00Z).
        // In Berlin (UTC+1) ist es 01:00 Uhr nachts -> nächster Wecker ist 04.01. 06:00 MEZ (2027-01-04T05:00:00Z).
        assert_eq!(berlin.wall_date, LocalDate::new(2027, 1, 4));
        assert_eq!(tokyo.wall_date, LocalDate::new(2027, 1, 5));
        assert_eq!(berlin.wall_time, WallTime::new(6, 0));
        assert_eq!(tokyo.wall_time, WallTime::new(6, 0));
    }

    #[test]
    fn leap_year_and_ten_week_one_time_plan_end_date() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        // Schaltjahr 2028: Start Montag 21.02.2028, 10 Wochen Einmal-Plan (70 Tage -> Ende So 30.04.2028)
        engine
            .set_start_date(LocalDate::new(2028, 2, 21), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(10, vec![ShiftType::Early; 70], false)
            .unwrap();

        assert_eq!(
            engine.get_plan_end_date(),
            Some(LocalDate::new(2028, 4, 30))
        );
        // 30.04.2028 hat noch Frühschicht, 01.05.2028 ist nach Ende des Einmal-Plans -> Empty!
        assert_eq!(
            engine.get_day_info(LocalDate::new(2028, 4, 30)).unwrap().shift,
            ShiftType::Early
        );
        assert_eq!(
            engine.get_day_info(LocalDate::new(2028, 5, 1)).unwrap().shift,
            ShiftType::Empty
        );
    }

    #[test]
    fn holidays_de_at_ch_match_reference_specification_100_percent() {
        let at26 = "01-01 neujahr, 01-06 heilige_drei_koenige, 04-06 ostermontag, 05-01 staatsfeiertag, 05-14 himmelfahrt, 05-25 pfingstmontag, 06-04 fronleichnam, 08-15 mariae_himmelfahrt, 10-26 nationalfeiertag, 11-01 allerheiligen, 12-08 mariae_empfaengnis, 12-25 weihnachten, 12-26 stephanstag";
        let at27 = "01-01 neujahr, 01-06 heilige_drei_koenige, 03-29 ostermontag, 05-01 staatsfeiertag, 05-06 himmelfahrt, 05-17 pfingstmontag, 05-27 fronleichnam, 08-15 mariae_himmelfahrt, 10-26 nationalfeiertag, 11-01 allerheiligen, 12-08 mariae_empfaengnis, 12-25 weihnachten, 12-26 stephanstag";
        assert_holiday_list(Country::At, "W", 2026, at26);
        assert_holiday_list(Country::At, "T", 2027, at27);

        // Schweiz inkl. Spezialregeln (GL Näfelser Fahrt auf Gründonnerstag, GE Jeûne genevois, VD Bettagsmontag, AR/AI Stephanstag, NE Montagsregel)
        assert_holiday_list(Country::Ch, "ZH", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-01 tag_der_arbeit, 05-14 auffahrt, 05-25 pfingstmontag, 08-01 bundesfeier, 12-25 weihnachten, 12-26 stephanstag");
        assert_holiday_list(Country::Ch, "GE", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-14 auffahrt, 05-25 pfingstmontag, 08-01 bundesfeier, 09-10 jeune_genevois, 12-25 weihnachten, 12-31 restauration_ge");
        assert_holiday_list(Country::Ch, "VD", 2026, "01-01 neujahr, 01-02 berchtoldstag, 04-03 karfreitag, 04-06 ostermontag, 05-14 auffahrt, 05-25 pfingstmontag, 08-01 bundesfeier, 09-21 bettagsmontag, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "GL", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 04-09 naefelser_fahrt, 05-14 auffahrt, 05-25 pfingstmontag, 08-01 bundesfeier, 11-01 allerheiligen, 12-25 weihnachten, 12-26 stephanstag");
        assert_holiday_list(Country::Ch, "GL", 2023, "01-01 neujahr, 04-07 karfreitag, 04-10 ostermontag, 04-13 naefelser_fahrt, 05-18 auffahrt, 05-29 pfingstmontag, 08-01 bundesfeier, 11-01 allerheiligen, 12-25 weihnachten, 12-26 stephanstag");
        assert_holiday_list(Country::Ch, "AR", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-14 auffahrt, 05-25 pfingstmontag, 08-01 bundesfeier, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "AR", 2027, "01-01 neujahr, 03-26 karfreitag, 03-29 ostermontag, 05-06 auffahrt, 05-17 pfingstmontag, 08-01 bundesfeier, 12-25 weihnachten, 12-26 stephanstag");
        assert_holiday_list(Country::Ch, "AI", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-14 auffahrt, 05-25 pfingstmontag, 06-04 fronleichnam, 08-01 bundesfeier, 08-15 mariae_himmelfahrt, 09-22 mauritiustag, 11-01 allerheiligen, 12-08 mariae_empfaengnis, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "AI-OB", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-14 auffahrt, 05-25 pfingstmontag, 06-04 fronleichnam, 08-01 bundesfeier, 08-15 mariae_himmelfahrt, 11-01 allerheiligen, 12-08 mariae_empfaengnis, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "NE", 2026, "01-01 neujahr, 03-01 republik_ne, 04-03 karfreitag, 05-01 tag_der_arbeit, 05-14 auffahrt, 08-01 bundesfeier, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "NE", 2023, "01-01 neujahr, 01-02 berchtoldstag, 03-01 republik_ne, 04-07 karfreitag, 05-01 tag_der_arbeit, 05-18 auffahrt, 08-01 bundesfeier, 12-25 weihnachten");
        assert_holiday_list(Country::Ch, "NE", 2022, "01-01 neujahr, 03-01 republik_ne, 04-15 karfreitag, 05-01 tag_der_arbeit, 05-26 auffahrt, 08-01 bundesfeier, 12-25 weihnachten, 12-26 stephanstag");
        assert_holiday_list(Country::Ch, "NE-LL", 2027, "01-01 neujahr, 03-01 republik_ne, 03-26 karfreitag, 05-01 tag_der_arbeit, 05-06 auffahrt, 05-27 fronleichnam, 08-01 bundesfeier, 12-25 weihnachten");

        // Deutschland inkl. Buß- und Bettag in Sachsen
        assert_holiday_list(Country::De, "NW", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-01 tag_der_arbeit, 05-14 himmelfahrt, 05-25 pfingstmontag, 06-04 fronleichnam, 10-03 einheit, 11-01 allerheiligen, 12-25 weihnacht1, 12-26 weihnacht2");
        assert_holiday_list(Country::De, "SN", 2026, "01-01 neujahr, 04-03 karfreitag, 04-06 ostermontag, 05-01 tag_der_arbeit, 05-14 himmelfahrt, 05-25 pfingstmontag, 10-03 einheit, 10-31 reformationstag, 11-18 buss_und_bettag, 12-25 weihnacht1, 12-26 weihnacht2");
    }

    #[test]
    fn i18n_russian_polish_plurals_and_english_alarm_messages() {
        let engine = SchichtplanEngine::new_in_memory("en-US".to_string());
        engine
            .set_start_date(LocalDate::new(2026, 11, 9), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(5, 30))
            .unwrap();
        engine
            .set_alarm_behavior(AlarmBehavior::default(), 10, false)
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2026-11-09T01:00:00+01:00")
            .unwrap()
            .timestamp_millis();
        let alarms = engine
            .list_upcoming_alarms(now_ms, "Europe/Berlin".to_string(), 2)
            .unwrap();
        assert_eq!(alarms[0].message, "Pre-alarm: Early at 05:30 (9 Nov 2026)");
        assert_eq!(alarms[1].message, "Early (9 Nov 2026)");

        // Russische CLDR-Plurale (1 -> one, 3 -> few, 5 -> many, 21 -> one)
        engine.set_language_setting("ru".to_string()).unwrap();
        let p1 = engine.translate_plural("alarm.set_count".to_string(), 1);
        let p3 = engine.translate_plural("alarm.set_count".to_string(), 3);
        let p5 = engine.translate_plural("alarm.set_count".to_string(), 5);
        assert_ne!(p1, p3);
        assert_ne!(p3, p5);
    }

    #[test]
    fn atomic_persistence_profile_roundtrip_and_ics_export() {
        let tmp = tempfile::tempdir().unwrap();
        let dir_str = tmp.path().to_str().unwrap().to_string();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2026-11-09T08:00:00+01:00")
            .unwrap()
            .timestamp_millis();

        {
            let engine = SchichtplanEngine::open(dir_str.clone(), "en".to_string()).unwrap();
            engine
                .set_start_date(LocalDate::new(2026, 11, 9), StartMode::IsoWeek)
                .unwrap();
            engine
                .set_pattern(
                    2,
                    vec![
                        ShiftType::Early,
                        ShiftType::Early,
                        ShiftType::Early,
                        ShiftType::Early,
                        ShiftType::Early,
                        ShiftType::Free,
                        ShiftType::Free,
                        ShiftType::Late,
                        ShiftType::Late,
                        ShiftType::Late,
                        ShiftType::Late,
                        ShiftType::Late,
                        ShiftType::Free,
                        ShiftType::Free,
                    ],
                    true,
                )
                .unwrap();
            engine
                .set_shift_alarm(ShiftType::Early, true, WallTime::new(5, 30))
                .unwrap();

            let ics = engine
                .export_ics_calendar(now_ms, "Europe/Berlin".to_string())
                .unwrap();
            assert!(ics.event_count > 40);
            assert!(ics.ics_content.contains("SUMMARY:Early shift\r\n"));
            assert!(ics.ics_content.contains("X-WR-CALNAME:Shift plan\r\n"));

            let prof = engine
                .export_profile_json(now_ms, "Europe/Berlin".to_string())
                .unwrap();
            let engine2 = SchichtplanEngine::new_in_memory("de".to_string());
            engine2
                .import_profile_json(prof, now_ms, "Europe/Berlin".to_string())
                .unwrap();
            assert_eq!(engine2.get_state().weeks_count, 2);
            assert!(engine2.get_state().early_shift_alarm.enabled);
        }

        // Neu öffnen von Disk prüft die atomare JSON-Persistenz
        let reopened = SchichtplanEngine::open(dir_str, "de".to_string()).unwrap();
        assert_eq!(reopened.get_state().weeks_count, 2);
        assert!(reopened.get_state().early_shift_alarm.enabled);
    }

    #[test]
    fn v1_21_full_migration_rescues_snooze_orphans_and_cancels_legacy_alarms() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        let now_ms = 1_798_900_000_000_i64; // vor 2027-01-03

        let legacy_state = r#"{
            "startDate": "2026-12-21",
            "weeksCount": 2,
            "patternRepeat": true,
            "country": "CH",
            "bundesland": "AG-LM",
            "pattern": [2,2,2,2,2,1,1, 3,3,3,3,3,1,1],
            "exceptions": [{"id":"ex1","start":"2026-12-24","end":"2026-12-31","type":"Urlaub"}],
            "overrides": {"2027-01-02": 4},
            "alarmTimes": {"1":"07:00","2":"05:15","3":"12:45","4":"20:30"},
            "alarmEnabled": {"1":false,"2":true,"3":true,"4":false},
            "autoSchedule": {"1":false,"2":true,"3":true,"4":false,"free":false},
            "activeAlarms": [
                {"ds":"2027-01-03","alarmKey":"custom-2027-01-03","time":"09:30","shiftName":"Einzelwecker","auto":false}
            ],
            "suppressed": ["shift-2027-01-05-t3"],
            "preAlarmMin": 15,
            "wizardDone": true
        }"#;
        let legacy_store = r#"{
            "custom-2027-01-03": {"message":"Einzelwecker","millis":1798965000000,"rc":111,"y":2027,"mo":1,"d":3,"h":9,"mi":30},
            "custom-2027-01-06": {"message":"Verwaist","millis":1799224200000,"rc":222,"y":2027,"mo":1,"d":6,"h":9,"mi":30},
            "shift-2027-01-02-t4#snooze": {"message":"Nacht","millis":1798900300000,"rc":333}
        }"#;
        let legacy_opts = r#"{"snoozeMinutes":10,"risingVolume":true,"vibrateOnly":false}"#;

        let rep = engine
            .migrate_from_v1(
                Some(legacy_state.to_string()),
                Some(legacy_store.to_string()),
                Some(legacy_opts.to_string()),
                Some("tr".to_string()),
                Some("anime".to_string()),
                Some("content://media/external/audio/media/42".to_string()),
                Some("MeinWeckton.ogg".to_string()),
                now_ms,
                "Europe/Berlin".to_string(),
            )
            .unwrap();

        assert!(rep.performed);
        assert_eq!(rep.migrated_manual_alarms, 2); // 1 aus app_state + 1 verwaister aus alarm_store
        assert!(rep.rescued_active_snooze);
        assert_eq!(rep.legacy_request_codes_to_cancel, vec![111, 222, 333]);

        let st = engine.get_state();
        assert_eq!(st.country, Country::Ch);
        assert_eq!(st.region_code, "AG-LM");
        assert_eq!(st.behavior.snooze_minutes, 10);
        assert!(st.behavior.rising_volume);
        assert_eq!(st.language_setting, "tr");
        assert_eq!(st.design, VisualDesign::Anime);
        assert_eq!(
            st.behavior.custom_ringtone_name.as_deref(),
            Some("MeinWeckton.ogg")
        );

        // Nächster Wecker muss sofort der gerettete Snooze sein!
        let next = engine
            .compute_next_alarm(now_ms, "Europe/Berlin".to_string())
            .unwrap()
            .unwrap();
        assert_eq!(next.alarm_key, "shift-2027-01-02-t4#snooze");
        assert_eq!(next.kind, AlarmTriggerKind::Snooze);
    }

    #[test]
    fn suppress_shift_alarm_also_suppresses_pre_alarm_and_reeanbling_clears_suppression() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine
            .set_start_date(LocalDate::new(2027, 1, 4), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(6, 0))
            .unwrap();
        engine
            .set_alarm_behavior(AlarmBehavior::default(), 15, false)
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2027-01-04T01:00:00+01:00")
            .unwrap()
            .timestamp_millis();

        // Vor dem Löschen ist der Vorwecker am 04.01. um 05:45 der nächste Wecker
        let first = engine
            .compute_next_alarm(now_ms, "Europe/Berlin".to_string())
            .unwrap()
            .unwrap();
        assert_eq!(first.alarm_key, "pre-shift-2027-01-04-t2");

        // Hauptwecker vom 04.01. löschen -> muss Hauptwecker UND Vorwecker vom 04.01. unterdrücken!
        engine
            .delete_or_suppress_alarm("shift-2027-01-04-t2".to_string())
            .unwrap();
        let after_del = engine
            .compute_next_alarm(now_ms, "Europe/Berlin".to_string())
            .unwrap()
            .unwrap();
        assert_eq!(after_del.alarm_key, "pre-shift-2027-01-05-t2");

        // Schalter für Frühschicht erneut aktivieren -> hebt Unterdrückung wieder auf
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(6, 0))
            .unwrap();
        let restored = engine
            .compute_next_alarm(now_ms, "Europe/Berlin".to_string())
            .unwrap()
            .unwrap();
        assert_eq!(restored.alarm_key, "pre-shift-2027-01-04-t2");
    }

    #[test]
    fn snooze_and_acknowledge_lifecycle_cleans_up_and_advances_to_next_shift() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine
            .set_start_date(LocalDate::new(2027, 1, 4), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(6, 0))
            .unwrap();

        let fire_ms = chrono::DateTime::parse_from_rfc3339("2027-01-04T06:00:00+01:00")
            .unwrap()
            .timestamp_millis();

        // Wecker feuert um 06:00 -> Nutzer drückt Schlummern (Standard 5 Min -> 06:05)
        let snoozed = engine
            .schedule_snooze(
                "shift-2027-01-04-t2".to_string(),
                "Früh (04.01.2027)".to_string(),
                fire_ms,
                "Europe/Berlin".to_string(),
            )
            .unwrap();
        assert_eq!(snoozed.alarm_key, "shift-2027-01-04-t2#snooze");
        assert_eq!(snoozed.trigger_utc_ms, fire_ms + 5 * 60_000);

        // Um 06:05 feuert der Snooze -> AlarmReceiver ruft acknowledge_alarm_fired
        let next = engine
            .acknowledge_alarm_fired(
                "shift-2027-01-04-t2#snooze".to_string(),
                fire_ms + 5 * 60_000,
                "Europe/Berlin".to_string(),
            )
            .unwrap()
            .unwrap();
        assert!(engine.get_state().active_snooze.is_none());
        assert_eq!(next.alarm_key, "shift-2027-01-05-t2");
    }

    #[test]
    fn custom_language_import_validates_and_sanitizes_xss() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        let custom_json = r#"{
            "_meta": {"code": "ru", "name": "Тест", "version": 1},
            "shift.2": "Утро",
            "next.label": "<img src=x onerror=alert(1)><b>{when}</b>"
        }"#;
        let name = engine
            .import_custom_language(custom_json.to_string())
            .unwrap();
        assert_eq!(name, "Тест");
        assert_eq!(engine.translate("shift.2".to_string()), "Утро");
        // Fehlender Schlüssel fällt sauber auf Englisch zurück
        assert_eq!(engine.translate("nav.wecker".to_string()), "Alarms");

        let safe = crate::i18n::sanitize_bold_only("<img src=x><b>Hallo</b><script>x</script>");
        assert_eq!(
            safe,
            "&lt;img src=x&gt;<b>Hallo</b>&lt;script&gt;x&lt;/script&gt;"
        );
    }

    #[test]
    fn non_hour_dst_zone_lord_howe_30_minute_gap_handled() {
        // Australia/Lord_Howe hat eine 30-Minuten-Sommerzeitverschiebung (02:00 -> 02:30)!
        let tz = parse_tz("Australia/Lord_Howe").unwrap();
        // Erster Sonntag im Oktober 2027: 03.10.2027, 02:00 -> 02:30
        let date = NaiveDate::from_ymd_opt(2027, 10, 3).unwrap();
        let time = NaiveTime::from_hms_opt(2, 15, 0).unwrap();
        let resolved = resolve_wall_clock_to_utc_ms(date, time, tz);
        assert_eq!(
            resolved.dst_resolution,
            DstResolution::GapShifted {
                effective_time: WallTime::new(2, 30)
            }
        );
    }

    #[test]
    fn fresh_install_skipped_wizard_heals_missing_start_date_and_schedules_alarms() {
        let tmp = tempfile::tempdir().unwrap();
        let dir_str = tmp.path().to_str().unwrap().to_string();
        let now_ms = chrono::DateTime::parse_from_rfc3339("2026-12-22T19:00:00+01:00")
            .unwrap()
            .timestamp_millis();

        // 1. Neuinstallation ohne v1-Altdaten + Assistent übersprungen
        let engine = SchichtplanEngine::open(dir_str.clone(), "de".to_string()).unwrap();
        engine
            .migrate_from_v1(
                None,
                None,
                None,
                None,
                None,
                None,
                None,
                now_ms,
                "Europe/Berlin".to_string(),
            )
            .unwrap();
        engine.mark_wizard_seen().unwrap();
        // Startdatum muss auf Montag der aktuellen Woche (21.12.2026) gesetzt sein!
        assert_eq!(engine.get_state().start_date, Some(LocalDate::new(2026, 12, 21)));

        // 2. Selbstheilung eines bereits bestehenden v2.0.0-Zustands mit `start_date: None`:
        let broken = SchichtplanEngine::new_in_memory("de".to_string());
        assert_eq!(broken.get_state().start_date, None);
        broken
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        broken
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(5, 30))
            .unwrap();

        let next = broken
            .compute_next_alarm(now_ms, "GMT+01:00".to_string())
            .unwrap()
            .expect("Wecker muss trotz zuvor fehlendem start_date und GMT+01:00-Offset geplant werden");
        assert_eq!(broken.get_state().start_date, Some(LocalDate::new(2026, 12, 21)));
        assert_eq!(next.alarm_key, "shift-2026-12-23-t2");
        assert_eq!(next.wall_date, LocalDate::new(2026, 12, 23));
        assert_eq!(next.wall_time, WallTime::new(5, 30));
    }

    #[test]
    fn holiday_alarm_overrides_shift_pre_and_free_alarms_including_silent_no_time_mode() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        // Start Montag 28.12.2026 -> 01.01.2027 (Freitag) ist Neujahr (DE/NW)
        engine
            .set_start_date(LocalDate::new(2026, 12, 28), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(5, 30))
            .unwrap();
        // Vorwecker aktiv (15 Min vorher -> 05:15) und skip_holidays_for_shifts = false
        engine
            .set_alarm_behavior(AlarmBehavior::default(), 15, false)
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2027-01-01T00:30:00+01:00")
            .unwrap()
            .timestamp_millis();
        let tz = "Europe/Berlin".to_string();

        // 1. Feiertags-Wecker AUS -> normaler Vorwecker + Frühschicht-Wecker am 01.01.2027
        let alarms_off = engine.list_upcoming_alarms(now_ms, tz.clone(), 2).unwrap();
        assert_eq!(alarms_off[0].alarm_key, "pre-shift-2027-01-01-t2");
        assert_eq!(alarms_off[1].alarm_key, "shift-2027-01-01-t2");

        // 2. Feiertags-Wecker AN, aber OHNE Uhrzeit (time = None):
        //    -> Schichtwecker + Vorwecker am 01.01.2027 sind deaktiviert, gar kein Wecker am 01.01.!
        //    -> Nächster Wecker springt direkt auf den 02.01.2027 (normaler Arbeitstag).
        let toast_silent = engine
            .set_holiday_auto_with_toast(true, now_ms, tz.clone())
            .unwrap();
        assert!(toast_silent.contains("kein Wecker"));
        let alarms_silent = engine.list_upcoming_alarms(now_ms, tz.clone(), 2).unwrap();
        assert!(
            alarms_silent
                .iter()
                .all(|a| a.wall_date != LocalDate::new(2027, 1, 1)),
            "Am Feiertag darf bei aktivem Feiertags-Wecker ohne Zeit kein Wecker klingeln"
        );
        assert_eq!(alarms_silent[0].alarm_key, "pre-shift-2027-01-02-t2");

        let vm_silent = engine.get_wecker_tab_view(now_ms, tz.clone()).unwrap();
        assert!(vm_silent.holiday_alarm.enabled);
        assert_eq!(vm_silent.holiday_alarm.time, None);
        assert_eq!(vm_silent.holiday_alarm.time_text, "Keine Zeit");
        assert_eq!(
            vm_silent.holiday_alarm.status_text,
            "An – kein Wecker an Feiertagen"
        );

        // 3. Feiertags-Wecker AN + Uhrzeit 09:30, gleichzeitig skip_holidays_for_shifts = true:
        //    -> Feiertags-Wecker hat Vorrang, Schicht- & Vorwecker bleiben aus, nur 09:30 Neujahr klingelt.
        engine
            .set_alarm_behavior(AlarmBehavior::default(), 15, true)
            .unwrap();
        engine
            .set_holiday_alarm(HolidayAlarmConfig {
                enabled: true,
                time: Some(WallTime::new(9, 30)),
            })
            .unwrap();
        let alarms_hol = engine.list_upcoming_alarms(now_ms, tz.clone(), 2).unwrap();
        let jan1: Vec<_> = alarms_hol
            .iter()
            .filter(|a| a.wall_date == LocalDate::new(2027, 1, 1))
            .collect();
        assert_eq!(jan1.len(), 1);
        assert_eq!(jan1[0].alarm_key, "holiday-2027-01-01");
        assert_eq!(jan1[0].wall_time, WallTime::new(9, 30));
        assert_eq!(jan1[0].kind, AlarmTriggerKind::Holiday);
        assert_eq!(jan1[0].display_name, "Neujahr");

        // 4. Einzelnen Feiertags-Wecker unterdrücken -> am 01.01. kein Wecker, nächster ist 02.01.
        engine
            .delete_or_suppress_alarm("holiday-2027-01-01".to_string())
            .unwrap();
        let after_sup = engine.compute_next_alarm(now_ms, tz.clone()).unwrap().unwrap();
        assert_eq!(after_sup.wall_date, LocalDate::new(2027, 1, 2));

        // 5. Erneut aktivieren hebt Unterdrückung wieder auf
        engine
            .set_holiday_auto_with_toast(true, now_ms, tz.clone())
            .unwrap();
        let restored = engine.compute_next_alarm(now_ms, tz.clone()).unwrap().unwrap();
        assert_eq!(restored.alarm_key, "holiday-2027-01-01");

        // 6. Profil-Export & -Import übernimmt holiday_alarm vollständig (mit Zeit & ohne Zeit)
        let exported = engine.export_profile_json(now_ms, tz.clone()).unwrap();
        let engine2 = SchichtplanEngine::new_in_memory("de".to_string());
        engine2
            .import_profile_json(exported, now_ms, tz.clone())
            .unwrap();
        assert_eq!(
            engine2.get_state().holiday_alarm,
            HolidayAlarmConfig {
                enabled: true,
                time: Some(WallTime::new(9, 30)),
            }
        );

        // 7. Ausnahme (Urlaub) am Feiertag unterdrückt auch den Feiertags-Wecker
        engine
            .add_exception(
                "vac-ny".to_string(),
                LocalDate::new(2027, 1, 1),
                LocalDate::new(2027, 1, 1),
                ExceptionKind::Vacation,
                None,
            )
            .unwrap();
        let next_after_vac = engine.compute_next_alarm(now_ms, tz).unwrap().unwrap();
        assert_eq!(next_after_vac.wall_date, LocalDate::new(2027, 1, 2));
    }

    #[test]
    fn legacy_v2_state_json_without_holiday_alarm_deserializes_with_default() {
        let state = AppState::default();
        let mut val = serde_json::to_value(&state).unwrap();
        val.as_object_mut().unwrap().remove("holiday_alarm");
        let raw = serde_json::to_string(&val).unwrap();
        let parsed: AppState = serde_json::from_str(&raw).unwrap();
        assert_eq!(
            parsed.holiday_alarm,
            HolidayAlarmConfig {
                enabled: false,
                time: None,
            }
        );
    }

    #[test]
    fn dst_gap_shifted_time_is_displayed_consistently_in_banner_and_alarm_lists() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine
            .set_start_date(LocalDate::new(2027, 3, 22), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(2, 30))
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2027-03-28T00:00:00Z")
            .unwrap()
            .timestamp_millis();
        let tz = "Europe/Berlin".to_string();

        let plan_vm = engine.get_plan_tab_view(2027, 3, now_ms, tz.clone()).unwrap();
        assert!(plan_vm.next_alarm_classic_html.contains("03:00"));
        assert_eq!(plan_vm.preview_alarms[0].time_text, "03:00");

        let all_vm = engine.get_all_alarms_view(now_ms, tz).unwrap();
        assert_eq!(all_vm.groups[0].items[0].time_text, "03:00");
    }

    #[test]
    fn acknowledge_alarm_preserves_recent_day_overrides_and_prunes_ancient_ones() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine
            .set_start_date(LocalDate::new(2027, 1, 4), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Early; 7], true)
            .unwrap();
        engine
            .set_shift_alarm(ShiftType::Early, true, WallTime::new(6, 0))
            .unwrap();

        // Gestriger Tausch im selben Monat + über 2 Jahre alter Tausch
        engine
            .set_day_override(LocalDate::new(2027, 1, 14), Some(ShiftType::Late))
            .unwrap();
        engine
            .set_day_override(LocalDate::new(2024, 5, 10), Some(ShiftType::Night))
            .unwrap();

        let fire_ms = chrono::DateTime::parse_from_rfc3339("2027-01-15T06:00:00+01:00")
            .unwrap()
            .timestamp_millis();
        engine
            .acknowledge_alarm_fired(
                "shift-2027-01-15-t2".to_string(),
                fire_ms,
                "Europe/Berlin".to_string(),
            )
            .unwrap();

        let ovs = engine.get_state().day_overrides;
        assert_eq!(ovs.get("2027-01-14"), Some(&ShiftType::Late));
        assert!(!ovs.contains_key("2024-05-10"));
    }

    #[test]
    fn manual_custom_alarm_supersedes_auto_holiday_and_free_day_alarm_on_same_date() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        engine
            .set_start_date(LocalDate::new(2026, 12, 28), StartMode::IsoWeek)
            .unwrap();
        engine
            .set_pattern(1, vec![ShiftType::Empty; 7], true)
            .unwrap();

        let now_ms = chrono::DateTime::parse_from_rfc3339("2027-01-01T00:30:00+01:00")
            .unwrap()
            .timestamp_millis();
        let tz = "Europe/Berlin".to_string();

        // Zuerst Einzelwecker am Feiertag (01.01.) und freien Tag (04.01.) stellen, danach Auto-Wecker aktivieren
        engine
            .set_manual_alarm(
                LocalDate::new(2027, 1, 1),
                WallTime::new(10, 0),
                None,
                now_ms,
                tz.clone(),
            )
            .unwrap();
        engine
            .set_manual_alarm(
                LocalDate::new(2027, 1, 4),
                WallTime::new(8, 30),
                None,
                now_ms,
                tz.clone(),
            )
            .unwrap();

        engine
            .set_holiday_alarm(HolidayAlarmConfig {
                enabled: true,
                time: Some(WallTime::new(9, 0)),
            })
            .unwrap();
        engine
            .set_free_day_alarm(FreeDayAlarmConfig {
                enabled: true,
                time: WallTime::new(7, 0),
                weekdays: vec![0, 1, 2, 3, 4],
            })
            .unwrap();

        let alarms = engine.list_upcoming_alarms(now_ms, tz, 5).unwrap();
        let jan1: Vec<_> = alarms
            .iter()
            .filter(|a| a.wall_date == LocalDate::new(2027, 1, 1))
            .collect();
        let jan4: Vec<_> = alarms
            .iter()
            .filter(|a| a.wall_date == LocalDate::new(2027, 1, 4))
            .collect();
        assert_eq!(jan1.len(), 1);
        assert_eq!(jan1[0].alarm_key, "custom-2027-01-01");
        assert_eq!(jan4.len(), 1);
        assert_eq!(jan4[0].alarm_key, "custom-2027-01-04");
    }

    #[test]
    fn github_updater_evaluates_versions_hashes_urls_and_cooldown() {
        let engine = SchichtplanEngine::new_in_memory("de".to_string());
        let sha = "a3f0c81294b76e5d1029384756abcdef0123456789abcdef0123456789abcdef";
        let release_json = format!(
            r#"{{
                "tag_name": "v2.2.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/Gamecard/schichtplan-wecker/releases/tag/v2.2.0",
                "body": "- Fix Sperrbildschirm\r\n- GitHub-Updater",
                "assets": [
                    {{
                        "name": "Schichtwecker-2.2.0.apk",
                        "size": 3145728,
                        "digest": "sha256:{sha}",
                        "browser_download_url": "https://github.com/Gamecard/schichtplan-wecker/releases/download/v2.2.0/Schichtwecker-2.2.0.apk"
                    }}
                ]
            }}"#
        );

        let info = engine
            .evaluate_github_release("2.1.1".to_string(), release_json.clone())
            .unwrap()
            .expect("v2.2.0 muss als neuer als 2.1.1 erkannt werden");
        assert_eq!(info.version_name, "2.2.0");
        assert_eq!(info.asset_name, "Schichtwecker-2.2.0.apk");
        assert_eq!(info.asset_size_bytes, 3_145_728);
        assert_eq!(info.sha256_hex.as_deref(), Some(sha));
        assert_eq!(info.release_notes, "- Fix Sperrbildschirm\n- GitHub-Updater");

        // Gleiche oder neuere installierte Version -> None
        assert!(
            engine
                .evaluate_github_release("2.2.0".to_string(), release_json.clone())
                .unwrap()
                .is_none()
        );
        assert!(
            engine
                .evaluate_github_release("2.3.0".to_string(), release_json)
                .unwrap()
                .is_none()
        );

        // Fremde oder unverschlüsselte Download-Domain muss abgewiesen werden
        let untrusted = r#"{
            "tag_name": "v9.9.9",
            "draft": false,
            "prerelease": false,
            "assets": [{
                "name": "Schichtwecker-9.9.9.apk",
                "size": 1000,
                "browser_download_url": "https://evil.example.com/Schichtwecker-9.9.9.apk"
            }]
        }"#;
        assert!(
            engine
                .evaluate_github_release("2.1.1".to_string(), untrusted.to_string())
                .unwrap()
                .is_none()
        );

        // 24h-Auto-Check-Intervall & Schalter
        let t0 = 1_800_000_000_000_i64;
        assert!(engine.should_auto_check_updates(t0));
        engine.record_update_check(t0).unwrap();
        assert!(!engine.should_auto_check_updates(t0 + 3_600_000));
        assert!(engine.should_auto_check_updates(t0 + 24 * 3_600_000));
        engine.set_auto_check_updates(false).unwrap();
        assert!(!engine.should_auto_check_updates(t0 + 48 * 3_600_000));
    }
}
