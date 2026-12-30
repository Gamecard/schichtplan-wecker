//! Profil-Sicherung (`PROFILE_FORMAT = 2`, kompatibel mit v1.x) und iCalendar-Export (`.ics`).

use chrono::{Days, TimeZone, Utc};
use chrono_tz::Tz;
use serde_json::json;

use crate::holidays::sanitize_region;
use crate::i18n::Translator;
use crate::migration::apply_v1_state_object;
use crate::model::{
    ALLOWED_SNOOZE_MINUTES, AppState, CoreError, IcsExportResult, LocalDate, PROFILE_FORMAT_VERSION,
    ShiftType, ThemeMode,
};
use crate::schedule::evaluate_day;
use crate::time_tz::{local_date_at, resolve_wall_clock_to_utc_ms};

/// Exportiert den aktuellen Zustand im rückwärtskompatiblen `PROFILE_FORMAT = 2` JSON-Format.
pub fn export_profile_json(state: &AppState, now_utc_ms: i64, tz: Tz) -> Result<String, CoreError> {
    let exported_at = Utc
        .timestamp_millis_opt(now_utc_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .to_rfc3339();

    let pattern_codes: Vec<u8> = state.pattern.iter().map(|s| s.to_v1_code()).collect();
    let exceptions_json: Vec<serde_json::Value> = state
        .exceptions
        .iter()
        .map(|ex| {
            json!({
                "id": ex.id,
                "start": ex.start_date.format_ymd(),
                "end": ex.end_date.format_ymd(),
                "type": ex.kind.to_legacy_type(ex.custom_label.as_deref()),
            })
        })
        .collect();

    let mut overrides_map = serde_json::Map::new();
    for (ymd, &st) in &state.day_overrides {
        overrides_map.insert(ymd.clone(), json!(st.to_v1_code()));
    }

    let manual_alarms_json: Vec<serde_json::Value> = state
        .manual_alarms
        .iter()
        .filter(|m| {
            if let (Ok(d), Ok(t)) = (m.date.to_naive(), m.time.to_naive()) {
                resolve_wall_clock_to_utc_ms(d, t, tz).utc_ms > now_utc_ms
            } else {
                false
            }
        })
        .map(|m| {
            json!({
                "ds": m.date.format_ymd(),
                "alarmKey": m.alarm_key,
                "time": m.time.format_hhmm(),
                "shiftName": m.label,
            })
        })
        .collect();

    let profile = json!({
        "app": "schichtwecker",
        "format": PROFILE_FORMAT_VERSION,
        "exportedAt": exported_at,
        "theme": state.theme.as_v1_str(),
        "alarmOptions": {
            "snoozeMinutes": state.behavior.snooze_minutes,
            "risingVolume": state.behavior.rising_volume,
            "vibrateOnly": state.behavior.vibrate_only,
        },
        "data": {
            "startDate": state.start_date.map(|d| d.format_ymd()).unwrap_or_default(),
            "weeksCount": state.weeks_count,
            "patternRepeat": state.pattern_repeat,
            "country": state.country.code(),
            "bundesland": state.region_code,
            "pattern": pattern_codes,
            "exceptions": exceptions_json,
            "alarmTimes": {
                "1": state.free_shift_alarm.time.format_hhmm(),
                "2": state.early_shift_alarm.time.format_hhmm(),
                "3": state.late_shift_alarm.time.format_hhmm(),
                "4": state.night_shift_alarm.time.format_hhmm(),
            },
            "alarmEnabled": {
                "1": state.free_shift_alarm.enabled,
                "2": state.early_shift_alarm.enabled,
                "3": state.late_shift_alarm.enabled,
                "4": state.night_shift_alarm.enabled,
            },
            "autoSchedule": {
                "1": state.free_shift_alarm.enabled,
                "2": state.early_shift_alarm.enabled,
                "3": state.late_shift_alarm.enabled,
                "4": state.night_shift_alarm.enabled,
                "free": state.free_day_alarm.enabled,
            },
            "freeAlarm": {
                "enabled": state.free_day_alarm.enabled,
                "time": state.free_day_alarm.time.format_hhmm(),
                "days": state.free_day_alarm.weekdays,
            },
            "holidayAlarm": {
                "enabled": state.holiday_alarm.enabled,
                "time": state.holiday_alarm.time.map(|t| t.format_hhmm()),
            },
            "skipHolidaysShift": state.skip_holidays_for_shifts,
            "suppressed": state.suppressed_keys,
            "overrides": overrides_map,
            "preAlarmMin": state.pre_alarm_minutes,
            "startMode": state.start_mode.as_v1_str(),
            "design": state.design.as_v1_str(),
            "manualAlarms": manual_alarms_json,
        }
    });

    serde_json::to_string_pretty(&profile).map_err(|e| CoreError::Serialization {
        detail: format!("Profil-Export fehlgeschlagen: {e}"),
    })
}

/// Importiert ein Profil (Format 1 oder Format 2) in einen frischen `AppState`
/// (behält `language_setting`, `wizard_done = true` und den gerätespezifischen `custom_ringtone` bei).
pub fn import_profile_json(
    current: &AppState,
    raw_json: &str,
    now_utc_ms: i64,
    tz: Tz,
) -> Result<AppState, CoreError> {
    let root: serde_json::Value =
        serde_json::from_str(raw_json).map_err(|e| CoreError::Serialization {
            detail: format!("Ungültiges Profil-JSON: {e}"),
        })?;
    if root.get("app").and_then(|x| x.as_str()) != Some("schichtwecker") {
        return Err(CoreError::Serialization {
            detail: "Keine Schichtwecker-Profil-Datei".to_string(),
        });
    }
    let fmt_num = root
        .get("format")
        .and_then(|x| x.as_u64())
        .ok_or_else(|| CoreError::Serialization {
            detail: "Feld 'format' fehlt".to_string(),
        })? as u32;
    if fmt_num == 0 || fmt_num > PROFILE_FORMAT_VERSION {
        return Err(CoreError::UnsupportedProfileFormat {
            version: fmt_num,
            max_supported: PROFILE_FORMAT_VERSION,
        });
    }
    let data = root
        .get("data")
        .filter(|d| d.is_object())
        .ok_or_else(|| CoreError::Serialization {
            detail: "Feld 'data' fehlt".to_string(),
        })?;

    let mut next = AppState {
        migrated_from_v1: true,
        wizard_done: true,
        language_setting: current.language_setting.clone(),
        ..AppState::default()
    };
    // Eigener Klingelton & Update-Prüfungsintervall sind gerätegebunden und bleiben beim Profil-Import erhalten
    next.behavior.custom_ringtone_uri = current.behavior.custom_ringtone_uri.clone();
    next.behavior.custom_ringtone_name = current.behavior.custom_ringtone_name.clone();
    next.auto_check_updates = current.auto_check_updates;
    next.last_update_check_utc_ms = current.last_update_check_utc_ms;

    apply_v1_state_object(&mut next, data, Some((now_utc_ms, tz)));

    if next.start_date.is_none() {
        next.start_date = Some(LocalDate::from_naive(local_date_at(now_utc_ms, tz)));
    }
    next.region_code = sanitize_region(next.country, &next.region_code);

    if let Some(th) = root.get("theme").and_then(|x| x.as_str()) {
        next.theme = ThemeMode::from_v1_str(th);
    }
    if let Some(opts) = root.get("alarmOptions").and_then(|x| x.as_object()) {
        if let Some(sm) = opts.get("snoozeMinutes").and_then(|x| x.as_u64())
            && ALLOWED_SNOOZE_MINUTES.contains(&(sm as u8))
        {
            next.behavior.snooze_minutes = sm as u8;
        }
        if let Some(rv) = opts.get("risingVolume").and_then(|x| x.as_bool()) {
            next.behavior.rising_volume = rv;
        }
        if let Some(vo) = opts.get("vibrateOnly").and_then(|x| x.as_bool()) {
            next.behavior.vibrate_only = vo;
        }
    }

    // Manuelle Wecker aus `data.manualAlarms` übernehmen (nur zukünftige + zulässige Schlüssel)
    next.manual_alarms.clear();
    if let Some(manuals) = data.get("manualAlarms").and_then(|x| x.as_array()) {
        for item in manuals {
            let Some(key) = item.get("alarmKey").and_then(|x| x.as_str()) else {
                continue;
            };
            if !(key.starts_with("shift-")
                || key.starts_with("custom-")
                || key.starts_with("free-day-")
                || key.starts_with("holiday-"))
            {
                continue;
            }
            let ds = item
                .get("ds")
                .and_then(|x| x.as_str())
                .and_then(|s| LocalDate::parse_ymd(s).ok());
            let tm = item
                .get("time")
                .and_then(|x| x.as_str())
                .and_then(|s| crate::model::WallTime::parse_hhmm(s).ok());
            let label = item
                .get("shiftName")
                .and_then(|x| x.as_str())
                .unwrap_or("Wecker");

            if let (Some(date), Some(time)) = (ds, tm)
                && let (Ok(nd), Ok(nt)) = (date.to_naive(), time.to_naive())
                && resolve_wall_clock_to_utc_ms(nd, nt, tz).utc_ms > now_utc_ms
            {
                next.manual_alarms.push(crate::model::ManualAlarm {
                    alarm_key: key.to_string(),
                    date,
                    time,
                    label: label.to_string(),
                });
            }
        }
    }

    Ok(next)
}

/// Erzeugt eine RFC-5545-konforme iCalendar-Datei (`.ics`, CRLF) für die nächsten 366 Tage.
/// Aufeinanderfolgende Tage gleicher Schicht (Früh/Spät/Nacht) bzw. gleicher Ausnahme werden zusammengefasst.
pub fn export_ics_calendar(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> IcsExportResult {
    let start_day = local_date_at(now_utc_ms, tz);
    let today_local = LocalDate::from_naive(start_day);
    let file_name = format!("Schichtplan-{}.ics", today_local.format_ymd());

    struct Span {
        label: String,
        start: chrono::NaiveDate,
        end_incl: chrono::NaiveDate,
    }

    let mut events: Vec<Span> = Vec::new();
    let mut current: Option<Span> = None;

    for offset in 0..366_u64 {
        let Some(day) = start_day.checked_add_days(Days::new(offset)) else {
            break;
        };
        let info = evaluate_day(state, day, tr, None);
        let label_opt = if let Some(ex_lbl) = info.exception_label {
            Some(ex_lbl)
        } else {
            match info.shift {
                ShiftType::Early => Some(tr.t("ics.shift.2", &[])),
                ShiftType::Late => Some(tr.t("ics.shift.3", &[])),
                ShiftType::Night => Some(tr.t("ics.shift.4", &[])),
                ShiftType::Empty | ShiftType::Free => None,
            }
        };

        match (&mut current, label_opt) {
            (Some(cur), Some(lbl)) if cur.label == lbl => {
                cur.end_incl = day;
            }
            (cur_slot, next_lbl) => {
                if let Some(finished) = cur_slot.take() {
                    events.push(finished);
                }
                if let Some(lbl) = next_lbl {
                    *cur_slot = Some(Span {
                        label: lbl,
                        start: day,
                        end_incl: day,
                    });
                }
            }
        }
    }
    if let Some(finished) = current {
        events.push(finished);
    }

    let stamp = Utc
        .timestamp_millis_opt(now_utc_ms)
        .single()
        .unwrap_or_else(Utc::now)
        .format("%Y%m%dT%H%M%SZ")
        .to_string();

    let cal_name = escape_ics_text(&tr.t("ics.calname", &[]));
    let mut lines = Vec::with_capacity(6 + events.len() * 8);
    lines.push("BEGIN:VCALENDAR".to_string());
    lines.push("VERSION:2.0".to_string());
    lines.push("PRODID:-//Schichtwecker//DE".to_string());
    lines.push("CALSCALE:GREGORIAN".to_string());
    lines.push(format!("X-WR-CALNAME:{cal_name}"));

    for ev in &events {
        let start_ymd = LocalDate::from_naive(ev.start).format_ymd_compact();
        let end_excl = ev
            .end_incl
            .checked_add_days(Days::new(1))
            .unwrap_or(ev.end_incl);
        let end_ymd = LocalDate::from_naive(end_excl).format_ymd_compact();
        let uid_slug: String = ev
            .label
            .chars()
            .filter(|c| c.is_ascii_alphanumeric())
            .collect();
        lines.push("BEGIN:VEVENT".to_string());
        lines.push(format!("UID:{start_ymd}-{uid_slug}@schichtwecker"));
        lines.push(format!("DTSTAMP:{stamp}"));
        lines.push(format!("DTSTART;VALUE=DATE:{start_ymd}"));
        lines.push(format!("DTEND;VALUE=DATE:{end_ymd}"));
        lines.push(format!("SUMMARY:{}", escape_ics_text(&ev.label)));
        lines.push("TRANSP:TRANSPARENT".to_string());
        lines.push("END:VEVENT".to_string());
    }
    lines.push("END:VCALENDAR".to_string());

    let mut ics_content = lines.join("\r\n");
    ics_content.push_str("\r\n");

    IcsExportResult {
        file_name,
        ics_content,
        event_count: events.len() as u32,
    }
}

fn escape_ics_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        if matches!(ch, '\\' | ';' | ',') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}
