use super::*;

pub(crate) fn tail_slice(store: &Store, root_id: &str) -> Result<Option<TailSlice>, CaptureError> {
    let dir = store.slice_dir(root_id);
    let entries = match fs::read_dir(&dir) {
        Ok(entries) => entries,
        Err(source) if source.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(source) => {
            return Err(CaptureError::Read { path: dir, source });
        }
    };
    let mut paths: Vec<PathBuf> = entries
        .filter_map(Result::ok)
        .map(|entry| entry.path())
        .filter(|path| {
            path.extension()
                .is_some_and(|extension| extension == "json")
        })
        .collect();
    paths.sort();
    let Some(path) = paths.last() else {
        return Ok(None);
    };
    let bytes = fs::read(path).map_err(|source| CaptureError::Read {
        path: path.clone(),
        source,
    })?;
    let value: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|error| CaptureError::SliceCorrupt {
            path: path.clone(),
            reason: error.to_string(),
        })?;
    let id = value
        .get("id")
        .and_then(serde_json::Value::as_str)
        .ok_or_else(|| CaptureError::SliceCorrupt {
            path: path.clone(),
            reason: "missing id".into(),
        })?
        .to_owned();
    let manifest = value
        .get("manifest")
        .and_then(serde_json::Value::as_str)
        .ok_or_else(|| CaptureError::SliceCorrupt {
            path: path.clone(),
            reason: "missing manifest".into(),
        })?
        .to_owned();
    Ok(Some(TailSlice { id, manifest }))
}

pub(crate) fn read_tail_manifest(
    store: &Store,
    tail: &TailSlice,
) -> Result<Manifest, CaptureError> {
    let path = store.manifest_path(&tail.manifest);
    let bytes = fs::read(&path).map_err(|source| CaptureError::Read {
        path: path.clone(),
        source,
    })?;
    Ok(Manifest::parse(&bytes)?)
}

pub(crate) fn file_metadata(path: &Path) -> Result<fs::Metadata, CaptureError> {
    fs::metadata(path).map_err(|source| {
        if source.kind() == std::io::ErrorKind::NotFound {
            CaptureError::Vanished {
                path: path.to_path_buf(),
            }
        } else {
            CaptureError::Read {
                path: path.to_path_buf(),
                source,
            }
        }
    })
}

pub(crate) fn read_file(path: &Path) -> Result<Vec<u8>, CaptureError> {
    fs::read(path).map_err(|source| {
        if source.kind() == std::io::ErrorKind::NotFound {
            CaptureError::Vanished {
                path: path.to_path_buf(),
            }
        } else {
            CaptureError::Read {
                path: path.to_path_buf(),
                source,
            }
        }
    })
}

/// Fast path: if every file is a stat-cache hit and matches the tail manifest
/// exactly, the slice is unchanged and no manifest needs to be rebuilt.
pub(crate) fn fast_no_change(
    store: &Store,
    tail: &TailSlice,
    entries: &[WalkEntry],
    cache: &HashMap<String, StatCacheEntry>,
) -> Result<Option<usize>, CaptureError> {
    let manifest = read_tail_manifest(store, tail)?;
    if manifest.entries.len() != entries.len() {
        return Ok(None);
    }
    let by_path: HashMap<&str, &ManifestEntry> = manifest
        .entries
        .iter()
        .map(|entry| (entry.path.as_str(), entry))
        .collect();
    for entry in entries {
        let Some(tail_entry) = by_path.get(entry.path.as_str()) else {
            return Ok(None);
        };
        if entry.kind != WalkEntryKind::File || entry.mode != tail_entry.mode {
            return Ok(None);
        }
        let size = entry.size;
        let mtime = entry.mtime_ns;
        let file_id = file_identity_at(&entry.absolute_path);
        if size != tail_entry.size {
            return Ok(None);
        }
        let Some(cached) = cache.get(&entry.path) else {
            return Ok(None);
        };
        if !cache_matches(cached, size, mtime, file_id.as_deref())
            || cached.hash != tail_entry.blob_hash
        {
            return Ok(None);
        }
    }
    Ok(Some(entries.len()))
}

pub(crate) fn exclusion_patterns(root: &Path) -> (Vec<String>, Vec<String>) {
    // Every root uses the shared safety-only exclusion table and
    // contributes its own `.gitignore`; there is no primary-root noise profile.
    let mut patterns: Vec<String> = crate::checkpoint::ExcludeProfile::AllRoots
        .patterns()
        .map(str::to_owned)
        .collect();
    let mut gitignore_files = Vec::new();
    if root.join(".gitignore").is_file() {
        patterns.push("gitignore:.gitignore".into());
        gitignore_files.push(".gitignore".into());
    }
    (patterns, gitignore_files)
}

pub(crate) fn declared_or_child(declared_roots: &[String], path: &str) -> bool {
    declared_roots
        .iter()
        .any(|declared| path == declared || path.starts_with(&format!("{declared}/")))
}

#[cfg(windows)]
pub(crate) fn is_reparse_dir(path: &Path) -> bool {
    use std::os::windows::fs::MetadataExt;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    fs::symlink_metadata(path)
        .map(|metadata| {
            metadata.is_dir() && metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
        })
        .unwrap_or(false)
}

#[cfg(not(windows))]
pub(crate) fn is_reparse_dir(_path: &Path) -> bool {
    false
}

pub(crate) fn has_git_marker(dir: &Path) -> bool {
    let marker = dir.join(".git");
    let Ok(metadata) = fs::symlink_metadata(&marker) else {
        return false;
    };
    if metadata.is_dir() {
        return true;
    }
    if !metadata.is_file() {
        return false;
    }
    fs::read_to_string(&marker)
        .map(|contents| contents.trim_start().starts_with("gitdir:"))
        .unwrap_or(false)
}

pub(crate) fn gitmodule_paths(dir: &Path) -> Vec<String> {
    let Ok(contents) = fs::read_to_string(dir.join(".gitmodules")) else {
        return Vec::new();
    };
    contents
        .lines()
        .filter_map(|line| {
            let line = line.trim();
            let rest = line.strip_prefix("path")?.trim_start();
            let value = rest.strip_prefix('=')?.trim();
            if value.is_empty()
                || value.starts_with('/')
                || value.split('/').any(|part| part == "..")
            {
                return None;
            }
            Some(value.replace('\\', "/"))
        })
        .collect()
}

/// Discover nested repositories by reading `.git` markers and `.gitmodules`
/// directly (no git subprocess). Declared roots are excluded because they own
/// their own slice chain (0639 multi-root semantics).
pub(crate) fn discover_nested_roots(
    root: &Path,
    declared_roots: &[String],
) -> Result<Vec<String>, CaptureError> {
    let mut found = std::collections::BTreeSet::new();
    let mut stack = vec![(root.to_path_buf(), String::new())];
    while let Some((dir, relative)) = stack.pop() {
        if !relative.is_empty() && has_git_marker(&dir) {
            if !declared_or_child(declared_roots, &relative) {
                found.insert(relative);
            }
            continue;
        }
        for submodule in gitmodule_paths(&dir) {
            let relative_path = if relative.is_empty() {
                submodule
            } else {
                format!("{relative}/{submodule}")
            };
            let absolute = root.join(relative_path.replace('/', std::path::MAIN_SEPARATOR_STR));
            if absolute.is_dir() && !declared_or_child(declared_roots, &relative_path) {
                found.insert(relative_path);
            }
        }
        let entries = fs::read_dir(&dir).map_err(|source| CaptureError::Read {
            path: dir.clone(),
            source,
        })?;
        for entry in entries {
            let entry = entry.map_err(|source| CaptureError::Read {
                path: dir.clone(),
                source,
            })?;
            let name = entry.file_name();
            if name == std::ffi::OsStr::new(".git") {
                continue;
            }
            let path = entry.path();
            let metadata = fs::symlink_metadata(&path).map_err(|source| CaptureError::Read {
                path: path.clone(),
                source,
            })?;
            if !metadata.is_dir() || metadata.file_type().is_symlink() || is_reparse_dir(&path) {
                continue;
            }
            let Some(name) = name.to_str() else {
                continue;
            };
            let child = if relative.is_empty() {
                name.to_owned()
            } else {
                format!("{relative}/{name}")
            };
            if !found.contains(&child) {
                stack.push((path, child));
            }
        }
    }
    Ok(found.into_iter().collect())
}
