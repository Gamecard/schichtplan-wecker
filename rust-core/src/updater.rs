//! Auswertung von GitHub-Releases für den optionalen In-App-Updater (`github`-Build-Variante).
//!
//! Kapselt Versionsvergleich, Asset-Auswahl, HTTPS-Domain-Prüfung und Extraktion des
//! SHA-256-Digests vollständig im Rust-Core.

use crate::model::{AppState, CoreError, GithubUpdateInfo};

/// Mindestabstand zwischen zwei automatischen Update-Prüfungen beim Öffnen der App (24 Stunden).
pub const AUTO_UPDATE_CHECK_INTERVAL_MS: i64 = 24 * 60 * 60 * 1_000;

const TRUSTED_GITHUB_HOSTS: &[&str] = &[
    "github.com",
    "api.github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
];

/// Entscheidet, ob beim Öffnen der App im Hintergrund nach einem GitHub-Update gesucht werden soll.
pub fn should_run_auto_update_check(state: &AppState, now_utc_ms: i64) -> bool {
    if !state.auto_check_updates {
        return false;
    }
    if state.last_update_check_utc_ms <= 0 {
        return true;
    }
    if now_utc_ms < state.last_update_check_utc_ms {
        return true;
    }
    now_utc_ms.saturating_sub(state.last_update_check_utc_ms) >= AUTO_UPDATE_CHECK_INTERVAL_MS
}

/// Vergleicht zwei Versionskennungen (z. B. `"2.1.1"` vs. `"v2.2.0"`).
/// Liefert `true`, wenn `candidate` strikt neuer als `current` ist (keine Pre-Releases).
pub fn is_newer_version(current: &str, candidate: &str) -> bool {
    let Some(cur_parts) = parse_stable_version_parts(current) else {
        return false;
    };
    let Some(cand_parts) = parse_stable_version_parts(candidate) else {
        return false;
    };
    let len = cur_parts.len().max(cand_parts.len());
    for i in 0..len {
        let a = cur_parts.get(i).copied().unwrap_or(0);
        let b = cand_parts.get(i).copied().unwrap_or(0);
        if b > a {
            return true;
        }
        if b < a {
            return false;
        }
    }
    false
}

fn parse_stable_version_parts(raw: &str) -> Option<Vec<u32>> {
    let clean = raw.trim().trim_start_matches(['v', 'V']);
    if clean.is_empty() || clean.contains('-') {
        return None;
    }
    let without_build = clean.split('+').next().unwrap_or(clean);
    let mut parts = Vec::new();
    for seg in without_build.split('.') {
        if seg.is_empty() {
            return None;
        }
        parts.push(seg.parse::<u32>().ok()?);
    }
    if parts.is_empty() {
        None
    } else {
        Some(parts)
    }
}

/// Erlaubt ausschließlich direkte HTTPS-URLs auf offiziellen GitHub-Hosts (ohne Userinfo/Port-Tricks).
pub fn is_trusted_github_https_url(url: &str) -> bool {
    let Some(rest) = url.trim().strip_prefix("https://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') || authority.contains(':') {
        return false;
    }
    let host = authority.to_ascii_lowercase();
    TRUSTED_GITHUB_HOSTS.contains(&host.as_str())
}

fn parse_sha256_digest_field(raw: Option<&str>) -> Option<String> {
    let s = raw?.trim();
    let hex = s.strip_prefix("sha256:").unwrap_or(s).trim();
    if hex.len() == 64 && hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        Some(hex.to_ascii_lowercase())
    } else {
        None
    }
}

/// Wertet die JSON-Antwort von `GET /repos/<owner>/<repo>/releases/latest` aus.
/// Gibt `Ok(Some(info))` zurück, wenn ein stabiles, neueres Release samt signiertem `.apk`-Asset vorliegt.
pub fn evaluate_github_release_json(
    current_version: &str,
    raw_json: &str,
) -> Result<Option<GithubUpdateInfo>, CoreError> {
    let val: serde_json::Value =
        serde_json::from_str(raw_json).map_err(|e| CoreError::Serialization {
            detail: format!("Ungültige GitHub-Release-Antwort: {e}"),
        })?;
    let Some(obj) = val.as_object() else {
        return Err(CoreError::Serialization {
            detail: "GitHub-Release-Antwort ist kein JSON-Objekt".to_string(),
        });
    };

    if obj.get("draft").and_then(|x| x.as_bool()) == Some(true)
        || obj.get("prerelease").and_then(|x| x.as_bool()) == Some(true)
    {
        return Ok(None);
    }

    let Some(tag_name) = obj
        .get("tag_name")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return Ok(None);
    };

    let version_name = tag_name.trim_start_matches(['v', 'V']).to_string();
    if !is_newer_version(current_version, &version_name) {
        return Ok(None);
    }

    let Some(assets) = obj.get("assets").and_then(|x| x.as_array()) else {
        return Ok(None);
    };

    let apk_candidates: Vec<&serde_json::Map<String, serde_json::Value>> = assets
        .iter()
        .filter_map(|a| a.as_object())
        .filter(|a| {
            let name = a
                .get("name")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_ascii_lowercase();
            let url = a
                .get("browser_download_url")
                .and_then(|x| x.as_str())
                .unwrap_or("");
            name.ends_with(".apk")
                && !name.ends_with("-debug.apk")
                && is_trusted_github_https_url(url)
        })
        .collect();

    let chosen = apk_candidates
        .iter()
        .copied()
        .find(|a| {
            a.get("name")
                .and_then(|x| x.as_str())
                .is_some_and(|n| n.starts_with("Schichtwecker-"))
        })
        .or_else(|| apk_candidates.first().copied());

    let Some(asset) = chosen else {
        // Tag existiert evtl. schon, während GitHub Actions die APK noch baut -> noch kein Update anbieten.
        return Ok(None);
    };

    let asset_name = asset
        .get("name")
        .and_then(|x| x.as_str())
        .unwrap_or("Schichtwecker.apk")
        .to_string();
    let download_url = asset
        .get("browser_download_url")
        .and_then(|x| x.as_str())
        .unwrap_or_default()
        .trim()
        .to_string();
    let asset_size_bytes = asset.get("size").and_then(|x| x.as_u64()).unwrap_or(0);
    let sha256_hex = parse_sha256_digest_field(asset.get("digest").and_then(|x| x.as_str()));

    let release_notes = obj
        .get("body")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .replace("\r\n", "\n")
        .trim()
        .chars()
        .take(4_000)
        .collect::<String>();

    let html_url = obj
        .get("html_url")
        .and_then(|x| x.as_str())
        .filter(|u| is_trusted_github_https_url(u))
        .unwrap_or("https://github.com/Gamecard/schichtplan-wecker/releases/latest")
        .to_string();

    Ok(Some(GithubUpdateInfo {
        tag_name: tag_name.to_string(),
        version_name,
        asset_name,
        download_url,
        asset_size_bytes,
        sha256_hex,
        release_notes,
        html_url,
    }))
}
