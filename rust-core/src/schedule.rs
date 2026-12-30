//! Reine Geschäftslogik für Schichtberechnung, Monatskalender, Widget und nächsten Weckzeitpunkt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, Days, NaiveDate, NaiveDateTime, TimeDelta, TimeZone};
use chrono_tz::Tz;

use crate::holidays::{holiday_id_for_date, holidays_for_year};
use crate::i18n::Translator;
use crate::model::{
    AlarmTriggerKind, AppState, CalendarWeekRow, CoreError, DayScheduleInfo, DstResolution,
    ExceptionKind, LocalDate, MAX_WEEKS, MonthCalendarView, NextAlarmSpec, ShiftType, WallTime,
    WidgetSummary,
};
use crate::time_tz::{local_date_at, monday_of_week, resolve_wall_clock_to_utc_ms};

pub const DEFAULT_HORIZON_DAYS: u16 = 370;

/// Liefert das letzte gültige Datum eines Einmal-Plans (`pattern_repeat == false`).
pub fn plan_end_date(state: &AppState) -> Option<NaiveDate> {
    if state.pattern_repeat {
        return None;
    }
    let start = state.start_date?.to_naive().ok()?;
    let start_monday = monday_of_week(start);
    let total_days = u64::from(state.weeks_count.clamp(1, MAX_WEEKS)) * 7;
    start_monday.checked_add_days(Days::new(total_days.saturating_sub(1)))
}

/// Lokalisierter Anzeigename einer Ausnahme.
pub fn localized_exception_label(
    kind: ExceptionKind,
    custom_label: Option<&str>,
    tr: &Translator,
) -> String {
    match kind {
        ExceptionKind::Vacation => tr.t("exception.urlaub", &[]),
        ExceptionKind::Sick => tr.t("exception.krank", &[]),
        ExceptionKind::Training => tr.t("exception.schulung", &[]),
        ExceptionKind::Other => custom_label.unwrap_or("Ausnahme").to_string(),
    }
}

/// Lokalisierter Schichtname (`""` für `ShiftType::Empty`).
pub fn localized_shift_label(shift: ShiftType, tr: &Translator) -> String {
    match shift.i18n_key() {
        Some(key) => tr.t(key, &[]),
        None => String::new(),
    }
}

/// Berechnet den effektiven Status eines Kalendertages:
/// Priorität: `Ausnahme (Urlaub/Krank/Schulung)` > `Schichttausch (Override)` > `Wochenrhythmus`.
pub fn evaluate_day(
    state: &AppState,
    date: NaiveDate,
    tr: &Translator,
    precomputed_holiday_id: Option<&str>,
) -> DayScheduleInfo {
    let local_date = LocalDate::from_naive(date);
    let weekday_mon0 = date.weekday().num_days_from_monday() as u8;
    let iso = date.iso_week();
    let iso_week = iso.week() as u8;
    let iso_week_year = iso.year();

    let hol_id_owned = match precomputed_holiday_id {
        Some(id) => Some(id.to_string()),
        None => holiday_id_for_date(date, state.country, &state.region_code).map(str::to_string),
    };
    let holiday_label = hol_id_owned
        .as_deref()
        .map(|id| tr.t(&format!("holiday.{id}"), &[]));

    // 1. Ausnahme hat höchste Priorität
    for ex in &state.exceptions {
        if let (Ok(s), Ok(e)) = (ex.start_date.to_naive(), ex.end_date.to_naive())
            && date >= s
            && date <= e
        {
            let ex_label = localized_exception_label(ex.kind, ex.custom_label.as_deref(), tr);
            return DayScheduleInfo {
                date: local_date,
                weekday_mon0,
                iso_week,
                iso_week_year,
                shift: ShiftType::Empty,
                shift_label: String::new(),
                is_swapped: false,
                exception: Some(ex.clone()),
                exception_label: Some(ex_label),
                holiday_id: hol_id_owned,
                holiday_label,
                scheduled_alarm_times: Vec::new(),
            };
        }
    }

    // 2. Einzeltag-Schichttausch
    let ymd = local_date.format_ymd();
    if let Some(&override_shift) = state.day_overrides.get(&ymd) {
        return DayScheduleInfo {
            date: local_date,
            weekday_mon0,
            iso_week,
            iso_week_year,
            shift: override_shift,
            shift_label: localized_shift_label(override_shift, tr),
            is_swapped: true,
            exception: None,
            exception_label: None,
            holiday_id: hol_id_owned,
            holiday_label,
            scheduled_alarm_times: Vec::new(),
        };
    }

    // 3. Wochenrhythmus ab Montag der Startwoche (reine Kalendertag-Differenz ohne DST-Fehler)
    let shift = if let Some(start) = state.start_date.and_then(|sd| sd.to_naive().ok()) {
        let start_monday = monday_of_week(start);
        let diff_days = (date - start_monday).num_days();
        let cycle_len = i64::from(state.weeks_count.clamp(1, MAX_WEEKS)) * 7;
        if diff_days < 0 || (!state.pattern_repeat && diff_days >= cycle_len) {
            ShiftType::Empty
        } else {
            let idx = (diff_days % cycle_len) as usize;
            state.pattern.get(idx).copied().unwrap_or(ShiftType::Empty)
        }
    } else {
        ShiftType::Empty
    };

    DayScheduleInfo {
        date: local_date,
        weekday_mon0,
        iso_week,
        iso_week_year,
        shift,
        shift_label: localized_shift_label(shift, tr),
        is_swapped: false,
        exception: None,
        exception_label: None,
        holiday_id: hol_id_owned,
        holiday_label,
        scheduled_alarm_times: Vec::new(),
    }
}

/// Berechnet alle zukünftigen Weckkandidaten innerhalb von `horizon_days` Tagen ab `now_utc_ms`,
/// sortiert nach `trigger_utc_ms`.
pub fn collect_upcoming_alarms(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    horizon_days: u16,
    tr: &Translator,
) -> Vec<NextAlarmSpec> {
    let suppressed: BTreeSet<&str> = state.suppressed_keys.iter().map(String::as_str).collect();
    let manual_keys: BTreeSet<&str> = state
        .manual_alarms
        .iter()
        .map(|m| m.alarm_key.as_str())
        .collect();
    let today = local_date_at(now_utc_ms, tz);
    let mut holiday_cache: BTreeMap<i32, BTreeMap<NaiveDate, &'static str>> = BTreeMap::new();
    let mut candidates = Vec::new();

    // 1. Aktiver Snooze-Wecker
    if let Some(snooze) = &state.active_snooze
        && snooze.trigger_utc_ms > now_utc_ms
        && let Some(local_dt) = tz.timestamp_millis_opt(snooze.trigger_utc_ms).single()
    {
        candidates.push(NextAlarmSpec {
            alarm_key: snooze.snooze_key.clone(),
            trigger_utc_ms: snooze.trigger_utc_ms,
            wall_date: LocalDate::from_naive(local_dt.date_naive()),
            wall_time: WallTime::from_naive(local_dt.time()),
            dst_resolution: DstResolution::Exact,
            kind: AlarmTriggerKind::Snooze,
            display_name: tr.t("alarm.generic", &[]),
            message: snooze.message.clone(),
            is_auto: false,
            behavior: state.behavior.clone(),
        });
    }

    // 2. Manuelle Einzelwecker (inkl. manuell gesetzter Schichtwecker)
    for manual in &state.manual_alarms {
        if let (Ok(d), Ok(t)) = (manual.date.to_naive(), manual.time.to_naive()) {
            let resolved = resolve_wall_clock_to_utc_ms(d, t, tz);
            if resolved.utc_ms > now_utc_ms {
                let (kind, display_name) = classify_manual_key(&manual.alarm_key, tr);
                let fmt_d = tr.format_date("format.date", d);
                let message = tr.t("alarm.msg", &[("name", &display_name), ("date", &fmt_d)]);
                candidates.push(NextAlarmSpec {
                    alarm_key: manual.alarm_key.clone(),
                    trigger_utc_ms: resolved.utc_ms,
                    wall_date: resolved.effective_date,
                    wall_time: manual.time,
                    dst_resolution: resolved.dst_resolution,
                    kind,
                    display_name,
                    message,
                    is_auto: false,
                    behavior: state.behavior.clone(),
                });
            }
        }
    }

    // 3. Automatische Schicht-, Vorwecker- und Freie-Tage-Wecker
    for offset in 0..=u64::from(horizon_days) + 1 {
        let Some(day) = today.checked_add_days(Days::new(offset)) else {
            break;
        };
        let year_hols = holiday_cache
            .entry(day.year())
            .or_insert_with(|| holidays_for_year(day.year(), state.country, &state.region_code));
        let hol_id = year_hols.get(&day).copied();

        let info = evaluate_day(state, day, tr, hol_id);
        if info.exception.is_some() {
            continue;
        }
        let ymd = info.date.format_ymd();
        let custom_day_key = format!("custom-{ymd}");
        let is_holiday = info.holiday_id.is_some();

        // 3.0) Eigener Feiertags-Wecker hat Vorrang vor allen anderen automatischen Weckern:
        // Wenn aktiv, werden Schichtwecker (inkl. Vorwecker) und unbelegte-Tage-Wecker an diesem
        // Feiertag deaktiviert. Ohne gesetzte Uhrzeit (`time == None`) klingelt gar kein Wecker.
        if is_holiday && state.holiday_alarm.enabled {
            if let Some(hol_wall_time) = state.holiday_alarm.time
                && offset <= u64::from(horizon_days)
                && let Ok(hol_time) = hol_wall_time.to_naive()
            {
                let hol_key = format!("holiday-{ymd}");
                if !suppressed.contains(hol_key.as_str())
                    && !manual_keys.contains(hol_key.as_str())
                    && !manual_keys.contains(custom_day_key.as_str())
                {
                    let resolved = resolve_wall_clock_to_utc_ms(day, hol_time, tz);
                    if resolved.utc_ms > now_utc_ms {
                        let display_name = info
                            .holiday_label
                            .clone()
                            .unwrap_or_else(|| tr.t("alarm.holiday", &[]));
                        let date_fmt = tr.format_date("format.date", day);
                        let message = tr.t(
                            "alarm.msg",
                            &[("name", &display_name), ("date", &date_fmt)],
                        );
                        candidates.push(NextAlarmSpec {
                            alarm_key: hol_key,
                            trigger_utc_ms: resolved.utc_ms,
                            wall_date: resolved.effective_date,
                            wall_time: hol_wall_time,
                            dst_resolution: resolved.dst_resolution,
                            kind: AlarmTriggerKind::Holiday,
                            display_name,
                            message,
                            is_auto: true,
                            behavior: state.behavior.clone(),
                        });
                    }
                }
            }
            continue;
        }

        // 3a) Schichtwecker (Typ 1..=4)
        if let Some(rule) = state.rule_for_shift(info.shift)
            && rule.enabled
            && !(is_holiday && state.skip_holidays_for_shifts)
            && let Ok(main_time) = rule.time.to_naive()
        {
            let main_key = format!("shift-{ymd}-t{}", info.shift.to_v1_code());
            let shift_name = localized_shift_label(info.shift, tr);
            let shift_date_fmt = tr.format_date("format.date", day);

            if !suppressed.contains(main_key.as_str()) && !manual_keys.contains(main_key.as_str()) {
                let resolved = resolve_wall_clock_to_utc_ms(day, main_time, tz);
                if resolved.utc_ms > now_utc_ms && offset <= u64::from(horizon_days) {
                    let message = tr.t(
                        "alarm.msg",
                        &[("name", &shift_name), ("date", &shift_date_fmt)],
                    );
                    candidates.push(NextAlarmSpec {
                        alarm_key: main_key.clone(),
                        trigger_utc_ms: resolved.utc_ms,
                        wall_date: resolved.effective_date,
                        wall_time: rule.time,
                        dst_resolution: resolved.dst_resolution,
                        kind: AlarmTriggerKind::Shift {
                            shift: info.shift,
                            is_pre_alarm: false,
                        },
                        display_name: shift_name.clone(),
                        message,
                        is_auto: true,
                        behavior: state.behavior.clone(),
                    });
                }
            }

            // 3b) Vorwecker (kann über Mitternacht auf den Vortag fallen)
            if state.pre_alarm_minutes > 0 {
                let pre_key = format!("pre-{main_key}");
                if !suppressed.contains(main_key.as_str())
                    && !suppressed.contains(pre_key.as_str())
                    && !manual_keys.contains(main_key.as_str())
                {
                    let pre_naive = NaiveDateTime::new(day, main_time)
                        - TimeDelta::minutes(i64::from(state.pre_alarm_minutes));
                    let resolved =
                        resolve_wall_clock_to_utc_ms(pre_naive.date(), pre_naive.time(), tz);
                    if resolved.utc_ms > now_utc_ms {
                        let main_hhmm = rule.time.format_hhmm();
                        let display_name = tr.t("alarm.pre_name", &[("shift", &shift_name)]);
                        let message = tr.t(
                            "alarm.msg_pre",
                            &[
                                ("shift", &shift_name),
                                ("time", &main_hhmm),
                                ("date", &shift_date_fmt),
                            ],
                        );
                        candidates.push(NextAlarmSpec {
                            alarm_key: pre_key,
                            trigger_utc_ms: resolved.utc_ms,
                            wall_date: resolved.effective_date,
                            wall_time: WallTime::from_naive(pre_naive.time()),
                            dst_resolution: resolved.dst_resolution,
                            kind: AlarmTriggerKind::Shift {
                                shift: info.shift,
                                is_pre_alarm: true,
                            },
                            display_name,
                            message,
                            is_auto: true,
                            behavior: state.behavior.clone(),
                        });
                    }
                }
            }
        }

        // 3c) Wecker für unbelegte Tage (`ShiftType::Empty`) ohne Feiertag
        if info.shift == ShiftType::Empty
            && !is_holiday
            && state.free_day_alarm.enabled
            && state.free_day_alarm.weekdays.contains(&info.weekday_mon0)
            && offset <= u64::from(horizon_days)
            && let Ok(free_time) = state.free_day_alarm.time.to_naive()
        {
            let free_key = format!("free-day-{ymd}");
            if !suppressed.contains(free_key.as_str())
                && !manual_keys.contains(free_key.as_str())
                && !manual_keys.contains(custom_day_key.as_str())
            {
                let resolved = resolve_wall_clock_to_utc_ms(day, free_time, tz);
                if resolved.utc_ms > now_utc_ms {
                    let display_name = tr.t("alarm.free_day", &[]);
                    let date_fmt = tr.format_date("format.date", day);
                    let message = tr.t("alarm.msg", &[("name", &display_name), ("date", &date_fmt)]);
                    candidates.push(NextAlarmSpec {
                        alarm_key: free_key,
                        trigger_utc_ms: resolved.utc_ms,
                        wall_date: resolved.effective_date,
                        wall_time: state.free_day_alarm.time,
                        dst_resolution: resolved.dst_resolution,
                        kind: AlarmTriggerKind::FreeDay,
                        display_name,
                        message,
                        is_auto: true,
                        behavior: state.behavior.clone(),
                    });
                }
            }
        }
    }

    candidates.sort_by(|a, b| {
        a.trigger_utc_ms
            .cmp(&b.trigger_utc_ms)
            .then_with(|| a.alarm_key.cmp(&b.alarm_key))
    });
    candidates
}

fn classify_manual_key(alarm_key: &str, tr: &Translator) -> (AlarmTriggerKind, String) {
    if let Some(code_char) = alarm_key.strip_prefix("shift-").and_then(|s| s.chars().last())
        && let Some(digit) = code_char.to_digit(10)
        && (1..=4).contains(&digit)
    {
        let st = ShiftType::from_v1_code(digit as u8);
        return (
            AlarmTriggerKind::Shift {
                shift: st,
                is_pre_alarm: false,
            },
            localized_shift_label(st, tr),
        );
    }
    if alarm_key.starts_with("free-day-") {
        return (AlarmTriggerKind::FreeDay, tr.t("alarm.free_day", &[]));
    }
    if alarm_key.starts_with("holiday-") {
        return (AlarmTriggerKind::Holiday, tr.t("alarm.holiday", &[]));
    }
    (AlarmTriggerKind::ManualCustom, tr.t("alarm.single", &[]))
}

/// Baut das komplette Monatsblatt inkl. ISO-KW-Spalte und geplanten Weckzeiten pro Tag.
pub fn build_month_calendar(
    state: &AppState,
    year: i32,
    month: u8,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> Result<MonthCalendarView, CoreError> {
    let first_day = LocalDate::new(year, month, 1).to_naive()?;
    let today_naive = local_date_at(now_utc_ms, tz);
    let today = LocalDate::from_naive(today_naive);

    let year_hols = holidays_for_year(year, state.country, &state.region_code);

    // Zukünftige Wecker nach Kalendertag gruppieren
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let mut alarms_by_day: BTreeMap<LocalDate, Vec<WallTime>> = BTreeMap::new();
    for alarm in upcoming {
        if alarm.wall_date.year == year && alarm.wall_date.month == month {
            alarms_by_day
                .entry(alarm.wall_date)
                .or_default()
                .push(alarm.effective_wall_time());
        }
    }

    let first_dow = first_day.weekday().num_days_from_monday() as usize;
    let mut flat_cells: Vec<Option<DayScheduleInfo>> = Vec::with_capacity(42);
    for _ in 0..first_dow {
        flat_cells.push(None);
    }

    let mut cur = first_day;
    while cur.month() == u32::from(month) {
        let hol_id = year_hols.get(&cur).copied();
        let mut info = evaluate_day(state, cur, tr, hol_id);
        if let Some(times) = alarms_by_day.remove(&info.date) {
            info.scheduled_alarm_times = times;
        }
        flat_cells.push(Some(info));
        let Some(next) = cur.succ_opt() else { break };
        cur = next;
    }
    while flat_cells.len() % 7 != 0 {
        flat_cells.push(None);
    }

    let mut weeks = Vec::with_capacity(flat_cells.len() / 7);
    for chunk in flat_cells.chunks(7) {
        let iso_week = chunk
            .iter()
            .flatten()
            .next()
            .map(|d| d.iso_week)
            .unwrap_or(1);
        weeks.push(CalendarWeekRow {
            iso_week,
            cells: chunk.to_vec(),
        });
    }

    let month_name = tr.t(&format!("month.long.{}", month - 1), &[]);
    let year_str = year.to_string();
    let title = tr.t(
        "format.month_year",
        &[("month", &month_name), ("year", &year_str)],
    );
    let weekday_headers = (0..7)
        .map(|i| tr.t(&format!("weekday.short.{i}"), &[]))
        .collect();
    let kw_header = tr.t("cal.kw", &[]);

    Ok(MonthCalendarView {
        year,
        month,
        title,
        weekday_headers,
        kw_header,
        today,
        weeks,
    })
}

/// Baut die komplett lokalisierte Zusammenfassung für das Startbildschirm-Widget (`ShiftWidget`).
pub fn build_widget_summary(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> WidgetSummary {
    let today = local_date_at(now_utc_ms, tz);
    let tomorrow = today.succ_opt().unwrap_or(today);

    let fmt_shift_name = |day: NaiveDate| -> String {
        let info = evaluate_day(state, day, tr, None);
        if let Some(ex) = info.exception {
            match ex.kind {
                ExceptionKind::Vacation => tr.t("native.exception.vacation", &[]),
                ExceptionKind::Sick => tr.t("native.exception.sick", &[]),
                ExceptionKind::Training => tr.t("native.exception.training", &[]),
                ExceptionKind::Other => ex.custom_label.unwrap_or_else(|| "–".to_string()),
            }
        } else if info.shift == ShiftType::Empty {
            tr.t("native.widget.noEntry", &[])
        } else {
            info.shift_label
        }
    };

    let today_shift = fmt_shift_name(today);
    let tomorrow_shift = fmt_shift_name(tomorrow);
    let today_line = tr.t("native.widget.today", &[("shift", &today_shift)]);
    let tomorrow_line = tr.t("native.widget.tomorrow", &[("shift", &tomorrow_shift)]);

    let next_alarm = collect_upcoming_alarms(state, now_utc_ms, tz, 60, tr)
        .into_iter()
        .next()
        .or_else(|| {
            collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr)
                .into_iter()
                .next()
        });

    let next_alarm_line = if let Some(ref next) = next_alarm {
        let alarm_date = next.wall_date.to_naive().unwrap_or(today);
        let day_diff = (alarm_date - today).num_days();
        let day_str = match day_diff {
            0 => tr.t("native.widget.dayToday", &[]),
            1 => tr.t("native.widget.dayTomorrow", &[]),
            _ => tr.format_widget_date(alarm_date),
        };
        let time_str = next.effective_wall_time().format_hhmm();
        tr.t(
            "native.widget.nextAlarm",
            &[
                ("day", &day_str),
                ("time", &time_str),
                ("name", &next.display_name),
            ],
        )
    } else {
        tr.t("native.widget.noAlarm", &[])
    };

    WidgetSummary {
        today_line,
        tomorrow_line,
        next_alarm_line,
        next_alarm,
    }
}
