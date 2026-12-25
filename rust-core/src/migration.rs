//! Verlustfreie, idempotente Einmal-Migration von `schichtplan-wecker` v1.x (bis v1.21) auf v2.0.
//!
//! Berücksichtigt alle fünf bisherigen Persistenzquellen:
//! 1. `app_state` (JSON des WebView-Zustands `S`)
//! 2. `alarm_store` (Device-Protected JSON aller gesetzten Android-Wecker inkl. `#snooze` & `requestCode`s)
//! 3. `alarm_options` (`snoozeMinutes`, `risingVolume`, `vibrateOnly`)
//! 4. `ui_prefs` (`language`, `design`)
//! 5. `schichtplan_prefs` (`ringtone_uri`, `ringtone_name`, `use_custom_ringtone`)

use std::collections::BTreeSet;

use chrono_tz::Tz;

use crate::holidays::{is_valid_region, sanitize_region};
use crate::model::{
    ALLOWED_PRE_ALARM_MINUTES, ALLOWED_SNOOZE_MINUTES, ActiveSnooze, AppState, CoreError, Country,
    ExceptionKind, LocalDate, MAX_WEEKS, ManualAlarm, MigrationReport, ShiftAlarmRule,
    ShiftException, ShiftType, StartMode, ThemeMode, VisualDesign, WallTime,
};
use crate::time_tz::resolve_wall_clock_to_utc_ms;

/// Übernimmt ein v1-Zustands-JSON-Objekt (`S` aus `app_state` oder `profile.data`) in `target`.
pub fn apply_v1_state_object(
    target: &mut AppState,
    v: &serde_json::Value,
    future_check: Option<(i64, Tz)>,
) -> (u32, u32, u32, u32) {
    let mut pattern_days = 0_u32;
    let mut ex_count = 0_u32;
    let mut ov_count = 0_u32;
    let mut manual_count = 0_u32;

    if let Some(sd) = v.get("startDate").and_then(|x| x.as_str()) {
        if sd.is_empty() {
            target.start_date = None;
        } else if let Ok(parsed) = LocalDate::parse_ymd(sd) {
            target.start_date = Some(parsed);
        }
    }
    if let Some(wc) = v.get("weeksCount").and_then(|x| x.as_f64()) {
        let rounded = (wc.round() as i64).clamp(1, i64::from(MAX_WEEKS)) as u8;
        target.weeks_count = rounded;
    }
    if let Some(rep) = v.get("patternRepeat").and_then(|x| x.as_bool()) {
        target.pattern_repeat = rep;
    }

    let country = Country::from_code_or_default(v.get("country").and_then(|x| x.as_str()));
    target.country = country;
    if let Some(bl) = v.get("bundesland").and_then(|x| x.as_str())
        && is_valid_region(country, bl)
    {
        target.region_code = bl.to_string();
    } else {
        target.region_code = sanitize_region(country, &target.region_code);
    }

    if let Some(pat) = v.get("pattern").and_then(|x| x.as_array()) {
        let mut mapped: Vec<ShiftType> = pat
            .iter()
            .map(|n| {
                let code = n
                    .as_u64()
                    .filter(|&c| c <= 4)
                    .map(|c| c as u8)
                    .unwrap_or(0);
                ShiftType::from_v1_code(code)
            })
            .collect();
        mapped.resize(usize::from(target.weeks_count) * 7, ShiftType::Empty);
        pattern_days = mapped.len() as u32;
        target.pattern = mapped;
    } else {
        target
            .pattern
            .resize(usize::from(target.weeks_count) * 7, ShiftType::Empty);
    }

    if let Some(exs) = v.get("exceptions").and_then(|x| x.as_array()) {
        target.exceptions.clear();
        for (idx, ex) in exs.iter().enumerate() {
            let start = ex
                .get("start")
                .and_then(|x| x.as_str())
                .and_then(|s| LocalDate::parse_ymd(s).ok());
            let end = ex
                .get("end")
                .and_then(|x| x.as_str())
                .and_then(|s| LocalDate::parse_ymd(s).ok());
            let raw_type = ex.get("type").and_then(|x| x.as_str());
            if let (Some(start_date), Some(end_date), Some(rt)) = (start, end, raw_type)
                && end_date >= start_date
            {
                let id = ex
                    .get("id")
                    .and_then(|x| x.as_str())
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .unwrap_or_else(|| format!("ex-{idx}"));
                let (kind, custom_label) = ExceptionKind::from_legacy_type(rt);
                target.exceptions.push(ShiftException {
                    id,
                    start_date,
                    end_date,
                    kind,
                    custom_label,
                });
                ex_count += 1;
            }
        }
    }

    if let Some(ovs) = v.get("overrides").and_then(|x| x.as_object()) {
        target.day_overrides.clear();
        for (ymd, val) in ovs {
            if LocalDate::parse_ymd(ymd).is_ok()
                && let Some(code) = val.as_u64()
                && code <= 4
            {
                target
                    .day_overrides
                    .insert(ymd.clone(), ShiftType::from_v1_code(code as u8));
                ov_count += 1;
            }
        }
    }

    // Weckzeiten laden (mit Fallback auf Standardzeiten wie in applyState von v1.21)
    let defaults = AppState::default();
    if let Some(times) = v.get("alarmTimes").and_then(|x| x.as_object()) {
        for (idx_str, shift, def_time) in [
            ("1", ShiftType::Free, defaults.free_shift_alarm.time),
            ("2", ShiftType::Early, defaults.early_shift_alarm.time),
            ("3", ShiftType::Late, defaults.late_shift_alarm.time),
            ("4", ShiftType::Night, defaults.night_shift_alarm.time),
        ] {
            if let Some(raw_t) = times.get(idx_str).and_then(|x| x.as_str()) {
                let parsed = WallTime::parse_hhmm(raw_t).unwrap_or(def_time);
                let mut rule = target.rule_for_shift(shift).unwrap();
                rule.time = parsed;
                target.set_rule_for_shift(shift, rule);
            }
        }
    }

    if let Some(fa) = v.get("freeAlarm").and_then(|x| x.as_object()) {
        if let Some(en) = fa.get("enabled").and_then(|x| x.as_bool()) {
            target.free_day_alarm.enabled = en;
        }
        if let Some(raw_t) = fa.get("time").and_then(|x| x.as_str())
            && let Ok(wt) = WallTime::parse_hhmm(raw_t)
        {
            target.free_day_alarm.time = wt;
        }
        if let Some(days) = fa.get("days").and_then(|x| x.as_array()) {
            target.free_day_alarm.weekdays = days
                .iter()
                .filter_map(|d| d.as_u64().filter(|&n| n <= 6).map(|n| n as u8))
                .collect();
        }
    }

    if let Some(ha) = v.get("holidayAlarm").and_then(|x| x.as_object()) {
        if let Some(en) = ha.get("enabled").and_then(|x| x.as_bool()) {
            target.holiday_alarm.enabled = en;
        }
        if let Some(time_val) = ha.get("time") {
            target.holiday_alarm.time = time_val
                .as_str()
                .and_then(|s| WallTime::parse_hhmm(s).ok());
        }
    }

    // activeAlarms normalisieren (Array oder ganz altes Objekt-Format) & normalizeAutoFlags anwenden
    let mut raw_active_alarms: Vec<(LocalDate, String, WallTime, String, Option<bool>)> = Vec::new();
    if let Some(aa_val) = v.get("activeAlarms") {
        if let Some(arr) = aa_val.as_array() {
            for item in arr {
                if let (Some(ds), Some(key), Some(tm)) = (
                    item.get("ds")
                        .and_then(|x| x.as_str())
                        .and_then(|s| LocalDate::parse_ymd(s).ok()),
                    item.get("alarmKey").and_then(|x| x.as_str()),
                    item.get("time")
                        .and_then(|x| x.as_str())
                        .and_then(|s| WallTime::parse_hhmm(s).ok()),
                ) {
                    let name = item
                        .get("shiftName")
                        .and_then(|x| x.as_str())
                        .unwrap_or("Wecker")
                        .to_string();
                    let auto_opt = item.get("auto").and_then(|x| x.as_bool());
                    raw_active_alarms.push((ds, key.to_string(), tm, name, auto_opt));
                }
            }
        } else if let Some(obj) = aa_val.as_object() {
            for (ds_str, info) in obj {
                if let (Ok(ds), Some(key), Some(tm)) = (
                    LocalDate::parse_ymd(ds_str),
                    info.get("alarmKey").and_then(|x| x.as_str()),
                    info.get("time")
                        .and_then(|x| x.as_str())
                        .and_then(|s| WallTime::parse_hhmm(s).ok()),
                ) {
                    let name = info
                        .get("shiftName")
                        .and_then(|x| x.as_str())
                        .unwrap_or("Wecker")
                        .to_string();
                    raw_active_alarms.push((ds, key.to_string(), tm, name, None));
                }
            }
        }
    }

    let is_future_alarm = |d: LocalDate, t: WallTime| -> bool {
        match (future_check, d.to_naive(), t.to_naive()) {
            (Some((now_ms, tz)), Ok(nd), Ok(nt)) => {
                resolve_wall_clock_to_utc_ms(nd, nt, tz).utc_ms > now_ms
            }
            _ => true,
        }
    };

    let guess_auto = |key: &str, tm: WallTime, st: &AppState| -> bool {
        for shift in [
            ShiftType::Free,
            ShiftType::Early,
            ShiftType::Late,
            ShiftType::Night,
        ] {
            let suffix = format!("-t{}", shift.to_v1_code());
            if key.starts_with("shift-")
                && key.ends_with(&suffix)
                && st.rule_for_shift(shift).map(|r| r.time) == Some(tm)
            {
                return true;
            }
        }
        key.starts_with("free-day-") && st.free_day_alarm.time == tm
    };

    let alarm_enabled_obj = v.get("alarmEnabled").and_then(|x| x.as_object());
    let auto_sched_obj = v.get("autoSchedule").and_then(|x| x.as_object());

    for (idx_str, shift) in [
        ("1", ShiftType::Free),
        ("2", ShiftType::Early),
        ("3", ShiftType::Late),
        ("4", ShiftType::Night),
    ] {
        let cur_rule = target.rule_for_shift(shift).unwrap();
        let en = alarm_enabled_obj
            .and_then(|m| m.get(idx_str))
            .and_then(|x| x.as_bool())
            .unwrap_or(cur_rule.enabled);
        let au = auto_sched_obj
            .and_then(|m| m.get(idx_str))
            .and_then(|x| x.as_bool())
            .unwrap_or(false);
        let suffix = format!("-t{}", shift.to_v1_code());
        let has_legacy_auto = !au
            && raw_active_alarms.iter().any(|(d, k, t, _, auto_opt)| {
                k.starts_with("shift-")
                    && k.ends_with(&suffix)
                    && is_future_alarm(*d, *t)
                    && (auto_opt == &Some(true)
                        || (auto_opt.is_none() && guess_auto(k, *t, target)))
            });
        let effective_on = en && (au || has_legacy_auto);
        target.set_rule_for_shift(
            shift,
            ShiftAlarmRule {
                enabled: effective_on,
                time: cur_rule.time,
            },
        );
    }

    // Gleiche normalizeAutoFlags-Prüfung für freeAlarm
    {
        let en = target.free_day_alarm.enabled;
        let au = auto_sched_obj
            .and_then(|m| m.get("free"))
            .and_then(|x| x.as_bool())
            .unwrap_or(false);
        let has_legacy_auto = !au
            && raw_active_alarms.iter().any(|(d, k, t, _, auto_opt)| {
                k.starts_with("free-day-")
                    && is_future_alarm(*d, *t)
                    && (auto_opt == &Some(true)
                        || (auto_opt.is_none() && guess_auto(k, *t, target)))
            });
        target.free_day_alarm.enabled = en && (au || has_legacy_auto);
    }

    // Manuelle Wecker (`auto == false`) übernehmen
    for (ds, key, tm, label, auto_opt) in raw_active_alarms {
        let is_auto = auto_opt.unwrap_or_else(|| key.starts_with("pre-") || guess_auto(&key, tm, target));
        if !is_auto && is_future_alarm(ds, tm) {
            target.manual_alarms.push(ManualAlarm {
                alarm_key: key,
                date: ds,
                time: tm,
                label,
            });
            manual_count += 1;
        }
    }

    if let Some(skip) = v.get("skipHolidaysShift").and_then(|x| x.as_bool()) {
        target.skip_holidays_for_shifts = skip;
    }
    if let Some(sm) = v.get("startMode").and_then(|x| x.as_str()) {
        target.start_mode = StartMode::from_v1_str(sm);
    }
    if let Some(th) = v.get("theme").and_then(|x| x.as_str())
        && matches!(th, "system" | "light" | "dark")
    {
        target.theme = ThemeMode::from_v1_str(th);
    }
    if let Some(wiz) = v.get("wizardDone").and_then(|x| x.as_bool()) {
        target.wizard_done = wiz;
    }
    if let Some(des) = v.get("design").and_then(|x| x.as_str())
        && matches!(des, "classic" | "anime")
    {
        target.design = VisualDesign::from_v1_str(des);
    }
    if let Some(pre) = v.get("preAlarmMin").and_then(|x| x.as_u64())
        && ALLOWED_PRE_ALARM_MINUTES.contains(&(pre as u8))
    {
        target.pre_alarm_minutes = pre as u8;
    }
    if let Some(sup) = v.get("suppressed").and_then(|x| x.as_array()) {
        target.suppressed_keys = sup
            .iter()
            .filter_map(|x| x.as_str().map(str::to_string))
            .collect();
    }

    (pattern_days, ex_count, ov_count, manual_count)
}

/// Führt die vollständige einmalige Migration von v1.x durch.
#[allow(clippy::too_many_arguments)]
pub fn run_v1_migration(
    state: &mut AppState,
    legacy_app_state_json: Option<&str>,
    legacy_alarm_store_json: Option<&str>,
    legacy_alarm_options_json: Option<&str>,
    legacy_language_setting: Option<&str>,
    legacy_design_setting: Option<&str>,
    legacy_ringtone_uri: Option<&str>,
    legacy_ringtone_name: Option<&str>,
    now_utc_ms: i64,
    tz: Tz,
) -> Result<MigrationReport, CoreError> {
    if state.migrated_from_v1 {
        return Ok(MigrationReport {
            performed: false,
            migrated_pattern_days: 0,
            migrated_exceptions: 0,
            migrated_overrides: 0,
            migrated_manual_alarms: 0,
            rescued_active_snooze: false,
            legacy_request_codes_to_cancel: Vec::new(),
        });
    }

    let mut report = MigrationReport {
        performed: true,
        migrated_pattern_days: 0,
        migrated_exceptions: 0,
        migrated_overrides: 0,
        migrated_manual_alarms: 0,
        rescued_active_snooze: false,
        legacy_request_codes_to_cancel: Vec::new(),
    };

    if let Some(raw_state) = legacy_app_state_json.map(str::trim).filter(|s| !s.is_empty()) {
        let parsed: serde_json::Value =
            serde_json::from_str(raw_state).map_err(|e| CoreError::Serialization {
                detail: format!("v1 app_state JSON ungültig: {e}"),
            })?;
        let (p_days, exs, ovs, mans) =
            apply_v1_state_object(state, &parsed, Some((now_utc_ms, tz)));
        report.migrated_pattern_days = p_days;
        report.migrated_exceptions = exs;
        report.migrated_overrides = ovs;
        report.migrated_manual_alarms = mans;
    }

    // Weck-Verhalten aus `alarm_options`
    if let Some(raw_opts) = legacy_alarm_options_json
        .map(str::trim)
        .filter(|s| !s.is_empty())
        && let Ok(opts) = serde_json::from_str::<serde_json::Value>(raw_opts)
    {
        if let Some(sm) = opts.get("snoozeMinutes").and_then(|x| x.as_u64())
            && ALLOWED_SNOOZE_MINUTES.contains(&(sm as u8))
        {
            state.behavior.snooze_minutes = sm as u8;
        }
        if let Some(rv) = opts.get("risingVolume").and_then(|x| x.as_bool()) {
            state.behavior.rising_volume = rv;
        }
        if let Some(vo) = opts.get("vibrateOnly").and_then(|x| x.as_bool()) {
            state.behavior.vibrate_only = vo;
        }
    }

    // Sprache & Design aus `ui_prefs`
    if let Some(lang) = legacy_language_setting
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        state.language_setting = lang.to_string();
    }
    if let Some(des) = legacy_design_setting
        .map(str::trim)
        .filter(|s| *s == "anime" || *s == "classic")
        && state.design == VisualDesign::Classic
        && des == "anime"
    {
        state.design = VisualDesign::Anime;
    }

    // Eigener Klingelton aus `schichtplan_prefs`
    if let Some(uri) = legacy_ringtone_uri
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        state.behavior.custom_ringtone_uri = Some(uri.to_string());
        state.behavior.custom_ringtone_name = legacy_ringtone_name
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
    }

    // `alarm_store`: Alle alten requestCodes zum Löschen einsammeln + aktiven Snooze & verwaiste Einzelwecker retten
    let mut known_manual_keys: BTreeSet<String> =
        state.manual_alarms.iter().map(|m| m.alarm_key.clone()).collect();
    let mut rc_set: BTreeSet<i32> = BTreeSet::new();

    if let Some(raw_store) = legacy_alarm_store_json
        .map(str::trim)
        .filter(|s| !s.is_empty())
        && let Ok(serde_json::Value::Object(map)) = serde_json::from_str(raw_store)
    {
        for (key, entry) in map {
            if let Some(rc) = entry.get("rc").and_then(|x| x.as_i64())
                && rc > 0
                && rc <= i64::from(i32::MAX)
            {
                rc_set.insert(rc as i32);
            }

            if key.ends_with("#snooze") {
                if let Some(millis) = entry.get("millis").and_then(|x| x.as_i64())
                    && millis > now_utc_ms
                {
                    let msg = entry
                        .get("message")
                        .and_then(|x| x.as_str())
                        .unwrap_or("Wecker")
                        .to_string();
                    state.active_snooze = Some(ActiveSnooze {
                        source_key: key.trim_end_matches("#snooze").to_string(),
                        snooze_key: key,
                        trigger_utc_ms: millis,
                        message: msg,
                    });
                    report.rescued_active_snooze = true;
                }
                continue;
            }

            // Verwaiste Einzelwecker (`custom-YYYY-MM-DD`), die nativ im AlarmStore standen,
            // aber vor dem App-Beenden evtl. nicht mehr in `app_state` gelandet waren:
            if key.starts_with("custom-") && !known_manual_keys.contains(&key) {
                let y = entry.get("y").and_then(|x| x.as_i64());
                let mo = entry.get("mo").and_then(|x| x.as_u64());
                let d = entry.get("d").and_then(|x| x.as_u64());
                let h = entry.get("h").and_then(|x| x.as_u64());
                let mi = entry.get("mi").and_then(|x| x.as_u64());
                if let (Some(y), Some(mo), Some(d), Some(h), Some(mi)) = (y, mo, d, h, mi) {
                    let date = LocalDate::new(y as i32, mo as u8, d as u8);
                    let time = WallTime::new(h as u8, mi as u8);
                    if let (Ok(nd), Ok(nt)) = (date.to_naive(), time.to_naive())
                        && resolve_wall_clock_to_utc_ms(nd, nt, tz).utc_ms > now_utc_ms
                    {
                        known_manual_keys.insert(key.clone());
                        state.manual_alarms.push(ManualAlarm {
                            alarm_key: key,
                            date,
                            time,
                            label: "Einzelwecker".to_string(),
                        });
                        report.migrated_manual_alarms += 1;
                    }
                }
            }
        }
    }

    // Bei Neuinstallation (kein legacy_app_state) oder leerem v1-startDate immer mit der
    // aktuellen Woche initialisieren (wie S.startDate = todayYmd() in v1.21), damit ein
    // übersprungener Einrichtungs-Assistent niemals start_date == None hinterlässt.
    if state.start_date.is_none() {
        let today = crate::time_tz::local_date_at(now_utc_ms, tz);
        let initial_start = match state.start_mode {
            StartMode::IsoWeek => LocalDate::from_naive(crate::time_tz::monday_of_week(today)),
            StartMode::ExactDate => LocalDate::from_naive(today),
        };
        state.start_date = Some(initial_start);
    }

    report.legacy_request_codes_to_cancel = rc_set.into_iter().collect();
    state.migrated_from_v1 = true;
    Ok(report)
}
