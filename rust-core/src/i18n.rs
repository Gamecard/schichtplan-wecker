//! Leichtgewichtige Mehrsprachigkeit (i18n) direkt in Rust.
//!
//! - Bettet die 5 eingebauten Sprachdateien (`de`, `en`, `tr`, `ru`, `pl`) zur Compile-Zeit ein
//!   (0 Disk-I/O beim Start & im Direct-Boot-BroadcastReceiver).
//! - Unterstützt benutzerdefinierte Übersetzungen (`lang/custom.json`, max. 512 KB, >= 90 % String-Werte).
//! - Auflösungskette: `gewählte Sprache (bzw. custom) -> en -> de -> Schlüssel`.
//! - Exakte CLDR-Ganzzahl-Pluralregeln für `de`, `en`, `tr`, `ru`, `pl` (+ gängige weitere Sprachen).
//! - Sicheres HTML-Escaping (`sanitize_bold_only`: nur `<b>` und `</b>` erlaubt).

use std::collections::HashMap;
use std::sync::OnceLock;

use chrono::{Datelike, NaiveDate};

use crate::model::{CoreError, LanguageOption, LocalDate};

pub const MAX_CUSTOM_LANG_BYTES: usize = 512 * 1024;

const RAW_DE: &str = include_str!("../../app/src/main/assets/lang/de.json");
const RAW_EN: &str = include_str!("../../app/src/main/assets/lang/en.json");
const RAW_PL: &str = include_str!("../../app/src/main/assets/lang/pl.json");
const RAW_RU: &str = include_str!("../../app/src/main/assets/lang/ru.json");
const RAW_TR: &str = include_str!("../../app/src/main/assets/lang/tr.json");

pub const BUILTIN_LANGS: &[(&str, &str)] = &[
    ("de", RAW_DE),
    ("en", RAW_EN),
    ("pl", RAW_PL),
    ("ru", RAW_RU),
    ("tr", RAW_TR),
];

#[derive(Debug, Clone)]
pub struct LangTable {
    pub code: String,
    pub base_lang: String,
    pub display_name: String,
    pub entries: HashMap<String, String>,
}

impl LangTable {
    pub fn parse_json(fallback_code: &str, raw_json: &str) -> Result<Self, CoreError> {
        if raw_json.len() > MAX_CUSTOM_LANG_BYTES {
            return Err(CoreError::InvalidLanguageFile {
                detail: "Sprachdatei überschreitet 512 KB".to_string(),
            });
        }
        let val: serde_json::Value =
            serde_json::from_str(raw_json).map_err(|e| CoreError::InvalidLanguageFile {
                detail: format!("Ungültiges JSON: {e}"),
            })?;
        let obj = val.as_object().ok_or_else(|| CoreError::InvalidLanguageFile {
            detail: "Sprachdatei muss ein JSON-Objekt sein".to_string(),
        })?;
        let meta = obj
            .get("_meta")
            .and_then(|m| m.as_object())
            .ok_or_else(|| CoreError::InvalidLanguageFile {
                detail: "Pflichtfeld '_meta' fehlt".to_string(),
            })?;

        let mut entries = HashMap::with_capacity(obj.len());
        let mut string_count: usize = 0;
        let mut other_count: usize = 0;
        for (k, v) in obj {
            if k == "_meta" {
                continue;
            }
            if let Some(s) = v.as_str() {
                entries.insert(k.clone(), s.to_string());
                string_count += 1;
            } else {
                other_count += 1;
            }
        }
        // Mindestens 1 String und >= 90 % String-Einträge (wie I18nCore.mostlyStrings in v1.21)
        if string_count == 0 || string_count * 10 < (string_count + other_count) * 9 {
            return Err(CoreError::InvalidLanguageFile {
                detail: "Zu wenige Text-Einträge in der Sprachdatei".to_string(),
            });
        }

        let meta_code = meta
            .get("code")
            .and_then(|x| x.as_str())
            .map(str::trim)
            .filter(|s| is_valid_lang_code(s))
            .unwrap_or(fallback_code);
        let base_lang = meta_code
            .split(['-', '_'])
            .next()
            .unwrap_or("en")
            .to_ascii_lowercase();
        let display_name = meta
            .get("name")
            .and_then(|x| x.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(meta_code)
            .chars()
            .take(60)
            .collect();

        Ok(Self {
            code: fallback_code.to_string(),
            base_lang,
            display_name,
            entries,
        })
    }
}

pub fn is_valid_lang_code(code: &str) -> bool {
    let Some((lang, region_opt)) = (match code.split_once('-') {
        Some((l, r)) => Some((l, Some(r))),
        None => Some((code, None)),
    }) else {
        return false;
    };
    if !(2..=3).contains(&lang.len()) || !lang.chars().all(|c| c.is_ascii_lowercase()) {
        return false;
    }
    if let Some(reg) = region_opt
        && (!(2..=4).contains(&reg.len()) || !reg.chars().all(|c| c.is_ascii_alphabetic()))
    {
        return false;
    }
    true
}

fn builtin_tables() -> &'static HashMap<&'static str, LangTable> {
    static TABLES: OnceLock<HashMap<&'static str, LangTable>> = OnceLock::new();
    TABLES.get_or_init(|| {
        let mut map = HashMap::with_capacity(BUILTIN_LANGS.len());
        for &(code, raw) in BUILTIN_LANGS {
            let table = LangTable::parse_json(code, raw)
                .unwrap_or_else(|e| panic!("Eingebaute Sprachdatei {code}.json fehlerhaft: {e}"));
            map.insert(code, table);
        }
        map
    })
}

/// CLDR-Ganzzahl-Pluralkategorie (`zero`, `one`, `two`, `few`, `many`, `other`).
pub fn cldr_plural_category(base_lang: &str, n: i64) -> &'static str {
    let abs = n.unsigned_abs();
    let mod10 = abs % 10;
    let mod100 = abs % 100;

    match base_lang {
        // Russisch / Ukrainisch / Belarussisch / Serbisch / Kroatisch
        "ru" | "uk" | "be" => {
            if mod10 == 1 && mod100 != 11 {
                "one"
            } else if (2..=4).contains(&mod10) && !(12..=14).contains(&mod100) {
                "few"
            } else if mod10 == 0 || (5..=9).contains(&mod10) || (11..=14).contains(&mod100) {
                "many"
            } else {
                "other"
            }
        }
        // Polnisch
        "pl" => {
            if abs == 1 {
                "one"
            } else if (2..=4).contains(&mod10) && !(12..=14).contains(&mod100) {
                "few"
            } else {
                "many"
            }
        }
        // Tschechisch / Slowakisch
        "cs" | "sk" => {
            if abs == 1 {
                "one"
            } else if (2..=4).contains(&abs) {
                "few"
            } else {
                "other"
            }
        }
        // Französisch / Portugiesisch (0 und 1 sind "one")
        "fr" | "pt" => {
            if abs <= 1 {
                "one"
            } else {
                "other"
            }
        }
        // Arabisch
        "ar" => {
            if abs == 0 {
                "zero"
            } else if abs == 1 {
                "one"
            } else if abs == 2 {
                "two"
            } else if (3..=10).contains(&mod100) {
                "few"
            } else if (11..=99).contains(&mod100) {
                "many"
            } else {
                "other"
            }
        }
        // Japanisch / Chinesisch / Koreanisch (keine Unterscheidung)
        "ja" | "zh" | "ko" | "vi" => "other",
        // Deutsch, Englisch, Türkisch, Spanisch, Italienisch, Niederländisch u. a.
        _ => {
            if abs == 1 {
                "one"
            } else {
                "other"
            }
        }
    }
}

/// Aktiver Übersetzer mit aufgelöster Fallback-Kette (`[custom?] -> effective -> en -> de`).
pub struct Translator {
    pub effective_code: String,
    pub base_lang: String,
    chain: Vec<LangTable>,
}

impl Translator {
    pub fn resolve(
        setting: &str,
        system_lang_tag: &str,
        custom_table: Option<LangTable>,
    ) -> Self {
        let builtins = builtin_tables();
        let sys_base = system_lang_tag
            .split(['-', '_'])
            .next()
            .unwrap_or("en")
            .to_ascii_lowercase();

        let mut chain = Vec::with_capacity(4);
        let effective_code: String;

        if setting == "custom"
            && let Some(ct) = custom_table
        {
            effective_code = "custom".to_string();
            chain.push(ct);
        } else if setting != "auto"
            && setting != "custom"
            && let Some(tbl) = builtins.get(setting)
        {
            effective_code = setting.to_string();
            chain.push(tbl.clone());
        } else if let Some(tbl) = builtins.get(sys_base.as_str()) {
            effective_code = sys_base;
            chain.push(tbl.clone());
        } else {
            effective_code = "en".to_string();
        }

        for fallback in ["en", "de"] {
            if !chain.iter().any(|t| t.code == fallback)
                && let Some(tbl) = builtins.get(fallback)
            {
                chain.push(tbl.clone());
            }
        }

        let base_lang = chain
            .first()
            .map(|t| t.base_lang.clone())
            .unwrap_or_else(|| "en".to_string());

        Self {
            effective_code,
            base_lang,
            chain,
        }
    }

    pub fn lookup_raw(&self, key: &str) -> Option<&str> {
        for tbl in &self.chain {
            if let Some(val) = tbl.entries.get(key)
                && !val.is_empty()
            {
                return Some(val.as_str());
            }
        }
        None
    }

    pub fn t(&self, key: &str, args: &[(&str, &str)]) -> String {
        match self.lookup_raw(key) {
            Some(tpl) => fill_placeholders(tpl, args),
            None => key.to_string(),
        }
    }

    pub fn t_plural(&self, key: &str, n: i64, extra_args: &[(&str, &str)]) -> String {
        let n_str = n.to_string();
        let mut all_args = Vec::with_capacity(extra_args.len() + 1);
        all_args.push(("n", n_str.as_str()));
        all_args.extend_from_slice(extra_args);

        for tbl in &self.chain {
            if n == 0
                && let Some(v) = tbl.entries.get(&format!("{key}_zero"))
                && !v.is_empty()
            {
                return fill_placeholders(v, &all_args);
            }
            let cat = cldr_plural_category(&tbl.base_lang, n);
            if let Some(v) = tbl.entries.get(&format!("{key}_{cat}"))
                && !v.is_empty()
            {
                return fill_placeholders(v, &all_args);
            }
            if let Some(v) = tbl.entries.get(&format!("{key}_other"))
                && !v.is_empty()
            {
                return fill_placeholders(v, &all_args);
            }
            if let Some(v) = tbl.entries.get(key)
                && !v.is_empty()
            {
                return fill_placeholders(v, &all_args);
            }
        }
        key.to_string()
    }

    /// Escapt jegliches HTML, lässt aber ausschließlich `<b>` und `</b>` für Fettdruck zu.
    pub fn t_safe_html(&self, key: &str, args: &[(&str, &str)]) -> String {
        match self.lookup_raw(key) {
            Some(tpl) => {
                let sanitized_tpl = sanitize_bold_only(tpl);
                let escaped_args: Vec<(&str, String)> =
                    args.iter().map(|(k, v)| (*k, escape_html(v))).collect();
                let refs: Vec<(&str, &str)> =
                    escaped_args.iter().map(|(k, v)| (*k, v.as_str())).collect();
                fill_placeholders(&sanitized_tpl, &refs)
            }
            None => escape_html(key),
        }
    }

    /// Formatiert ein Datum nach einer Vorlage aus der Sprachdatei
    /// (`format.date`, `format.date_short`, `format.day_label`, `format.date_long`, `native.format.date`, `native.widget.date`).
    pub fn format_date(&self, template_key: &str, date: NaiveDate) -> String {
        let d = date.day();
        let m = date.month(); // 1..=12
        let y = date.year();
        let wd_idx = date.weekday().num_days_from_monday(); // 0 = Mo .. 6 = So
        let m_idx = m - 1; // 0..=11

        let d_str = d.to_string();
        let dd_str = format!("{d:02}");
        let m_str = m.to_string();
        let mm_str = format!("{m:02}");
        let yyyy_str = format!("{y:04}");

        let wd_short = self.t(&format!("weekday.short.{wd_idx}"), &[]);
        let wd_long = self.t(&format!("weekday.long.{wd_idx}"), &[]);
        let mon_short = self.t(&format!("month.short.{m_idx}"), &[]);
        let mon_long = self.t(&format!("month.long.{m_idx}"), &[]);
        let gen_key = format!("month.gen.{m_idx}");
        let mon_gen = self
            .lookup_raw(&gen_key)
            .map(str::to_string)
            .unwrap_or_else(|| mon_long.clone());

        self.t(
            template_key,
            &[
                ("d", &d_str),
                ("dd", &dd_str),
                ("m", &m_str),
                ("mm", &mm_str),
                ("M", &m_str),
                ("MM", &mm_str),
                ("yyyy", &yyyy_str),
                ("year", &yyyy_str),
                ("wd", &wd_short),
                ("weekday", &wd_long),
                ("mon", &mon_short),
                ("month", &mon_long),
                ("month_gen", &mon_gen),
            ],
        )
    }

    /// Speziell für `native.widget.date`, wo `{weekday}` in v1.21 den kurzen Wochentag (`weekday.short.*`) erwartet.
    pub fn format_widget_date(&self, date: NaiveDate) -> String {
        let d = date.day();
        let m = date.month();
        let y = date.year();
        let wd_idx = date.weekday().num_days_from_monday();
        let m_idx = m - 1;

        let d_str = d.to_string();
        let dd_str = format!("{d:02}");
        let m_str = m.to_string();
        let mm_str = format!("{m:02}");
        let yyyy_str = format!("{y:04}");
        let wd_short = self.t(&format!("weekday.short.{wd_idx}"), &[]);
        let mon_long = self.t(&format!("month.long.{m_idx}"), &[]);
        let gen_key = format!("month.gen.{m_idx}");
        let mon_gen = self
            .lookup_raw(&gen_key)
            .map(str::to_string)
            .unwrap_or_else(|| mon_long.clone());

        self.t(
            "native.widget.date",
            &[
                ("d", &d_str),
                ("dd", &dd_str),
                ("M", &m_str),
                ("MM", &mm_str),
                ("yyyy", &yyyy_str),
                ("weekday", &wd_short),
                ("month", &mon_long),
                ("month_gen", &mon_gen),
            ],
        )
    }

    pub fn format_local_date(&self, template_key: &str, date: LocalDate) -> String {
        match date.to_naive() {
            Ok(nd) => self.format_date(template_key, nd),
            Err(_) => date.format_ymd(),
        }
    }
}

pub fn list_available_languages(custom_table: Option<&LangTable>) -> Vec<LanguageOption> {
    let builtins = builtin_tables();
    let mut codes: Vec<&str> = builtins.keys().copied().collect();
    codes.sort_unstable();

    let mut out: Vec<LanguageOption> = codes
        .into_iter()
        .filter_map(|code| {
            builtins.get(code).map(|tbl| LanguageOption {
                code: code.to_string(),
                display_name: tbl.display_name.clone(),
            })
        })
        .collect();

    if let Some(ct) = custom_table {
        out.push(LanguageOption {
            code: "custom".to_string(),
            display_name: ct.display_name.clone(),
        });
    }
    out
}

/// Erzeugt eine vollständige JSON-Übersetzungsvorlage für `code` (fehlende Schlüssel aus `en.json` aufgefüllt).
pub fn export_language_template_json(
    code: &str,
    custom_table: Option<&LangTable>,
) -> Result<String, CoreError> {
    let builtins = builtin_tables();
    let en = builtins.get("en").expect("en.json ist eingebaut");
    let cur = if code == "custom" {
        custom_table.unwrap_or(en)
    } else {
        builtins.get(code).unwrap_or(en)
    };

    let mut map = serde_json::Map::new();
    let mut meta = serde_json::Map::new();
    meta.insert("code".to_string(), serde_json::Value::String(cur.base_lang.clone()));
    meta.insert(
        "name".to_string(),
        serde_json::Value::String(cur.display_name.clone()),
    );
    meta.insert("version".to_string(), serde_json::Value::Number(1.into()));
    map.insert("_meta".to_string(), serde_json::Value::Object(meta));

    let mut keys: Vec<&String> = en.entries.keys().collect();
    keys.sort_unstable();
    for k in keys {
        let val = cur
            .entries
            .get(k)
            .or_else(|| en.entries.get(k))
            .cloned()
            .unwrap_or_default();
        map.insert(k.clone(), serde_json::Value::String(val));
    }

    serde_json::to_string_pretty(&serde_json::Value::Object(map)).map_err(|e| {
        CoreError::Serialization {
            detail: format!("Sprachvorlage konnte nicht serialisiert werden: {e}"),
        }
    })
}

pub fn escape_html(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(ch),
        }
    }
    out
}

pub fn sanitize_bold_only(s: &str) -> String {
    escape_html(s)
        .replace("&lt;b&gt;", "<b>")
        .replace("&lt;/b&gt;", "</b>")
}

pub fn fill_placeholders(template: &str, args: &[(&str, &str)]) -> String {
    if args.is_empty() || !template.contains('{') {
        return template.to_string();
    }
    let mut out = String::with_capacity(template.len() + 16);
    let mut rest = template;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let after_open = &rest[open + 1..];
        if let Some(close) = after_open.find('}') {
            let name = &after_open[..close];
            if !name.is_empty()
                && name
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.')
            {
                if let Some((_, val)) = args.iter().find(|(k, _)| *k == name) {
                    out.push_str(val);
                } else {
                    out.push('{');
                    out.push_str(name);
                    out.push('}');
                }
                rest = &after_open[close + 1..];
                continue;
            }
        }
        out.push('{');
        rest = after_open;
    }
    out.push_str(rest);
    out
}
