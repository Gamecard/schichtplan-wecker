//! Atomare, Direct-Boot-fähige Dateipersistenz (`state.json` + `.bak` + `lang/custom.json`).

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

use crate::model::{AppState, CoreError};

#[derive(Debug, Clone)]
pub struct StoragePaths {
    pub root_dir: PathBuf,
    pub state_file: PathBuf,
    pub backup_file: PathBuf,
    pub custom_lang_file: PathBuf,
}

impl StoragePaths {
    pub fn new(storage_dir: &Path) -> Result<Self, CoreError> {
        fs::create_dir_all(storage_dir).map_err(|e| CoreError::Storage {
            detail: format!("Speicherverzeichnis konnte nicht angelegt werden: {e}"),
        })?;
        Ok(Self {
            root_dir: storage_dir.to_path_buf(),
            state_file: storage_dir.join("state.json"),
            backup_file: storage_dir.join("state.json.bak"),
            custom_lang_file: storage_dir.join("lang").join("custom.json"),
        })
    }

    pub fn in_memory() -> Self {
        Self {
            root_dir: PathBuf::new(),
            state_file: PathBuf::new(),
            backup_file: PathBuf::new(),
            custom_lang_file: PathBuf::new(),
        }
    }

    pub fn is_in_memory(&self) -> bool {
        self.root_dir.as_os_str().is_empty()
    }
}

/// Lädt `state.json` mit automatischem Fallback auf `state.json.bak` oder `AppState::default()`.
pub fn load_state_with_fallback(paths: &StoragePaths) -> AppState {
    if paths.is_in_memory() {
        return AppState::default();
    }
    for candidate in [&paths.state_file, &paths.backup_file] {
        if candidate.is_file()
            && let Ok(raw) = fs::read_to_string(candidate)
            && let Ok(parsed) = serde_json::from_str::<AppState>(&raw)
        {
            return parsed;
        }
    }
    AppState::default()
}

/// Schreibt `state` atomar auf das Dateisystem (`tmp` -> `sync_all` -> Backup -> `rename` -> Verzeichnis-Sync).
pub fn persist_state_atomic(paths: &StoragePaths, state: &AppState) -> Result<(), CoreError> {
    if paths.is_in_memory() {
        return Ok(());
    }
    let json = serde_json::to_vec_pretty(state).map_err(|e| CoreError::Serialization {
        detail: format!("JSON-Serialisierung fehlgeschlagen: {e}"),
    })?;
    atomic_write_bytes(&paths.state_file, Some(&paths.backup_file), &json)
}

/// Liest die benutzerdefinierte Sprachdatei `lang/custom.json` (sofern vorhanden und <= max_bytes).
pub fn read_custom_language_raw(paths: &StoragePaths, max_bytes: usize) -> Option<String> {
    if paths.is_in_memory() || !paths.custom_lang_file.is_file() {
        return None;
    }
    let meta = fs::metadata(&paths.custom_lang_file).ok()?;
    if meta.len() > max_bytes as u64 {
        return None;
    }
    fs::read_to_string(&paths.custom_lang_file).ok()
}

/// Speichert eine bereits validierte benutzerdefinierte Sprachdatei atomar unter `lang/custom.json`.
pub fn write_custom_language_atomic(paths: &StoragePaths, raw_json: &str) -> Result<(), CoreError> {
    if paths.is_in_memory() {
        return Ok(());
    }
    if let Some(parent) = paths.custom_lang_file.parent() {
        fs::create_dir_all(parent).map_err(|e| CoreError::Storage {
            detail: format!("Sprachverzeichnis konnte nicht angelegt werden: {e}"),
        })?;
    }
    atomic_write_bytes(&paths.custom_lang_file, None, raw_json.as_bytes())
}

fn atomic_write_bytes(
    target: &Path,
    backup: Option<&Path>,
    bytes: &[u8],
) -> Result<(), CoreError> {
    let tmp = target.with_extension("tmp");
    {
        let mut f = File::create(&tmp).map_err(|e| CoreError::Storage {
            detail: format!("Temporäre Datei konnte nicht erstellt werden: {e}"),
        })?;
        f.write_all(bytes).map_err(|e| CoreError::Storage {
            detail: format!("Schreibfehler: {e}"),
        })?;
        f.sync_all().map_err(|e| CoreError::Storage {
            detail: format!("fsync fehlgeschlagen: {e}"),
        })?;
    }
    if let Some(bak) = backup
        && target.is_file()
    {
        let _ = fs::copy(target, bak);
    }
    fs::rename(&tmp, target).map_err(|e| CoreError::Storage {
        detail: format!("Atomares Umbenennen fehlgeschlagen: {e}"),
    })?;
    if let Some(parent) = target.parent()
        && let Ok(dir_file) = File::open(parent)
    {
        let _ = dir_file.sync_all();
    }
    Ok(())
}
