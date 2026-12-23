//! Zeitzonen- und Zeitumstellungs-sichere Zeitberechnung (`chrono` + `chrono-tz`).
//!
//! Alle Schichten und Weckzeiten werden als lokale Wanduhrzeit (`NaiveDate` + `NaiveTime`)
//! geführt und erst an der Systemgrenze (`AlarmManager`) über die IANA-Zeitzone aufgelöst.

use chrono::{Datelike, Days, LocalResult, NaiveDate, NaiveDateTime, NaiveTime, TimeDelta, TimeZone};
use chrono_tz::Tz;

use crate::model::{CoreError, DstResolution, LocalDate, WallTime};

/// Aufgelöster UTC-Zeitpunkt inklusive Information zur DST-Behandlung.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResolvedWallClock {
    pub utc_ms: i64,
    pub effective_date: LocalDate,
    pub effective_time: WallTime,
    pub dst_resolution: DstResolution,
}

/// Parst eine IANA-Zeitzonenkennung (z. B. `"Europe/Berlin"` aus `TimeZone.getDefault().id`)
/// inklusive Fallback für feste Android-Offset-Kennungen wie `"GMT+01:00"` oder `"UTC-05:00"`.
pub fn parse_tz(tz_id: &str) -> Result<Tz, CoreError> {
    let trimmed = tz_id.trim();
    if let Ok(tz) = trimmed.parse::<Tz>() {
        return Ok(tz);
    }
    if let Some(etc_tz) = parse_fixed_gmt_offset_tz(trimmed) {
        return Ok(etc_tz);
    }
    Err(CoreError::InvalidTimeZone {
        tz_id: tz_id.to_string(),
    })
}

fn parse_fixed_gmt_offset_tz(raw: &str) -> Option<Tz> {
    let rest = raw
        .strip_prefix("GMT")
        .or_else(|| raw.strip_prefix("UTC"))?;
    if rest.is_empty() {
        return Some(chrono_tz::Etc::GMT);
    }
    let sign = rest.as_bytes().first().copied()?;
    if sign != b'+' && sign != b'-' {
        return None;
    }
    let digits = &rest[1..];
    let (h_str, m_str) = match digits.split_once(':') {
        Some((h, m)) => (h, m),
        None if digits.len() == 4 => (&digits[..2], &digits[2..]),
        None => (digits, "00"),
    };
    let hours: u8 = h_str.parse().ok()?;
    let mins: u8 = m_str.parse().ok()?;
    if mins != 0 {
        return None;
    }
    if hours == 0 {
        return Some(chrono_tz::Etc::GMT);
    }
    // POSIX/IANA-Konvention: Etc/GMT-1 entspricht UTC+01:00, Etc/GMT+5 entspricht UTC-05:00.
    let posix_name = if sign == b'+' {
        format!("Etc/GMT-{hours}")
    } else {
        format!("Etc/GMT+{hours}")
    };
    posix_name.parse::<Tz>().ok()
}

/// Rechnet ein lokales Wanduhr-Datum + Uhrzeit in der gegebenen IANA-Zeitzone
/// deterministisch und Zeitumstellungs-sicher in UTC-Millisekunden um:
/// - `LocalResult::Single(dt)` -> exakter Zeitpunkt
/// - `LocalResult::Ambiguous(earliest, _latest)` -> früheres Auftreten (Herbst-Zeitumstellung)
/// - `LocalResult::None` -> rückt auf den ersten gültigen lokalen Zeitpunkt nach dem Sprung vor (Frühjahrs-Zeitumstellung)
pub fn resolve_wall_clock_to_utc_ms(
    date: NaiveDate,
    time: NaiveTime,
    tz: Tz,
) -> ResolvedWallClock {
    let naive = NaiveDateTime::new(date, time);
    match tz.from_local_datetime(&naive) {
        LocalResult::Single(dt) => ResolvedWallClock {
            utc_ms: dt.timestamp_millis(),
            effective_date: LocalDate::from_naive(date),
            effective_time: WallTime::from_naive(time),
            dst_resolution: DstResolution::Exact,
        },
        LocalResult::Ambiguous(earliest, _latest) => ResolvedWallClock {
            utc_ms: earliest.timestamp_millis(),
            effective_date: LocalDate::from_naive(date),
            effective_time: WallTime::from_naive(time),
            dst_resolution: DstResolution::AmbiguousEarliest,
        },
        LocalResult::None => {
            // Weltweit ist kein DST-Vorwärtssprung größer als 3 Stunden.
            // Wir tasten in 1-Minuten-Schritten nach vorn, um den exakt ersten gültigen Zeitpunkt
            // nach der übersprungenen Lücke zu bestimmen (funktioniert für 60-, 30- und 45-Minuten-Zonen).
            for step_min in 1..=240_i64 {
                let candidate = naive + TimeDelta::minutes(step_min);
                match tz.from_local_datetime(&candidate) {
                    LocalResult::Single(dt) => {
                        let eff_time = WallTime::from_naive(candidate.time());
                        return ResolvedWallClock {
                            utc_ms: dt.timestamp_millis(),
                            effective_date: LocalDate::from_naive(candidate.date()),
                            effective_time: eff_time,
                            dst_resolution: DstResolution::GapShifted {
                                effective_time: eff_time,
                            },
                        };
                    }
                    LocalResult::Ambiguous(earliest, _) => {
                        let eff_time = WallTime::from_naive(candidate.time());
                        return ResolvedWallClock {
                            utc_ms: earliest.timestamp_millis(),
                            effective_date: LocalDate::from_naive(candidate.date()),
                            effective_time: eff_time,
                            dst_resolution: DstResolution::GapShifted {
                                effective_time: eff_time,
                            },
                        };
                    }
                    LocalResult::None => continue,
                }
            }
            let fallback = tz.from_utc_datetime(&naive);
            ResolvedWallClock {
                utc_ms: fallback.timestamp_millis(),
                effective_date: LocalDate::from_naive(date),
                effective_time: WallTime::from_naive(time),
                dst_resolution: DstResolution::Exact,
            }
        }
    }
}

/// Liefert das lokale Datum und die lokale Uhrzeit zu einem UTC-Zeitstempel in `tz`.
pub fn local_datetime_at(now_utc_ms: i64, tz: Tz) -> NaiveDateTime {
    tz.timestamp_millis_opt(now_utc_ms)
        .single()
        .map(|dt| dt.naive_local())
        .unwrap_or_else(|| {
            NaiveDateTime::new(
                NaiveDate::from_ymd_opt(2026, 1, 1).expect("statisches Datum gültig"),
                NaiveTime::from_hms_opt(0, 0, 0).expect("statische Uhrzeit gültig"),
            )
        })
}

/// Liefert das aktuelle lokale Kalenderdatum zu `now_utc_ms` in `tz`.
pub fn local_date_at(now_utc_ms: i64, tz: Tz) -> NaiveDate {
    local_datetime_at(now_utc_ms, tz).date()
}

/// Berechnet den Montag der Woche eines Datums rein kalendarisch (komplett immun gegen DST!).
pub fn monday_of_week(d: NaiveDate) -> NaiveDate {
    let offset = d.weekday().num_days_from_monday();
    d.checked_sub_days(Days::new(u64::from(offset))).unwrap_or(d)
}

/// Anzahl der ISO-Kalenderwochen eines Jahres (52 oder 53; der 28.12. liegt immer in der letzten ISO-KW).
pub fn iso_weeks_in_year(iso_year: i32) -> u8 {
    NaiveDate::from_ymd_opt(iso_year, 12, 28)
        .map(|d| d.iso_week().week() as u8)
        .unwrap_or(52)
}

/// Montag einer ISO-Kalenderwoche `(iso_year, iso_week)` (der 4. Januar liegt immer in KW 1).
pub fn monday_of_iso_week(iso_year: i32, iso_week: u8) -> Result<NaiveDate, CoreError> {
    let max_week = iso_weeks_in_year(iso_year);
    if iso_week == 0 || iso_week > max_week {
        return Err(CoreError::InvalidDate {
            year: iso_year,
            month: 1,
            day: iso_week,
        });
    }
    let jan4 = NaiveDate::from_ymd_opt(iso_year, 1, 4).ok_or(CoreError::InvalidDate {
        year: iso_year,
        month: 1,
        day: 4,
    })?;
    let week1_monday = monday_of_week(jan4);
    week1_monday
        .checked_add_days(Days::new(u64::from(iso_week - 1) * 7))
        .ok_or(CoreError::InvalidDate {
            year: iso_year,
            month: 1,
            day: iso_week,
        })
}
