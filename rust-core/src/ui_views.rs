//! Zustandslose, vollständig lokalisierte UI-ViewModels für alle Screens, Bottom-Sheets und den Wizard.
//!
//! Dadurch muss die Android-Kotlin-Schicht keinerlei Geschäfts-, Datums- oder Statuslogik duplizieren.

use std::collections::BTreeMap;

use chrono::{Datelike, NaiveDate, Timelike};
use chrono_tz::Tz;
use serde::{Deserialize, Serialize};

use crate::holidays::{is_valid_region, localized_regions, sanitize_region};
use crate::i18n::{Translator, list_available_languages};
use crate::model::{
    ALLOWED_PRE_ALARM_MINUTES, ALLOWED_SNOOZE_MINUTES, AlarmTriggerKind, AppState, CoreError,
    Country, LanguageOption, LocalDate, MAX_WEEKS, MonthCalendarView, NextAlarmSpec,
    RegionOption, ShiftAlarmRule, ShiftType, StartMode, ThemeMode, VisualDesign, WallTime,
};
use crate::schedule::{
    DEFAULT_HORIZON_DAYS, build_month_calendar, collect_upcoming_alarms, evaluate_day,
    localized_exception_label, localized_shift_label, plan_end_date,
};
use crate::time_tz::{
    iso_weeks_in_year, local_date_at, local_datetime_at, monday_of_iso_week, monday_of_week,
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HeaderAndNavView {
    pub cal_day_number: String,
    pub cal_month_short_upper: String,
    pub theme_icon: String,
    pub theme_content_desc: String,
    pub header_mascot_face: String,
    pub is_anime: bool,
    pub nav_plan_label: String,
    pub nav_wecker_label: String,
    pub nav_schicht_label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AlarmListItem {
    pub alarm_key: String,
    pub date: LocalDate,
    pub day_label: String,
    pub time: WallTime,
    pub time_text: String,
    pub display_name: String,
    pub is_auto: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AlarmMonthGroup {
    pub month_key: String,
    pub month_title: String,
    pub count: u32,
    pub items: Vec<AlarmListItem>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PlanTabView {
    pub calendar: MonthCalendarView,
    pub is_anime: bool,
    pub has_next_alarm: bool,
    pub next_alarm_classic_html: String,
    pub anime_mascot_face: String,
    pub anime_greeting: String,
    pub anime_bubble_html: String,
    pub anime_soon_badge: Option<String>,
    pub today_button_label: String,
    pub today_badge_label: String,
    pub prev_month_desc: String,
    pub next_month_desc: String,
    pub next_alarms_heading: String,
    pub all_alarms_button_label: String,
    pub preview_alarms: Vec<AlarmListItem>,
    pub upcoming_summary_text: String,
    pub total_upcoming_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AllAlarmsView {
    pub title: String,
    pub summary_text: String,
    pub close_label: String,
    pub delete_desc: String,
    pub is_anime: bool,
    pub empty_anime_text: String,
    pub groups: Vec<AlarmMonthGroup>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct DaySheetView {
    pub date: LocalDate,
    pub title_long: String,
    pub date_short: String,
    pub has_active_exception: bool,
    pub active_exception_id: Option<String>,
    pub active_exception_banner: Option<String>,
    pub remove_exception_label: String,
    pub swap_shift_heading: String,
    pub swap_as_plan_label: String,
    pub current_override: Option<ShiftType>,
    pub swap_exception_heading: String,
    pub vacation_label: String,
    pub sick_label: String,
    pub training_label: String,
    pub alarms_on_day: Vec<AlarmListItem>,
    pub header_bar_title: String,
    pub header_bar_shift: ShiftType,
    pub status_headline: String,
    pub status_subtitle: String,
    pub single_alarm_chip_label: String,
    pub shift_chip_labels: Vec<String>, // Index 0..3 -> Shift 1..4
    pub default_selected_shift: ShiftType, // Empty = Einzelwecker, sonst 1..4
    pub default_time: WallTime,
    pub single_default_time: WallTime,
    pub shift_default_times: Vec<WallTime>, // Index 0..3 -> Shift 1..4
    pub set_alarm_btn_label: String,
    pub delete_alarm_btn_label: String,
    pub close_btn_label: String,
    pub cancel_btn_label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MinuteChoice {
    pub minutes: u8,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ShiftAlarmRowView {
    pub shift: ShiftType,
    pub label: String,
    pub time: WallTime,
    pub time_text: String,
    pub enabled: bool,
    pub status_text: String,
    pub switch_content_desc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FreeDayAlarmRowView {
    pub title: String,
    pub intro: String,
    pub kind_label: String,
    pub weekdays_heading: String,
    pub time: WallTime,
    pub time_text: String,
    pub enabled: bool,
    pub selected_weekdays: Vec<u8>,
    pub weekday_short_labels: Vec<String>,
    pub status_text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HolidayAlarmRowView {
    pub title: String,
    pub intro: String,
    pub kind_label: String,
    pub time: Option<WallTime>,
    pub time_text: String,
    pub clear_time_label: String,
    pub enabled: bool,
    pub status_text: String,
    pub switch_content_desc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WeckerTabView {
    pub is_anime: bool,
    pub anime_tip_text: String,
    pub per_shift_title: String,
    pub per_shift_intro: String,
    pub single_hint: String,
    pub skip_holidays_label: String,
    pub skip_holidays_for_shifts: bool,
    pub all_alarms_btn_label: String,
    pub shift_rows: Vec<ShiftAlarmRowView>,
    pub holiday_alarm: HolidayAlarmRowView,
    pub free_day: FreeDayAlarmRowView,
    pub behavior_title: String,
    pub snooze_label: String,
    pub snooze_minutes: u8,
    pub snooze_choices: Vec<MinuteChoice>,
    pub pre_alarm_label: String,
    pub pre_alarm_hint: String,
    pub pre_alarm_minutes: u8,
    pub pre_alarm_choices: Vec<MinuteChoice>,
    pub rising_volume_label: String,
    pub rising_volume: bool,
    pub vibrate_only_label: String,
    pub vibrate_only: bool,
    pub ringtone_title: String,
    pub ringtone_hint: String,
    pub uses_custom_ringtone: bool,
    pub ringtone_display_name: String,
    pub ringtone_pick_btn: String,
    pub ringtone_reset_btn: String,
    pub check_title: String,
    pub check_hint: String,
    pub test_alarm_btn: String,
    pub reliability_badge_text: String,
    pub reliability_title: String,
    pub reliability_intro: String,
    pub reliability_all_ok: String,
    pub reliability_open_btn: String,
    pub reliability_power_save_info: String,
    pub reliability_extreme_title: String,
    pub reliability_extreme_html: String,
    pub reliability_extreme_btn: String,
    pub time_sheet_title: String,
    pub time_sheet_hint: String,
    pub time_sheet_apply: String,
    pub time_sheet_cancel: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ExceptionRowView {
    pub id: String,
    pub range_text: String,
    pub type_label: String,
    pub delete_desc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SchichtTabView {
    pub start_title: String,
    pub start_mode: StartMode,
    pub start_date: LocalDate,
    pub iso_year: i32,
    pub iso_week: u8,
    pub weeks_in_iso_year: u8,
    pub kw_options: Vec<String>, // Index 0 -> KW 1 ..
    pub start_label_html: String,
    pub start_range_text: String,
    pub toggle_mode_btn_label: String,

    pub pattern_title: String,
    pub pattern_intro: String,
    pub weeks_label: String,
    pub weeks_count: u8,
    pub pattern: Vec<ShiftType>,
    pub weekday_headers: Vec<String>,
    pub shift_labels: Vec<String>, // Index 0..3 -> Shift 1..4
    pub legend_exception_label: String,
    pub legend_holiday_label: String,
    pub pattern_tip_default: String,
    pub clear_pattern_btn: String,
    pub repeat_label: String,
    pub pattern_repeat: bool,
    pub repeat_hint_text: String,

    pub holidays_title: String,
    pub country_label: String,
    pub country: Country,
    pub country_options: Vec<RegionOption>,
    pub region_field_label: String,
    pub region_code: String,
    pub region_options: Vec<RegionOption>,
    pub country_hint: Option<String>,

    pub exceptions_title: String,
    pub exceptions_hint: String,
    pub exception_from_label: String,
    pub exception_to_label: String,
    pub exception_type_label: String,
    pub exception_add_btn: String,
    pub exception_none_text: String,
    pub vacation_label: String,
    pub sick_label: String,
    pub training_label: String,
    pub exceptions: Vec<ExceptionRowView>,

    pub backup_title: String,
    pub backup_hint: String,
    pub save_profile_btn: String,
    pub load_profile_btn: String,
    pub export_ics_btn: String,
    pub ics_hint: String,

    pub app_title: String,
    pub language_label: String,
    pub language_auto_label: String,
    pub language_setting: String,
    pub languages: Vec<LanguageOption>,
    pub lang_hint: String,
    pub export_lang_btn: String,
    pub import_lang_btn: String,
    pub start_wizard_btn: String,
    pub reset_all_btn: String,
    pub reset_confirm_text: String,
    pub privacy_link_label: String,
    pub licenses_link_label: String,
    pub licenses_title: String,
    pub licenses_intro: String,
    pub update_check_btn: String,
    pub update_auto_label: String,
    pub update_auto_enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct WizardDraft {
    pub kw_year: i32,
    pub kw_num: u8,
    pub weeks_count: u8,
    pub pattern: Vec<ShiftType>,
    pub active_template: Option<String>,
    /// Index 0..3 -> Shift 1..4 (`Free`, `Early`, `Late`, `Night`)
    pub shift_times: Vec<WallTime>,
    /// Index 0..3 -> Shift 1..4 (`Free`, `Early`, `Late`, `Night`)
    pub shift_auto: Vec<bool>,
    pub country: Country,
    pub region_code: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WizardTemplateCard {
    pub id: String,
    pub title: String,
    pub description: String,
    pub is_active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WizardShiftTimeRow {
    pub shift: ShiftType,
    pub label: String,
    pub time: WallTime,
    pub auto_enabled: bool,
    pub auto_label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WizardView {
    pub step: u8, // 0..=3 = Schritte 1..4, 4 = Abschluss
    pub step_indicator_text: String,
    pub title: String,
    pub subtitle: String,
    pub skip_label: String,
    pub back_label: String,
    pub next_label: String,
    pub is_anime: bool,
    pub mascot_face: String,
    pub mascot_text: String,

    // Schritt 0 (Startwoche)
    pub kw_label: String,
    pub year_label: String,
    pub kw_options: Vec<String>,
    pub kw_range_info: String,
    pub current_week_hint: String,

    // Schritt 1 (Rhythmus)
    pub quickstart_heading: String,
    pub customize_heading: String,
    pub weeks_label: String,
    pub templates: Vec<WizardTemplateCard>,
    pub weekday_headers: Vec<String>,
    pub shift_labels: Vec<String>,
    pub cycle_hint: String,

    // Schritt 2 (Weckzeiten)
    pub shift_time_rows: Vec<WizardShiftTimeRow>,
    pub auto_hint: String,
    pub empty_pattern_hint: String,

    // Schritt 3 (Feiertage)
    pub country_label: String,
    pub country_options: Vec<RegionOption>,
    pub region_label: String,
    pub region_options: Vec<RegionOption>,
    pub country_hint: Option<String>,
    pub apply_hint: String,

    // Schritt 4 (Abschluss)
    pub summary_headline: String,
    pub summary_rows: Vec<RegionOption>, // code = linkes Label, label = rechter Wert
    pub summary_tip_html: String,
    pub summary_extreme_html: String,
    pub summary_extreme_btn: String,
    pub summary_later_hint: String,
}

// ============================================================================
// Implementierung der ViewModel-Berechnungen
// ============================================================================

pub fn build_header_and_nav(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> HeaderAndNavView {
    let now_local = local_datetime_at(now_utc_ms, tz);
    let m_idx = now_local.month() - 1;
    let month_short = tr.t(&format!("month.short.{m_idx}"), &[]).to_uppercase();
    let hour = now_local.hour();
    let mascot_face = if !(5..22).contains(&hour) {
        "sleepy"
    } else {
        "happy"
    };
    let theme_icon = match state.theme {
        ThemeMode::System => "🖥️",
        ThemeMode::Light => "☀️",
        ThemeMode::Dark => "🌙",
    };

    HeaderAndNavView {
        cal_day_number: now_local.day().to_string(),
        cal_month_short_upper: month_short,
        theme_icon: theme_icon.to_string(),
        theme_content_desc: tr.t("header.theme", &[]),
        header_mascot_face: mascot_face.to_string(),
        is_anime: state.design == VisualDesign::Anime,
        nav_plan_label: tr.t("nav.plan", &[]),
        nav_wecker_label: tr.t("nav.wecker", &[]),
        nav_schicht_label: tr.t("nav.schicht", &[]),
    }
}

fn to_alarm_list_item(spec: &NextAlarmSpec, tr: &Translator) -> AlarmListItem {
    let day_label = tr.format_local_date("format.day_label", spec.wall_date);
    let eff_time = spec.effective_wall_time();
    let time_text = eff_time.format_hhmm();
    AlarmListItem {
        alarm_key: spec.alarm_key.clone(),
        date: spec.wall_date,
        day_label,
        time: eff_time,
        time_text,
        display_name: spec.display_name.clone(),
        is_auto: spec.is_auto,
    }
}

pub fn build_plan_tab_view(
    state: &AppState,
    year: i32,
    month: u8,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> Result<PlanTabView, CoreError> {
    let calendar = build_month_calendar(state, year, month, now_utc_ms, tz, tr)?;
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let now_local = local_datetime_at(now_utc_ms, tz);
    let today = now_local.date();
    let tomorrow = today.succ_opt();

    let hour = now_local.hour();
    let greet_key = match hour {
        5..=10 => "anime.greet.morning",
        11..=17 => "anime.greet.day",
        18..=21 => "anime.greet.evening",
        _ => "anime.greet.night",
    };
    let anime_greeting = tr.t(greet_key, &[]);

    let (has_next, classic_html, mascot_face, anime_html, soon_badge) =
        if let Some(first) = upcoming.first() {
            let alarm_naive = first.wall_date.to_naive().unwrap_or(today);
            let when_str = if alarm_naive == today {
                tr.t("next.today", &[])
            } else if Some(alarm_naive) == tomorrow {
                tr.t("next.tomorrow", &[])
            } else {
                tr.format_date("format.day_label", alarm_naive)
            };
            let hhmm = first.effective_wall_time().format_hhmm();
            let fmt_time = tr.t("format.time", &[("time", &hhmm)]);

            let classic = format!(
                "⏰ {}",
                tr.t_safe_html(
                    "next.label",
                    &[
                        ("when", &when_str),
                        ("time", &fmt_time),
                        ("name", &first.display_name),
                    ]
                )
            );

            let diff_mins = ((first.trigger_utc_ms - now_utc_ms) / 60_000).max(1);
            let is_night = matches!(
                first.kind,
                AlarmTriggerKind::Shift {
                    shift: ShiftType::Night,
                    ..
                }
            ) || first
                .alarm_key
                .trim_end_matches("#snooze")
                .ends_with("-t4");

            let face = if is_night {
                "sleepy"
            } else if diff_mins < 12 * 60 {
                "excited"
            } else {
                "happy"
            };
            let soon = if diff_mins < 12 * 60 {
                if diff_mins < 60 {
                    Some(tr.t_plural("anime.soon_minutes", diff_mins, &[]))
                } else {
                    Some(tr.t_plural("anime.soon_hours", (diff_mins + 30) / 60, &[]))
                }
            } else {
                None
            };
            let anime = tr.t_safe_html(
                "anime.next",
                &[
                    ("when", &when_str),
                    ("time", &fmt_time),
                    ("name", &first.display_name),
                ],
            );
            (true, classic, face.to_string(), anime, soon)
        } else {
            (
                false,
                format!("⏰ {}", crate::i18n::escape_html(&tr.t("next.none", &[]))),
                "sleepy".to_string(),
                crate::i18n::escape_html(&tr.t("anime.next_none", &[])),
                None,
            )
        };

    let preview_alarms: Vec<AlarmListItem> = upcoming
        .iter()
        .take(3)
        .map(|s| to_alarm_list_item(s, tr))
        .collect();

    let total = upcoming.len();
    let upcoming_summary_text = if let Some(last) = upcoming.last() {
        if total > 1 {
            let mon_short = tr.t(&format!("month.short.{}", last.wall_date.month - 1), &[]);
            let year_str = last.wall_date.year.to_string();
            tr.t_plural(
                "alarm.summary_until",
                total as i64,
                &[("mon", &mon_short), ("year", &year_str)],
            )
        } else {
            tr.t_plural("alarm.count", 1, &[])
        }
    } else {
        String::new()
    };

    Ok(PlanTabView {
        calendar,
        is_anime: state.design == VisualDesign::Anime,
        has_next_alarm: has_next,
        next_alarm_classic_html: classic_html,
        anime_mascot_face: mascot_face,
        anime_greeting,
        anime_bubble_html: anime_html,
        anime_soon_badge: soon_badge,
        today_button_label: tr.t("cal.today", &[]),
        today_badge_label: tr.t("cal.today_badge", &[]),
        prev_month_desc: tr.t("cal.prev_month", &[]),
        next_month_desc: tr.t("cal.next_month", &[]),
        next_alarms_heading: tr.t("plan.next_alarms", &[]),
        all_alarms_button_label: tr.t("alarms.all_btn", &[]),
        preview_alarms,
        upcoming_summary_text,
        total_upcoming_count: total as u32,
    })
}

pub fn build_all_alarms_view(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> AllAlarmsView {
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let summary_text = if upcoming.is_empty() {
        tr.t("alarm.none_set", &[])
    } else {
        tr.t_plural("alarm.set_count", upcoming.len() as i64, &[])
    };

    let mut grouped: BTreeMap<(i32, u8), Vec<AlarmListItem>> = BTreeMap::new();
    for spec in &upcoming {
        grouped
            .entry((spec.wall_date.year, spec.wall_date.month))
            .or_default()
            .push(to_alarm_list_item(spec, tr));
    }

    let groups = grouped
        .into_iter()
        .map(|((y, m), items)| {
            let month_long = tr.t(&format!("month.long.{}", m - 1), &[]);
            let y_str = y.to_string();
            let month_title = tr.t("format.month_year", &[("month", &month_long), ("year", &y_str)]);
            let count = items.len() as u32;
            AlarmMonthGroup {
                month_key: format!("{y:04}-{m:02}"),
                month_title,
                count,
                items,
            }
        })
        .collect();

    AllAlarmsView {
        title: tr.t("alarms.all_title", &[]),
        summary_text,
        close_label: tr.t("common.close", &[]),
        delete_desc: tr.t("alarm.delete", &[]),
        is_anime: state.design == VisualDesign::Anime,
        empty_anime_text: tr.t("anime.empty_alarms", &[]),
        groups,
    }
}

pub fn build_day_sheet_view(
    state: &AppState,
    date: LocalDate,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> Result<DaySheetView, CoreError> {
    let nd = date.to_naive()?;
    let day_info = evaluate_day(state, nd, tr, None);
    let title_long = tr.format_date("format.date_long", nd);
    let date_short = tr.format_date("format.date", nd);
    let ymd = date.format_ymd();

    let (has_ex, ex_id, ex_banner) = if let Some(ref ex) = day_info.exception {
        let ex_lbl = localized_exception_label(ex.kind, ex.custom_label.as_deref(), tr);
        let span = if ex.start_date == ex.end_date {
            tr.format_local_date("format.date", ex.start_date)
        } else {
            format!(
                "{} – {}",
                tr.format_local_date("format.date", ex.start_date),
                tr.format_local_date("format.date", ex.end_date)
            )
        };
        (true, Some(ex.id.clone()), Some(format!("📌 {ex_lbl} ({span})")))
    } else {
        (false, None, None)
    };

    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let alarms_on_day: Vec<AlarmListItem> = upcoming
        .iter()
        .filter(|a| a.wall_date == date)
        .map(|a| to_alarm_list_item(a, tr))
        .collect();

    let (header_bar_title, header_bar_shift, status_headline, status_subtitle) =
        if let Some(first) = alarms_on_day.first() {
            let times_joined = alarms_on_day
                .iter()
                .map(|a| a.time_text.as_str())
                .collect::<Vec<_>>()
                .join(", ");
            let times_fmt = tr.t("format.time", &[("time", &times_joined)]);
            let subtitle = tr.t(
                "sheet.alarm_at",
                &[("date", &date_short), ("times", &times_fmt)],
            );
            let bar_shift = upcoming
                .iter()
                .find(|a| a.alarm_key == first.alarm_key)
                .and_then(|spec| match spec.kind {
                    AlarmTriggerKind::Shift { shift, .. } => Some(shift),
                    _ => None,
                })
                .unwrap_or(ShiftType::Empty);
            (
                first.display_name.clone(),
                bar_shift,
                format!("🔔 {}", tr.t("sheet.alarm_set", &[])),
                subtitle,
            )
        } else {
            (
                format!("⏰ {}", tr.t("sheet.set_title", &[])),
                ShiftType::Empty,
                String::new(),
                tr.t("sheet.choose", &[("date", &date_short)]),
            )
        };

    let shift_chip_labels = vec![
        localized_shift_label(ShiftType::Free, tr),
        localized_shift_label(ShiftType::Early, tr),
        localized_shift_label(ShiftType::Late, tr),
        localized_shift_label(ShiftType::Night, tr),
    ];
    let shift_default_times = vec![
        state.free_shift_alarm.time,
        state.early_shift_alarm.time,
        state.late_shift_alarm.time,
        state.night_shift_alarm.time,
    ];
    let single_default_time = state.free_day_alarm.time;
    let default_selected_shift = day_info.shift;
    let default_time = match default_selected_shift {
        ShiftType::Free => state.free_shift_alarm.time,
        ShiftType::Early => state.early_shift_alarm.time,
        ShiftType::Late => state.late_shift_alarm.time,
        ShiftType::Night => state.night_shift_alarm.time,
        ShiftType::Empty => single_default_time,
    };

    Ok(DaySheetView {
        date,
        title_long,
        date_short,
        has_active_exception: has_ex,
        active_exception_id: ex_id,
        active_exception_banner: ex_banner,
        remove_exception_label: tr.t("swap.remove_exception", &[]),
        swap_shift_heading: tr.t("swap.shift_label", &[]),
        swap_as_plan_label: tr.t("swap.as_plan", &[]),
        current_override: state.day_overrides.get(&ymd).copied(),
        swap_exception_heading: tr.t("swap.exception_label", &[]),
        vacation_label: tr.t("exception.urlaub", &[]),
        sick_label: tr.t("exception.krank", &[]),
        training_label: tr.t("exception.schulung", &[]),
        alarms_on_day,
        header_bar_title,
        header_bar_shift,
        status_headline,
        status_subtitle,
        single_alarm_chip_label: tr.t("alarm.single", &[]),
        shift_chip_labels,
        default_selected_shift,
        default_time,
        single_default_time,
        shift_default_times,
        set_alarm_btn_label: format!("🔔 {}", tr.t("sheet.set_btn", &[])),
        delete_alarm_btn_label: format!("🔕 {}", tr.t("sheet.delete", &[])),
        close_btn_label: tr.t("common.close", &[]),
        cancel_btn_label: tr.t("common.cancel", &[]),
    })
}

fn compute_shift_row_status(
    state: &AppState,
    shift: ShiftType,
    upcoming: &[NextAlarmSpec],
    today: NaiveDate,
    tr: &Translator,
) -> (String, usize) {
    let rule = state.rule_for_shift(shift).unwrap_or(ShiftAlarmRule {
        enabled: false,
        time: WallTime::new(7, 0),
    });
    let count = upcoming
        .iter()
        .filter(|a| {
            a.is_auto
                && matches!(
                    a.kind,
                    AlarmTriggerKind::Shift {
                        shift: s,
                        is_pre_alarm: false
                    } if s == shift
                )
        })
        .count();

    if !rule.enabled {
        return (tr.t("wecker.state_off", &[]), count);
    }
    if count > 0 {
        return (tr.t_plural("wecker.state_count", count as i64, &[]), count);
    }

    let in_pattern = state
        .pattern
        .iter()
        .take(usize::from(state.weeks_count) * 7)
        .any(|&s| s == shift);
    let in_overrides = state.day_overrides.values().any(|&s| s == shift);

    if in_pattern
        && let Some(end_dt) = plan_end_date(state)
        && end_dt < today
    {
        let end_fmt = tr.format_date("format.date", end_dt);
        return (tr.t("wecker.state_plan_ended", &[("date", &end_fmt)]), 0);
    }

    if !in_pattern && !in_overrides {
        let name = localized_shift_label(shift, tr);
        return (tr.t("wecker.state_no_shift_days", &[("shift", &name)]), 0);
    }

    (tr.t("wecker.state_none_due", &[]), 0)
}

fn compute_free_day_status(
    state: &AppState,
    upcoming: &[NextAlarmSpec],
    tr: &Translator,
) -> (String, usize) {
    let count = upcoming
        .iter()
        .filter(|a| a.is_auto && a.kind == AlarmTriggerKind::FreeDay)
        .count();

    if !state.free_day_alarm.enabled {
        return (tr.t("wecker.state_off", &[]), count);
    }
    if state.free_day_alarm.weekdays.is_empty() {
        return (tr.t("wecker.state_no_weekdays", &[]), 0);
    }
    if count > 0 {
        return (tr.t_plural("wecker.state_count", count as i64, &[]), count);
    }
    (tr.t("wecker.state_no_free_days", &[]), 0)
}

fn compute_holiday_status(
    state: &AppState,
    upcoming: &[NextAlarmSpec],
    tr: &Translator,
) -> (String, usize) {
    let count = upcoming
        .iter()
        .filter(|a| a.is_auto && a.kind == AlarmTriggerKind::Holiday)
        .count();

    if !state.holiday_alarm.enabled {
        return (tr.t("wecker.state_off", &[]), count);
    }
    if state.holiday_alarm.time.is_none() {
        return (tr.t("holiday_alarm.state_silent", &[]), 0);
    }
    if count > 0 {
        return (tr.t_plural("wecker.state_count", count as i64, &[]), count);
    }
    (tr.t("wecker.state_none_due", &[]), 0)
}

pub fn build_holiday_toggle_toast(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> String {
    let name = tr.t("holiday_alarm.kind", &[]);
    if !state.holiday_alarm.enabled {
        return tr.t("wecker.toast_off", &[("name", &name)]);
    }
    if state.holiday_alarm.time.is_none() {
        return tr.t("holiday_alarm.toast_silent", &[]);
    }
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let (_, count) = compute_holiday_status(state, &upcoming, tr);
    if count > 0 {
        return tr.t_plural("wecker.toast_count", count as i64, &[("name", &name)]);
    }
    tr.t("wecker.toast_none_due", &[("name", &name)])
}

pub fn build_shift_toggle_toast(
    state: &AppState,
    shift: ShiftType,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> String {
    let name = localized_shift_label(shift, tr);
    let rule = state.rule_for_shift(shift).unwrap_or(ShiftAlarmRule {
        enabled: false,
        time: WallTime::new(7, 0),
    });
    if !rule.enabled {
        return tr.t("wecker.toast_off", &[("name", &name)]);
    }
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let today = local_date_at(now_utc_ms, tz);
    let (_, count) = compute_shift_row_status(state, shift, &upcoming, today, tr);
    if count > 0 {
        return tr.t_plural("wecker.toast_count", count as i64, &[("name", &name)]);
    }
    let in_pattern = state
        .pattern
        .iter()
        .take(usize::from(state.weeks_count) * 7)
        .any(|&s| s == shift);
    let in_overrides = state.day_overrides.values().any(|&s| s == shift);
    if in_pattern
        && let Some(end_dt) = plan_end_date(state)
        && end_dt < today
    {
        let end_fmt = tr.format_date("format.date", end_dt);
        return tr.t(
            "wecker.toast_plan_ended",
            &[("date", &end_fmt), ("name", &name)],
        );
    }
    if !in_pattern && !in_overrides {
        return tr.t("wecker.toast_no_shift_days", &[("name", &name)]);
    }
    tr.t("wecker.toast_none_due", &[("name", &name)])
}

pub fn build_free_day_toggle_toast(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> String {
    let name = tr.t("free.kind", &[]);
    if !state.free_day_alarm.enabled {
        return tr.t("wecker.toast_off", &[("name", &name)]);
    }
    if state.free_day_alarm.weekdays.is_empty() {
        return tr.t("wecker.toast_no_weekdays", &[("name", &name)]);
    }
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let (_, count) = compute_free_day_status(state, &upcoming, tr);
    if count > 0 {
        return tr.t_plural("wecker.toast_count", count as i64, &[("name", &name)]);
    }
    tr.t("wecker.toast_no_free_days", &[])
}

pub fn build_wecker_tab_view(
    state: &AppState,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> WeckerTabView {
    let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
    let today = local_date_at(now_utc_ms, tz);

    let shift_rows = [
        ShiftType::Free,
        ShiftType::Early,
        ShiftType::Late,
        ShiftType::Night,
    ]
    .into_iter()
    .map(|shift| {
        let rule = state.rule_for_shift(shift).unwrap();
        let label = localized_shift_label(shift, tr);
        let (status_text, _) = compute_shift_row_status(state, shift, &upcoming, today, tr);
        let switch_desc = tr.t("wecker.auto_aria", &[("name", &label)]);
        ShiftAlarmRowView {
            shift,
            label,
            time: rule.time,
            time_text: rule.time.format_hhmm(),
            enabled: rule.enabled,
            status_text,
            switch_content_desc: switch_desc,
        }
    })
    .collect();

    let (free_status, _) = compute_free_day_status(state, &upcoming, tr);
    let (holiday_status, _) = compute_holiday_status(state, &upcoming, tr);
    let holiday_kind_label = tr.t("holiday_alarm.kind", &[]);
    let holiday_time_text = state
        .holiday_alarm
        .time
        .map(WallTime::format_hhmm)
        .unwrap_or_else(|| tr.t("holiday_alarm.no_time", &[]));
    let weekday_short_labels = (0..7)
        .map(|i| tr.t(&format!("weekday.short.{i}"), &[]))
        .collect();

    let snooze_choices = ALLOWED_SNOOZE_MINUTES
        .iter()
        .map(|&m| MinuteChoice {
            minutes: m,
            label: tr.t_plural("behavior.minutes", i64::from(m), &[]),
        })
        .collect();

    let pre_alarm_choices = ALLOWED_PRE_ALARM_MINUTES
        .iter()
        .map(|&m| {
            let label = if m == 0 {
                tr.t("behavior.pre_off", &[])
            } else {
                let m_str = m.to_string();
                tr.t("behavior.pre_before", &[("n", &m_str)])
            };
            MinuteChoice { minutes: m, label }
        })
        .collect();

    let uses_custom_ring = state.behavior.custom_ringtone_uri.is_some();
    let ringtone_display_name = if uses_custom_ring {
        state
            .behavior
            .custom_ringtone_name
            .clone()
            .unwrap_or_else(|| tr.t("ringtone.custom", &[]))
    } else {
        tr.t("ringtone.default", &[])
    };

    WeckerTabView {
        is_anime: state.design == VisualDesign::Anime,
        anime_tip_text: tr.t("anime.wecker_tip", &[]),
        per_shift_title: tr.t("wecker.per_shift_title", &[]),
        per_shift_intro: tr.t("wecker.per_shift_intro", &[]),
        single_hint: tr.t("wecker.single_hint", &[]),
        skip_holidays_label: tr.t("wecker.skip_holidays", &[]),
        skip_holidays_for_shifts: state.skip_holidays_for_shifts,
        all_alarms_btn_label: tr.t("alarms.all_btn", &[]),
        shift_rows,
        holiday_alarm: HolidayAlarmRowView {
            title: tr.t("holiday_alarm.title", &[]),
            intro: tr.t("holiday_alarm.intro", &[]),
            kind_label: holiday_kind_label.clone(),
            time: state.holiday_alarm.time,
            time_text: holiday_time_text,
            clear_time_label: tr.t("holiday_alarm.clear_time", &[]),
            enabled: state.holiday_alarm.enabled,
            status_text: holiday_status,
            switch_content_desc: tr.t("wecker.auto_aria", &[("name", &holiday_kind_label)]),
        },
        free_day: FreeDayAlarmRowView {
            title: tr.t("free.title", &[]),
            intro: tr.t("free.intro", &[]),
            kind_label: tr.t("free.kind", &[]),
            weekdays_heading: tr.t("free.weekdays", &[]),
            time: state.free_day_alarm.time,
            time_text: state.free_day_alarm.time.format_hhmm(),
            enabled: state.free_day_alarm.enabled,
            selected_weekdays: state.free_day_alarm.weekdays.clone(),
            weekday_short_labels,
            status_text: free_status,
        },
        behavior_title: tr.t("behavior.title", &[]),
        snooze_label: tr.t("behavior.snooze", &[]),
        snooze_minutes: state.behavior.snooze_minutes,
        snooze_choices,
        pre_alarm_label: tr.t("behavior.pre", &[]),
        pre_alarm_hint: tr.t("behavior.pre_hint", &[]),
        pre_alarm_minutes: state.pre_alarm_minutes,
        pre_alarm_choices,
        rising_volume_label: tr.t("behavior.rising_long", &[]),
        rising_volume: state.behavior.rising_volume,
        vibrate_only_label: tr.t("behavior.vibrate_long", &[]),
        vibrate_only: state.behavior.vibrate_only,
        ringtone_title: tr.t("ringtone.title", &[]),
        ringtone_hint: tr.t("ringtone.hint", &[]),
        uses_custom_ringtone: uses_custom_ring,
        ringtone_display_name,
        ringtone_pick_btn: tr.t("ringtone.pick", &[]),
        ringtone_reset_btn: tr.t("ringtone.reset_btn", &[]),
        check_title: tr.t("check.title", &[]),
        check_hint: tr.t("check.hint", &[]),
        test_alarm_btn: tr.t("check.test_btn", &[]),
        reliability_badge_text: tr.t("rel.badge", &[]),
        reliability_title: tr.t("rel.title", &[]),
        reliability_intro: tr.t("rel.intro", &[]),
        reliability_all_ok: tr.t("rel.all_ok", &[]),
        reliability_open_btn: tr.t("rel.open", &[]),
        reliability_power_save_info: tr.t("rel.power_save", &[]),
        reliability_extreme_title: tr.t("rel.extreme_title", &[]),
        reliability_extreme_html: tr.t_safe_html("rel.extreme_text", &[]),
        reliability_extreme_btn: tr.t("rel.extreme_btn", &[]),
        time_sheet_title: tr.t("time.title", &[]),
        time_sheet_hint: tr.t("time.hint", &[]),
        time_sheet_apply: tr.t("time.apply", &[]),
        time_sheet_cancel: tr.t("common.cancel", &[]),
    }
}

pub fn build_schicht_tab_view(
    state: &AppState,
    custom_lang: Option<&crate::i18n::LangTable>,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> SchichtTabView {
    let today = local_date_at(now_utc_ms, tz);
    let start_naive = state
        .start_date
        .and_then(|d| d.to_naive().ok())
        .unwrap_or(today);
    let start_monday = monday_of_week(start_naive);
    let start_sunday = start_monday
        .checked_add_days(chrono::Days::new(6))
        .unwrap_or(start_monday);

    let iso = start_monday.iso_week();
    let iso_year = iso.year();
    let iso_week = iso.week() as u8;
    let weeks_in_year = iso_weeks_in_year(iso_year);
    let kw_options: Vec<String> = (1..=weeks_in_year)
        .map(|w| {
            let w_str = w.to_string();
            tr.t("start.kw", &[("n", &w_str)])
        })
        .collect();

    let mon_short = tr.t("weekday.short.0", &[]);
    let sun_short = tr.t("weekday.short.6", &[]);
    let from_fmt = tr.format_date("format.date", start_monday);
    let to_fmt = tr.format_date("format.date", start_sunday);

    let (start_label_html, start_range_text, toggle_mode_btn_label) = match state.start_mode {
        StartMode::IsoWeek => (
            crate::i18n::escape_html(&tr.t("start.label_kw", &[])),
            tr.t(
                "start.range",
                &[
                    ("mon", &mon_short),
                    ("sun", &sun_short),
                    ("from", &from_fmt),
                    ("to", &to_fmt),
                ],
            ),
            tr.t("start.mode_date", &[]),
        ),
        StartMode::ExactDate => {
            let kw_txt = tr.t("start.kw", &[("n", &iso_week.to_string())]);
            let year_suffix = if iso_year != start_naive.year() {
                format!(" {iso_year}")
            } else {
                String::new()
            };
            (
                tr.t_safe_html(
                    "start.label_date",
                    &[("kw", &kw_txt), ("year", &year_suffix)],
                ),
                tr.t(
                    "start.range_date",
                    &[
                        ("mon", &mon_short),
                        ("sun", &sun_short),
                        ("from", &from_fmt),
                        ("to", &to_fmt),
                    ],
                ),
                tr.t("start.mode_kw", &[]),
            )
        }
    };

    let weekday_headers = (0..7)
        .map(|i| tr.t(&format!("weekday.short.{i}"), &[]))
        .collect();
    let shift_labels = vec![
        localized_shift_label(ShiftType::Free, tr),
        localized_shift_label(ShiftType::Early, tr),
        localized_shift_label(ShiftType::Late, tr),
        localized_shift_label(ShiftType::Night, tr),
    ];
    let shifts_joined = shift_labels.join(" / ");
    let pattern_tip_default = format!(
        "{} {}",
        tr.t("pattern.tip", &[("shifts", &shifts_joined)]),
        tr.t("pattern.drag_tip", &[])
    );

    let wc_str = state.weeks_count.to_string();
    let repeat_hint_text = if state.pattern_repeat {
        tr.t("pattern.repeat_on", &[("n", &wc_str)])
    } else if let Some(end_dt) = plan_end_date(state) {
        let end_fmt = tr.format_date("format.date", end_dt);
        tr.t("pattern.repeat_off", &[("n", &wc_str), ("date", &end_fmt)])
    } else {
        tr.t("pattern.repeat_off_nodate", &[("n", &wc_str)])
    };

    let country_options = [Country::De, Country::At, Country::Ch]
        .into_iter()
        .map(|c| RegionOption {
            code: c.code().to_string(),
            label: tr.t(c.i18n_key(), &[]),
        })
        .collect();
    let region_options = localized_regions(state.country, tr);
    let region_field_label = if state.country == Country::Ch {
        tr.t("holidays.canton_label", &[])
    } else {
        tr.t("holidays.state_label", &[])
    };
    let country_hint = match state.country {
        Country::At => Some(tr.t("holidays.hint_at", &[])),
        Country::Ch => Some(tr.t("holidays.hint_ch", &[])),
        Country::De => None,
    };

    let delete_desc = tr.t("exceptions.delete", &[]);
    let mut sorted_ex = state.exceptions.clone();
    sorted_ex.sort_by_key(|e| e.start_date);
    let exceptions = sorted_ex
        .into_iter()
        .map(|ex| {
            let range_text = if ex.start_date == ex.end_date {
                tr.format_local_date("format.date", ex.start_date)
            } else {
                format!(
                    "{} – {}",
                    tr.format_local_date("format.date", ex.start_date),
                    tr.format_local_date("format.date", ex.end_date)
                )
            };
            let type_label = localized_exception_label(ex.kind, ex.custom_label.as_deref(), tr);
            ExceptionRowView {
                id: ex.id,
                range_text,
                type_label,
                delete_desc: delete_desc.clone(),
            }
        })
        .collect();

    let mut languages = list_available_languages(custom_lang);
    for lang in &mut languages {
        if lang.code == "custom" {
            lang.display_name =
                tr.t("app.lang_custom_name", &[("name", &lang.display_name)]);
        }
    }

    SchichtTabView {
        start_title: tr.t("start.title", &[]),
        start_mode: state.start_mode,
        start_date: LocalDate::from_naive(start_naive),
        iso_year,
        iso_week,
        weeks_in_iso_year: weeks_in_year,
        kw_options,
        start_label_html,
        start_range_text,
        toggle_mode_btn_label,

        pattern_title: tr.t("pattern.title", &[]),
        pattern_intro: tr.t("pattern.intro", &[]),
        weeks_label: tr.t("pattern.weeks", &[]),
        weeks_count: state.weeks_count,
        pattern: state
            .pattern
            .iter()
            .copied()
            .take(usize::from(state.weeks_count) * 7)
            .collect(),
        weekday_headers,
        shift_labels,
        legend_exception_label: tr.t("legend.exception", &[]),
        legend_holiday_label: tr.t("legend.holiday", &[]),
        pattern_tip_default,
        clear_pattern_btn: tr.t("pattern.clear", &[]),
        repeat_label: tr.t("pattern.repeat", &[]),
        pattern_repeat: state.pattern_repeat,
        repeat_hint_text,

        holidays_title: tr.t("holidays.title", &[]),
        country_label: tr.t("holidays.country_label", &[]),
        country: state.country,
        country_options,
        region_field_label,
        region_code: state.region_code.clone(),
        region_options,
        country_hint,

        exceptions_title: tr.t("exceptions.title", &[]),
        exceptions_hint: tr.t("exceptions.hint", &[]),
        exception_from_label: tr.t("exceptions.from", &[]),
        exception_to_label: tr.t("exceptions.to", &[]),
        exception_type_label: tr.t("exceptions.type", &[]),
        exception_add_btn: tr.t("exceptions.add", &[]),
        exception_none_text: tr.t("exceptions.none", &[]),
        vacation_label: tr.t("exception.urlaub", &[]),
        sick_label: tr.t("exception.krank", &[]),
        training_label: tr.t("exception.schulung", &[]),
        exceptions,

        backup_title: tr.t("backup.title", &[]),
        backup_hint: tr.t("backup.hint", &[]),
        save_profile_btn: tr.t("backup.save_profile", &[]),
        load_profile_btn: tr.t("backup.load_profile", &[]),
        export_ics_btn: tr.t("backup.export_ics", &[]),
        ics_hint: tr.t("backup.ics_hint", &[]),

        app_title: tr.t("app.title", &[]),
        language_label: tr.t("app.language", &[]),
        language_auto_label: tr.t("app.lang_auto", &[]),
        language_setting: state.language_setting.clone(),
        languages,
        lang_hint: tr.t("app.lang_hint", &[]),
        export_lang_btn: tr.t("app.lang_export", &[]),
        import_lang_btn: tr.t("app.lang_import", &[]),
        start_wizard_btn: tr.t("app.start_wizard", &[]),
        reset_all_btn: tr.t("app.reset", &[]),
        reset_confirm_text: tr.t("app.reset_confirm", &[]),
        privacy_link_label: tr.t("app.privacy", &[]),
        licenses_link_label: tr.t("lic.link", &[]),
        licenses_title: tr.t("lic.title", &[]),
        licenses_intro: tr.t("lic.intro", &[]),
        update_check_btn: tr.t("update.check_btn", &[]),
        update_auto_label: tr.t("update.auto_label", &[]),
        update_auto_enabled: state.auto_check_updates,
    }
}

// ============================================================================
// Einrichtungs-Assistent (Wizard) Logik
// ============================================================================

pub fn create_initial_wizard_draft(state: &AppState, now_utc_ms: i64, tz: Tz) -> WizardDraft {
    let today = local_date_at(now_utc_ms, tz);
    let start = state
        .start_date
        .and_then(|d| d.to_naive().ok())
        .unwrap_or(today);
    let monday = monday_of_week(start);
    let iso = monday.iso_week();
    let weeks_count = state.weeks_count.clamp(1, MAX_WEEKS);
    let mut pattern: Vec<ShiftType> = state
        .pattern
        .iter()
        .copied()
        .take(usize::from(weeks_count) * 7)
        .collect();
    pattern.resize(usize::from(weeks_count) * 7, ShiftType::Empty);

    let shift_times = vec![
        state.free_shift_alarm.time,
        state.early_shift_alarm.time,
        state.late_shift_alarm.time,
        state.night_shift_alarm.time,
    ];
    let shift_auto = [
        ShiftType::Free,
        ShiftType::Early,
        ShiftType::Late,
        ShiftType::Night,
    ]
    .into_iter()
    .map(|st| {
        if pattern.contains(&st) {
            state.rule_for_shift(st).is_some_and(|r| r.enabled)
        } else {
            st != ShiftType::Free
        }
    })
    .collect();

    WizardDraft {
        kw_year: iso.year(),
        kw_num: iso.week() as u8,
        weeks_count,
        pattern,
        active_template: None,
        shift_times,
        shift_auto,
        country: state.country,
        region_code: sanitize_region(state.country, &state.region_code),
    }
}

pub fn apply_template_to_wizard_draft(mut draft: WizardDraft, template_id: &str) -> WizardDraft {
    match template_id {
        "fs" => {
            draft.weeks_count = 2;
            draft.pattern = vec![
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
            ];
            draft.active_template = Some("fs".to_string());
        }
        "fsn" => {
            draft.weeks_count = 3;
            draft.pattern = vec![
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
                ShiftType::Night,
                ShiftType::Night,
                ShiftType::Night,
                ShiftType::Night,
                ShiftType::Night,
                ShiftType::Free,
                ShiftType::Free,
            ];
            draft.active_template = Some("fsn".to_string());
        }
        "leer" => {
            draft.pattern = vec![ShiftType::Empty; usize::from(draft.weeks_count) * 7];
            draft.active_template = Some("leer".to_string());
        }
        _ => {}
    }
    draft
}

pub fn commit_wizard_draft_to_state(state: &mut AppState, draft: &WizardDraft) -> Result<(), CoreError> {
    let max_kw = iso_weeks_in_year(draft.kw_year);
    let kw = draft.kw_num.clamp(1, max_kw);
    let monday = monday_of_iso_week(draft.kw_year, kw)?;
    let new_start = LocalDate::from_naive(monday);

    let current_monday = state
        .start_date
        .and_then(|d| d.to_naive().ok())
        .map(monday_of_week)
        .map(LocalDate::from_naive);
    if current_monday != Some(new_start) {
        state.start_mode = StartMode::IsoWeek;
        state.start_date = Some(new_start);
    }

    let wc = draft.weeks_count.clamp(1, MAX_WEEKS);
    state.weeks_count = wc;
    let mut pat = draft.pattern.clone();
    pat.resize(usize::from(wc) * 7, ShiftType::Empty);
    state.pattern = pat;

    state.country = draft.country;
    state.region_code = if is_valid_region(draft.country, &draft.region_code) {
        draft.region_code.clone()
    } else {
        draft.country.default_region().to_string()
    };

    // Nur die im Muster vertretenen Schichten übernehmen (und suppressed_keys nur leeren, wenn sich der Schalter auf `true` ändert!)
    for (idx, shift) in [
        ShiftType::Free,
        ShiftType::Early,
        ShiftType::Late,
        ShiftType::Night,
    ]
    .into_iter()
    .enumerate()
    {
        if !state.pattern.contains(&shift) {
            continue;
        }
        let mut cur = state.rule_for_shift(shift).unwrap();
        if let Some(&new_time) = draft.shift_times.get(idx)
            && new_time.to_naive().is_ok()
        {
            cur.time = new_time;
        }
        if let Some(&new_auto) = draft.shift_auto.get(idx)
            && new_auto != cur.enabled
        {
            cur.enabled = new_auto;
            if new_auto {
                let suffix = format!("-t{}", shift.to_v1_code());
                state.suppressed_keys.retain(|k| !k.ends_with(&suffix));
            }
        }
        state.set_rule_for_shift(shift, cur);
    }

    state.wizard_done = true;
    Ok(())
}

pub fn build_wizard_view(
    state: &AppState,
    draft: &WizardDraft,
    step: u8,
    now_utc_ms: i64,
    tz: Tz,
    tr: &Translator,
) -> WizardView {
    let clamped_step = step.min(4);
    let done = clamped_step >= 4;

    let step_indicator_text = if done {
        tr.t("wiz.done_step", &[])
    } else {
        let s_str = (clamped_step + 1).to_string();
        tr.t("wiz.step", &[("n", &s_str), ("total", "4")])
    };
    let next_label = if done {
        tr.t("wiz.to_plan", &[])
    } else if clamped_step == 3 {
        tr.t("wiz.apply", &[])
    } else {
        tr.t("wiz.next", &[])
    };

    let (title, subtitle, mascot_face, mascot_key) = match clamped_step {
        0 => (
            tr.t("wiz.s1_title", &[]),
            tr.t("wiz.s1_sub", &[]),
            "wink",
            "anime.wiz.s1",
        ),
        1 => (
            tr.t("wiz.s2_title", &[]),
            tr.t("wiz.s2_sub", &[]),
            "happy",
            "anime.wiz.s2",
        ),
        2 => (
            tr.t("wiz.s3_title", &[]),
            tr.t("wiz.s3_sub", &[]),
            "happy",
            "anime.wiz.s3",
        ),
        3 => (
            tr.t("wiz.s4_title", &[]),
            tr.t("wiz.s4_sub", &[]),
            "happy",
            "anime.wiz.s4",
        ),
        _ => (
            tr.t("wiz.done_title", &[]),
            tr.t("wiz.done_sub", &[]),
            "excited",
            "anime.wiz.done",
        ),
    };

    let max_kw = iso_weeks_in_year(draft.kw_year);
    let kw_options: Vec<String> = (1..=max_kw)
        .map(|w| tr.t("start.kw", &[("n", &w.to_string())]))
        .collect();
    let kw_monday = monday_of_iso_week(draft.kw_year, draft.kw_num.clamp(1, max_kw))
        .unwrap_or_else(|_| local_date_at(now_utc_ms, tz));
    let kw_sunday = kw_monday
        .checked_add_days(chrono::Days::new(6))
        .unwrap_or(kw_monday);
    let mon_s = tr.t("weekday.short.0", &[]);
    let sun_s = tr.t("weekday.short.6", &[]);
    let from_s = tr.format_date("format.date_short", kw_monday);
    let to_s = tr.format_date("format.date_short", kw_sunday);
    let kw_range_info = format!(
        "{} {}",
        tr.t(
            "wiz.range",
            &[
                ("mon", &mon_s),
                ("sun", &sun_s),
                ("from", &from_s),
                ("to", &to_s)
            ]
        ),
        draft.kw_year
    );

    let today = local_date_at(now_utc_ms, tz);
    let cur_iso = today.iso_week();
    let cur_kw_txt = tr.t("start.kw", &[("n", &cur_iso.week().to_string())]);
    let current_week_hint = tr.t(
        "wiz.current_week",
        &[("kw", &cur_kw_txt), ("year", &cur_iso.year().to_string())],
    );

    let templates = ["fs", "fsn", "leer"]
        .into_iter()
        .map(|id| WizardTemplateCard {
            id: id.to_string(),
            title: tr.t(&format!("wiz.tpl.{id}.name"), &[]),
            description: tr.t(&format!("wiz.tpl.{id}.desc"), &[]),
            is_active: draft.active_template.as_deref() == Some(id),
        })
        .collect();

    let weekday_headers = (0..7)
        .map(|i| tr.t(&format!("weekday.short.{i}"), &[]))
        .collect();
    let shift_labels = vec![
        localized_shift_label(ShiftType::Free, tr),
        localized_shift_label(ShiftType::Early, tr),
        localized_shift_label(ShiftType::Late, tr),
        localized_shift_label(ShiftType::Night, tr),
    ];
    let cycle_str = [
        tr.t("wiz.cycle_empty", &[]),
        shift_labels[0].clone(),
        shift_labels[1].clone(),
        shift_labels[2].clone(),
        shift_labels[3].clone(),
    ]
    .join(" → ");
    let cycle_hint = format!(
        "{} {}",
        tr.t("wiz.cycle_hint", &[("cycle", &cycle_str)]),
        tr.t("pattern.drag_tip", &[])
    );

    let auto_lbl = tr.t("wiz.auto", &[]);
    // Reihenfolge wie in v1.21: Früh (2), Spät (3), Nacht (4), Frei (1)
    let mut shift_time_rows = Vec::new();
    for shift in [
        ShiftType::Early,
        ShiftType::Late,
        ShiftType::Night,
        ShiftType::Free,
    ] {
        if draft.pattern.contains(&shift) {
            let idx = usize::from(shift.to_v1_code() - 1);
            let time = draft
                .shift_times
                .get(idx)
                .copied()
                .unwrap_or(WallTime::new(7, 0));
            let auto_en = draft.shift_auto.get(idx).copied().unwrap_or(false);
            shift_time_rows.push(WizardShiftTimeRow {
                shift,
                label: localized_shift_label(shift, tr),
                time,
                auto_enabled: auto_en,
                auto_label: auto_lbl.clone(),
            });
        }
    }

    let country_options = [Country::De, Country::At, Country::Ch]
        .into_iter()
        .map(|c| RegionOption {
            code: c.code().to_string(),
            label: tr.t(c.i18n_key(), &[]),
        })
        .collect();
    let region_options = localized_regions(draft.country, tr);
    let region_label = if draft.country == Country::Ch {
        tr.t("wiz.canton_label", &[])
    } else {
        tr.t("wiz.state_label", &[])
    };
    let country_hint = match draft.country {
        Country::At => Some(tr.t("holidays.hint_at", &[])),
        Country::Ch => Some(tr.t("holidays.hint_ch", &[])),
        Country::De => None,
    };

    // Abschluss-Zusammenfassung (Schritt 4, liest aus dem bereits übernommenen `state`)
    let mut summary_headline = String::new();
    let mut summary_rows = Vec::new();
    if done {
        let upcoming = collect_upcoming_alarms(state, now_utc_ms, tz, DEFAULT_HORIZON_DAYS, tr);
        summary_headline = if let Some(first) = upcoming.first() {
            let day_l = tr.format_local_date("format.day_label", first.wall_date);
            let time_l = first.effective_wall_time().format_hhmm();
            tr.t_plural(
                "wiz.sum_head",
                upcoming.len() as i64,
                &[("day", &day_l), ("time", &time_l)],
            )
        } else {
            tr.t("alarm.none_set_short", &[])
        };

        let st_mon = state
            .start_date
            .and_then(|d| d.to_naive().ok())
            .map(monday_of_week)
            .unwrap_or(today);
        let st_sun = st_mon
            .checked_add_days(chrono::Days::new(6))
            .unwrap_or(st_mon);
        let st_kw = tr.t("start.kw", &[("n", &st_mon.iso_week().week().to_string())]);
        let st_range = tr.t(
            "wiz.range",
            &[
                ("mon", &mon_s),
                ("sun", &sun_s),
                ("from", &tr.format_date("format.date_short", st_mon)),
                ("to", &tr.format_date("format.date_short", st_sun)),
            ],
        );
        summary_rows.push(RegionOption {
            code: tr.t("wiz.sum_start", &[]),
            label: format!("{st_kw} · {st_range}"),
        });
        summary_rows.push(RegionOption {
            code: tr.t("wiz.sum_pattern", &[]),
            label: tr.t_plural("wiz.sum_weeks", i64::from(state.weeks_count), &[]),
        });

        let mut alarm_parts = Vec::new();
        for shift in [
            ShiftType::Early,
            ShiftType::Late,
            ShiftType::Night,
            ShiftType::Free,
        ] {
            if state.pattern.contains(&shift) {
                let rule = state.rule_for_shift(shift).unwrap();
                if shift == ShiftType::Free && !rule.enabled {
                    continue;
                }
                let mut part = format!(
                    "{} {}",
                    localized_shift_label(shift, tr),
                    rule.time.format_hhmm()
                );
                if !rule.enabled {
                    part.push(' ');
                    part.push_str(&tr.t("wiz.sum_off", &[]));
                }
                alarm_parts.push(part);
            }
        }
        let alarms_val = if alarm_parts.is_empty() {
            tr.t("wiz.sum_none", &[])
        } else {
            alarm_parts.join(" · ")
        };
        summary_rows.push(RegionOption {
            code: tr.t("wiz.sum_alarms", &[]),
            label: alarms_val,
        });

        let reg_name = localized_regions(state.country, tr)
            .into_iter()
            .find(|r| r.code == state.region_code)
            .map(|r| r.label)
            .unwrap_or_else(|| state.region_code.clone());
        summary_rows.push(RegionOption {
            code: tr.t("wiz.sum_holidays", &[]),
            label: format!("{} · {}", tr.t(state.country.i18n_key(), &[]), reg_name),
        });
    }

    WizardView {
        step: clamped_step,
        step_indicator_text,
        title,
        subtitle,
        skip_label: tr.t("wiz.skip", &[]),
        back_label: tr.t("wiz.back", &[]),
        next_label,
        is_anime: state.design == VisualDesign::Anime,
        mascot_face: mascot_face.to_string(),
        mascot_text: tr.t(mascot_key, &[]),
        kw_label: tr.t("wiz.kw_label", &[]),
        year_label: tr.t("wiz.year", &[]),
        kw_options,
        kw_range_info,
        current_week_hint,
        quickstart_heading: tr.t("wiz.quickstart", &[]),
        customize_heading: tr.t("wiz.customize", &[]),
        weeks_label: tr.t("pattern.weeks", &[]),
        templates,
        weekday_headers,
        shift_labels,
        cycle_hint,
        shift_time_rows,
        auto_hint: tr.t("wiz.auto_hint", &[]),
        empty_pattern_hint: tr.t("wiz.empty_pattern", &[]),
        country_label: tr.t("wiz.country_label", &[]),
        country_options,
        region_label,
        region_options,
        country_hint,
        apply_hint: tr.t("wiz.apply_hint", &[]),
        summary_headline,
        summary_rows,
        summary_tip_html: tr.t_safe_html("wiz.tip", &[]),
        summary_extreme_html: tr.t_safe_html("wiz.extreme", &[]),
        summary_extreme_btn: tr.t("rel.extreme_btn", &[]),
        summary_later_hint: tr.t("wiz.later", &[]),
    }
}
