//! Gesetzliche Feiertage und Regionen für Deutschland (16), Österreich (9) und die Schweiz (35).
//!
//! 100 % regelkompatibel mit der bestehenden Feiertags-Spezifikation (`tests/feiertage.test.js`):
//! - DE: 16 Bundesländer inkl. Buß- und Bettag (SN), Weltkindertag (TH), Frauentag (BE/MV), Mariä Himmelfahrt (SL).
//! - AT: 9 Bundesländer, einheitlich 13 gesetzliche Feiertage nach § 7 Abs. 2 ARG (ohne Karfreitag/Landespatrone).
//! - CH: 26 Kantone + 9 innerkantonale Teilgebiete (Art. 20a Abs. 1 ArG / SECO + kantonale Ruhetagsgesetze),
//!   inkl. Näfelser Fahrt (GL), Jeûne genevois (GE), Bettagsmontag (VD), Stephanstag-Ausnahme (AR/AI am Di/Sa)
//!   und Montags-Regel für Berchtoldstag/Stephanstag (NE/NE-LL).

use std::collections::BTreeMap;

use chrono::{Datelike, Days, NaiveDate, Weekday};

use crate::i18n::Translator;
use crate::model::{Country, RegionOption};

const DE_REGIONS: &[(&str, &str)] = &[
    ("NW", "Nordrhein-Westfalen"),
    ("BW", "Baden-Württemberg"),
    ("BY", "Bayern"),
    ("BE", "Berlin"),
    ("BB", "Brandenburg"),
    ("HB", "Bremen"),
    ("HH", "Hamburg"),
    ("HE", "Hessen"),
    ("MV", "Mecklenburg-Vorpommern"),
    ("NI", "Niedersachsen"),
    ("RP", "Rheinland-Pfalz"),
    ("SL", "Saarland"),
    ("SN", "Sachsen"),
    ("ST", "Sachsen-Anhalt"),
    ("SH", "Schleswig-Holstein"),
    ("TH", "Thüringen"),
];

const AT_REGIONS: &[(&str, &str)] = &[
    ("B", "Burgenland"),
    ("K", "Kärnten"),
    ("NOE", "Niederösterreich"),
    ("OOE", "Oberösterreich"),
    ("S", "Salzburg"),
    ("ST", "Steiermark"),
    ("T", "Tirol"),
    ("V", "Vorarlberg"),
    ("W", "Wien"),
];

/// Führendes `@` bedeutet: Anzeigename wird über den Sprachschlüssel übersetzt.
const CH_REGIONS: &[(&str, &str)] = &[
    ("AG", "Aargau – Aarau, Brugg, Kulm, Lenzburg, Zofingen, Bergdietikon"),
    ("AG-BD", "Aargau – Bezirk Baden (ohne Bergdietikon)"),
    ("AG-BG", "Aargau – Bezirk Bremgarten"),
    ("AG-LM", "Aargau – Laufenburg, Muri, Hellikon, Mumpf, Obermumpf, Schupfart, Stein, Wegenstetten"),
    ("AG-RF", "Aargau – Kaiseraugst, Magden, Möhlin, Olsberg, Rheinfelden, Wallbach, Zeiningen, Zuzgen"),
    ("AG-ZZ", "Aargau – Bezirk Zurzach"),
    ("AR", "Appenzell Ausserrhoden"),
    ("AI", "Appenzell Innerrhoden (ohne Oberegg)"),
    ("AI-OB", "Appenzell Innerrhoden – Oberegg"),
    ("BL", "Basel-Landschaft"),
    ("BS", "Basel-Stadt"),
    ("BE", "Bern/Berne"),
    ("FR", "@region.fr_cath"),
    ("FR-REF", "@region.fr_ref"),
    ("GE", "Genève"),
    ("GL", "Glarus"),
    ("GR", "Graubünden/Grischun/Grigioni"),
    ("JU", "Jura"),
    ("LU", "Luzern"),
    ("NE", "Neuchâtel"),
    ("NE-LL", "Neuchâtel – Le Landeron"),
    ("NW", "Nidwalden"),
    ("OW", "Obwalden"),
    ("SH", "Schaffhausen"),
    ("SZ", "Schwyz"),
    ("SO", "Solothurn (ohne Bucheggberg)"),
    ("SO-BU", "Solothurn – Bucheggberg"),
    ("SG", "St. Gallen"),
    ("TG", "Thurgau"),
    ("TI", "Ticino"),
    ("UR", "Uri"),
    ("VS", "Valais/Wallis"),
    ("VD", "Vaud"),
    ("ZG", "Zug"),
    ("ZH", "Zürich"),
];

pub fn raw_regions_for_country(country: Country) -> &'static [(&'static str, &'static str)] {
    match country {
        Country::De => DE_REGIONS,
        Country::At => AT_REGIONS,
        Country::Ch => CH_REGIONS,
    }
}

pub fn is_valid_region(country: Country, region_code: &str) -> bool {
    raw_regions_for_country(country)
        .iter()
        .any(|(code, _)| *code == region_code)
}

pub fn sanitize_region(country: Country, region_code: &str) -> String {
    if is_valid_region(country, region_code) {
        region_code.to_string()
    } else {
        country.default_region().to_string()
    }
}

pub fn localized_regions(country: Country, tr: &Translator) -> Vec<RegionOption> {
    raw_regions_for_country(country)
        .iter()
        .map(|(code, raw_label)| {
            let label = if let Some(i18n_key) = raw_label.strip_prefix('@') {
                tr.t(i18n_key, &[])
            } else {
                (*raw_label).to_string()
            };
            RegionOption {
                code: (*code).to_string(),
                label,
            }
        })
        .collect()
}

/// Ostersonntag nach Gauß/Lichtenberg (gregorianischer Kalender).
pub fn easter_sunday(year: i32) -> Option<NaiveDate> {
    let a = year.rem_euclid(19);
    let b = year.rem_euclid(4);
    let c = year.rem_euclid(7);
    let k = year.div_euclid(100);
    let m = (15 - (13 + 8 * k).div_euclid(25) + k - k.div_euclid(4)).rem_euclid(30);
    let n = (4 + k - k.div_euclid(4)).rem_euclid(7);
    let d = (19 * a + m).rem_euclid(30);
    let e = (2 * b + 4 * c + 6 * d + n).rem_euclid(7);
    let mut day = 22 + d + e;
    let mut month = 3_u32;
    if day > 31 {
        day -= 31;
        month = 4;
    }
    if d == 29 && e == 6 {
        day = 19;
        month = 4;
    }
    if d == 28 && e == 6 && a > 10 {
        day = 18;
        month = 4;
    }
    NaiveDate::from_ymd_opt(year, month, day as u32)
}

/// n-tes Vorkommen eines Wochentags `target_wd` in einem Monat (`n >= 1`).
fn nth_weekday_of_month(year: i32, month: u32, target_wd: Weekday, n: u32) -> Option<NaiveDate> {
    let mut cur = NaiveDate::from_ymd_opt(year, month, 1)?;
    while cur.weekday() != target_wd {
        cur = cur.succ_opt()?;
    }
    cur.checked_add_days(Days::new(u64::from(n.saturating_sub(1)) * 7))
}

fn easter_relative(easter: NaiveDate, offset_days: i64) -> Option<NaiveDate> {
    if offset_days >= 0 {
        easter.checked_add_days(Days::new(offset_days as u64))
    } else {
        easter.checked_sub_days(Days::new((-offset_days) as u64))
    }
}

fn ch_canton_holidays(region: &str) -> &'static [&'static str] {
    match region {
        "AG" => &["berchtoldstag", "karfreitag", "ostermontag", "pfingstmontag", "stephanstag"],
        "AG-BD" => &["karfreitag", "ostermontag", "pfingstmontag", "fronleichnam", "stephanstag"],
        "AG-BG" => &["karfreitag", "fronleichnam", "mariae_himmelfahrt", "allerheiligen", "stephanstag"],
        "AG-LM" => &["karfreitag", "fronleichnam", "mariae_himmelfahrt", "allerheiligen", "mariae_empfaengnis"],
        "AG-RF" => &["karfreitag", "ostermontag", "pfingstmontag", "allerheiligen", "stephanstag"],
        "AG-ZZ" => &["berchtoldstag", "karfreitag", "fronleichnam", "allerheiligen", "stephanstag"],
        "AR" => &["karfreitag", "ostermontag", "pfingstmontag", "stephanstag"],
        "AI" => &[
            "karfreitag",
            "ostermontag",
            "pfingstmontag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "mauritiustag",
            "allerheiligen",
            "mariae_empfaengnis",
            "stephanstag",
        ],
        "AI-OB" => &[
            "karfreitag",
            "ostermontag",
            "pfingstmontag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
            "stephanstag",
        ],
        "BL" | "BS" | "SH" => &["karfreitag", "ostermontag", "tag_der_arbeit", "pfingstmontag", "stephanstag"],
        "BE" | "FR-REF" => &["berchtoldstag", "karfreitag", "ostermontag", "pfingstmontag", "stephanstag"],
        "FR" | "ZG" => &["karfreitag", "fronleichnam", "mariae_himmelfahrt", "allerheiligen", "mariae_empfaengnis"],
        "GE" => &["karfreitag", "ostermontag", "pfingstmontag", "jeune_genevois", "restauration_ge"],
        "GL" => &["naefelser_fahrt", "karfreitag", "ostermontag", "pfingstmontag", "allerheiligen", "stephanstag"],
        "GR" => &["karfreitag", "ostermontag", "pfingstmontag", "stephanstag"],
        "JU" => &[
            "berchtoldstag",
            "karfreitag",
            "ostermontag",
            "tag_der_arbeit",
            "pfingstmontag",
            "fronleichnam",
            "unabhaengigkeit_ju",
            "mariae_himmelfahrt",
            "allerheiligen",
        ],
        "LU" => &[
            "karfreitag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
            "stephanstag",
        ],
        "NE" => &["berchtoldstag", "republik_ne", "karfreitag", "tag_der_arbeit", "stephanstag"],
        "NE-LL" => &[
            "berchtoldstag",
            "republik_ne",
            "karfreitag",
            "tag_der_arbeit",
            "fronleichnam",
            "stephanstag",
        ],
        "NW" => &[
            "josefstag",
            "karfreitag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
        ],
        "OW" => &[
            "karfreitag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "bruder_klaus",
            "allerheiligen",
            "mariae_empfaengnis",
        ],
        "SZ" | "UR" => &[
            "heilige_drei_koenige",
            "josefstag",
            "karfreitag",
            "ostermontag",
            "pfingstmontag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
            "stephanstag",
        ],
        "SO" => &["karfreitag", "fronleichnam", "mariae_himmelfahrt", "allerheiligen"],
        "SO-BU" => &["karfreitag"],
        "SG" => &["karfreitag", "ostermontag", "pfingstmontag", "allerheiligen", "stephanstag"],
        "TG" | "ZH" => &[
            "berchtoldstag",
            "karfreitag",
            "ostermontag",
            "tag_der_arbeit",
            "pfingstmontag",
            "stephanstag",
        ],
        "TI" => &[
            "heilige_drei_koenige",
            "josefstag",
            "ostermontag",
            "tag_der_arbeit",
            "pfingstmontag",
            "fronleichnam",
            "peter_und_paul",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
            "stephanstag",
        ],
        "VS" => &[
            "josefstag",
            "fronleichnam",
            "mariae_himmelfahrt",
            "allerheiligen",
            "mariae_empfaengnis",
        ],
        "VD" => &["berchtoldstag", "karfreitag", "ostermontag", "pfingstmontag", "bettagsmontag"],
        _ => &[],
    }
}

// Korrektur für ZH: Zürich hat KEINEN gesetzlichen Berchtoldstag (nur Bankfeiertag; TG hat Berchtoldstag)!
fn ch_canton_holidays_exact(region: &str) -> &'static [&'static str] {
    if region == "ZH" {
        &["karfreitag", "ostermontag", "tag_der_arbeit", "pfingstmontag", "stephanstag"]
    } else {
        ch_canton_holidays(region)
    }
}

fn insert_fixed(out: &mut BTreeMap<NaiveDate, &'static str>, year: i32, m: u32, d: u32, id: &'static str) {
    if let Some(dt) = NaiveDate::from_ymd_opt(year, m, d) {
        out.insert(dt, id);
    }
}

fn insert_rel(out: &mut BTreeMap<NaiveDate, &'static str>, easter: NaiveDate, offset: i64, id: &'static str) {
    if let Some(dt) = easter_relative(easter, offset) {
        out.insert(dt, id);
    }
}

/// Berechnet alle gesetzlichen Feiertage eines Jahres für `(country, region_code)` als `NaiveDate -> holiday_id`.
pub fn holidays_for_year(
    year: i32,
    country: Country,
    region_code: &str,
) -> BTreeMap<NaiveDate, &'static str> {
    let mut out = BTreeMap::new();
    let Some(easter) = easter_sunday(year) else {
        return out;
    };
    let region = if is_valid_region(country, region_code) {
        region_code
    } else {
        country.default_region()
    };

    match country {
        Country::At => {
            insert_fixed(&mut out, year, 1, 1, "neujahr");
            insert_fixed(&mut out, year, 1, 6, "heilige_drei_koenige");
            insert_fixed(&mut out, year, 5, 1, "staatsfeiertag");
            insert_fixed(&mut out, year, 8, 15, "mariae_himmelfahrt");
            insert_fixed(&mut out, year, 10, 26, "nationalfeiertag");
            insert_fixed(&mut out, year, 11, 1, "allerheiligen");
            insert_fixed(&mut out, year, 12, 8, "mariae_empfaengnis");
            insert_fixed(&mut out, year, 12, 25, "weihnachten");
            insert_fixed(&mut out, year, 12, 26, "stephanstag");
            insert_rel(&mut out, easter, 1, "ostermontag");
            insert_rel(&mut out, easter, 39, "himmelfahrt");
            insert_rel(&mut out, easter, 50, "pfingstmontag");
            insert_rel(&mut out, easter, 60, "fronleichnam");
        }
        Country::Ch => {
            insert_fixed(&mut out, year, 1, 1, "neujahr");
            insert_fixed(&mut out, year, 8, 1, "bundesfeier");
            insert_fixed(&mut out, year, 12, 25, "weihnachten");
            insert_rel(&mut out, easter, 39, "auffahrt");

            for &id in ch_canton_holidays_exact(region) {
                let fixed_md = match id {
                    "berchtoldstag" => Some((1, 2)),
                    "heilige_drei_koenige" => Some((1, 6)),
                    "republik_ne" => Some((3, 1)),
                    "josefstag" => Some((3, 19)),
                    "tag_der_arbeit" => Some((5, 1)),
                    "unabhaengigkeit_ju" => Some((6, 23)),
                    "peter_und_paul" => Some((6, 29)),
                    "mariae_himmelfahrt" => Some((8, 15)),
                    "mauritiustag" => Some((9, 22)),
                    "bruder_klaus" => Some((9, 25)),
                    "allerheiligen" => Some((11, 1)),
                    "mariae_empfaengnis" => Some((12, 8)),
                    "stephanstag" => Some((12, 26)),
                    "restauration_ge" => Some((12, 31)),
                    _ => None,
                };

                if let Some((m, d)) = fixed_md {
                    if let Some(dt) = NaiveDate::from_ymd_opt(year, m, d) {
                        let wd = dt.weekday();
                        // AR / AI / AI-OB: Stephanstag entfällt am Dienstag oder Samstag
                        if id == "stephanstag"
                            && matches!(region, "AR" | "AI" | "AI-OB")
                            && matches!(wd, Weekday::Tue | Weekday::Sat)
                        {
                            continue;
                        }
                        // NE / NE-LL: 2. Januar und 26. Dezember nur, wenn sie auf einen Montag fallen
                        if region.starts_with("NE")
                            && matches!(id, "berchtoldstag" | "stephanstag")
                            && wd != Weekday::Mon
                        {
                            continue;
                        }
                        out.insert(dt, id);
                    }
                } else {
                    match id {
                        "karfreitag" => insert_rel(&mut out, easter, -2, id),
                        "ostermontag" => insert_rel(&mut out, easter, 1, id),
                        "pfingstmontag" => insert_rel(&mut out, easter, 50, id),
                        "fronleichnam" => insert_rel(&mut out, easter, 60, id),
                        "naefelser_fahrt" => {
                            // Erster Donnerstag im April; fällt er auf Gründonnerstag (Ostern - 3 Tage), +1 Woche
                            if let Some(mut nf) = nth_weekday_of_month(year, 4, Weekday::Thu, 1) {
                                if (easter - nf).num_days() == 3
                                    && let Some(shifted) = nf.checked_add_days(Days::new(7))
                                {
                                    nf = shifted;
                                }
                                out.insert(nf, id);
                            }
                        }
                        "jeune_genevois" => {
                            // Donnerstag nach dem 1. Septembersonntag (+4 Tage)
                            if let Some(sun1) = nth_weekday_of_month(year, 9, Weekday::Sun, 1)
                                && let Some(jg) = sun1.checked_add_days(Days::new(4))
                            {
                                out.insert(jg, id);
                            }
                        }
                        "bettagsmontag" => {
                            // Montag nach dem 3. Septembersonntag (+1 Tag)
                            if let Some(sun3) = nth_weekday_of_month(year, 9, Weekday::Sun, 3)
                                && let Some(bm) = sun3.checked_add_days(Days::new(1))
                            {
                                out.insert(bm, id);
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
        Country::De => {
            insert_fixed(&mut out, year, 1, 1, "neujahr");
            insert_fixed(&mut out, year, 5, 1, "tag_der_arbeit");
            insert_fixed(&mut out, year, 10, 3, "einheit");
            insert_fixed(&mut out, year, 12, 25, "weihnacht1");
            insert_fixed(&mut out, year, 12, 26, "weihnacht2");
            insert_rel(&mut out, easter, -2, "karfreitag");
            insert_rel(&mut out, easter, 1, "ostermontag");
            insert_rel(&mut out, easter, 39, "himmelfahrt");
            insert_rel(&mut out, easter, 50, "pfingstmontag");

            if matches!(region, "BW" | "BY" | "ST") {
                insert_fixed(&mut out, year, 1, 6, "heilige_drei_koenige");
            }
            if matches!(region, "BE" | "MV") {
                insert_fixed(&mut out, year, 3, 8, "frauentag");
            }
            if matches!(region, "BW" | "BY" | "HE" | "NW" | "RP" | "SL") {
                insert_rel(&mut out, easter, 60, "fronleichnam");
            }
            if matches!(region, "BW" | "BY" | "NW" | "RP" | "SL") {
                insert_fixed(&mut out, year, 11, 1, "allerheiligen");
            }
            if region == "TH" {
                insert_fixed(&mut out, year, 9, 20, "weltkindertag");
            }
            if region == "SL" {
                insert_fixed(&mut out, year, 8, 15, "mariae_himmelfahrt");
            }
            if matches!(region, "BB" | "HB" | "HH" | "MV" | "NI" | "SN" | "SH" | "ST" | "TH") {
                insert_fixed(&mut out, year, 10, 31, "reformationstag");
            }
            if region == "SN"
                && let Some(mut cur) = NaiveDate::from_ymd_opt(year, 11, 22)
            {
                while cur.weekday() != Weekday::Wed {
                    let Some(prev) = cur.pred_opt() else { break };
                    cur = prev;
                }
                out.insert(cur, "buss_und_bettag");
            }
        }
    }

    out
}

/// Prüft ein einzelnes Datum auf einen gesetzlichen Feiertag und gibt die Kennung zurück.
pub fn holiday_id_for_date(date: NaiveDate, country: Country, region_code: &str) -> Option<&'static str> {
    holidays_for_year(date.year(), country, region_code)
        .get(&date)
        .copied()
}
