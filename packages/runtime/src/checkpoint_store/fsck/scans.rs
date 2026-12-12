use super::*;

pub(crate) fn scan_slices(
    store: &Store,
    manifests: &HashMap<String, Manifest>,
) -> Result<Vec<FsckFinding>, FsckError> {
    let mut findings = Vec::new();
    let root = store.root().join("slices");
    let entries = match fs::read_dir(&root) {
        Ok(entries) => entries,
        Err(source) if source.kind() == std::io::ErrorKind::NotFound => return Ok(findings),
        Err(source) => return Err(io_error(&root, source)),
    };
    for root_entry in entries {
        let root_entry = root_entry.map_err(|source| io_error(&root, source))?;
        let root_path = root_entry.path();
        if !root_path.is_dir() {
            continue;
        }
        let root_id = root_entry.file_name().to_string_lossy().to_string();
        let mut slices = collect_files(&root_path, Some("json"))?;
        slices.sort();
        let mut previous: Option<String> = None;
        for slice_path in slices {
            let value = match read_json(&slice_path) {
                Ok(value) => value,
                Err(error) => {
                    findings.push(FsckFinding {
                        kind: FsckFindingKind::CorruptSlice,
                        path: relative(store, &slice_path),
                        detail: error.to_string(),
                        action: FsckAction::Unrepairable,
                        repaired: false,
                    });
                    previous = None;
                    continue;
                }
            };
            let id = value.get("id").and_then(Value::as_str).unwrap_or_default();
            let parent = value.get("parent").and_then(Value::as_str);
            let manifest_id = value
                .get("manifest")
                .and_then(Value::as_str)
                .unwrap_or_default();
            if parent != previous.as_deref() {
                findings.push(FsckFinding {
                    kind: FsckFindingKind::OrphanSlice,
                    path: relative(store, &slice_path),
                    detail: format!(
                        "root {root_id}: parent {parent:?} does not match previous slice {previous:?}"
                    ),
                    action: FsckAction::Unrepairable,
                    repaired: false,
                });
            }
            let Some(manifest) = manifests.get(manifest_id) else {
                findings.push(FsckFinding {
                    kind: FsckFindingKind::OrphanSlice,
                    path: relative(store, &slice_path),
                    detail: format!("slice {id} references missing manifest {manifest_id}"),
                    action: FsckAction::Unrepairable,
                    repaired: false,
                });
                previous = Some(id.to_owned());
                continue;
            };
            let merkle_ok = value.get("merkle_root").and_then(Value::as_str)
                == Some(manifest.merkle_root.as_str());
            let entries_ok = value.get("entry_count").and_then(Value::as_u64)
                == Some(manifest.entries.len() as u64);
            let bytes_ok =
                value.get("total_bytes").and_then(Value::as_u64) == Some(manifest.total_bytes);
            if !merkle_ok || !entries_ok || !bytes_ok {
                findings.push(FsckFinding {
                    kind: FsckFindingKind::OrphanSlice,
                    path: relative(store, &slice_path),
                    detail: format!("slice {id} summary does not match manifest {manifest_id}"),
                    action: FsckAction::Unrepairable,
                    repaired: false,
                });
            }
            previous = Some(id.to_owned());
        }
    }
    Ok(findings)
}

pub(crate) fn referenced_blobs(
    manifests: &HashMap<String, Manifest>,
) -> HashMap<String, HashSet<String>> {
    let mut refs: HashMap<String, HashSet<String>> = HashMap::new();
    for (manifest_id, manifest) in manifests {
        for entry in &manifest.entries {
            refs.entry(entry.blob_hash.clone())
                .or_default()
                .insert(manifest_id.clone());
        }
    }
    refs
}

pub(crate) fn scan_blobs(
    store: &Store,
    refs: &HashMap<String, HashSet<String>>,
    corrupt_manifests: bool,
) -> Result<Vec<FsckFinding>, FsckError> {
    let mut findings = Vec::new();
    for path in collect_files(&store.root().join("objects"), None)? {
        let Some(hash) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        if hash.len() != 64 || !hash.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            continue;
        }
        let referenced = refs.contains_key(hash);
        match read_blob(store.root(), hash) {
            Ok(_) if !referenced => findings.push(FsckFinding {
                kind: FsckFindingKind::OrphanBlob,
                path: relative(store, &path),
                detail: "blob is not referenced by any valid manifest".into(),
                action: if corrupt_manifests {
                    FsckAction::ReportOnly
                } else {
                    FsckAction::AutoRepair
                },
                repaired: false,
            }),
            Ok(_) => {}
            Err(error) => findings.push(FsckFinding {
                kind: FsckFindingKind::TruncatedBlob,
                path: relative(store, &path),
                detail: error.to_string(),
                action: if referenced || corrupt_manifests {
                    FsckAction::Unrepairable
                } else {
                    FsckAction::AutoRepair
                },
                repaired: false,
            }),
        }
    }
    for hash in refs.keys() {
        if !blob_path(store.root(), hash).is_file() {
            findings.push(FsckFinding {
                kind: FsckFindingKind::MissingBlob,
                path: format!("objects/{}/{}/{}", &hash[0..2], &hash[2..4], hash),
                detail: "manifest references a blob that is missing".into(),
                action: FsckAction::Unrepairable,
                repaired: false,
            });
        }
    }
    Ok(findings)
}

pub(crate) fn scan_cache(store: &Store) -> Result<Vec<FsckFinding>, FsckError> {
    let mut findings = Vec::new();
    let dir = store.root().join("index").join("stat");
    for path in collect_files(&dir, Some("json"))? {
        let value = match read_json(&path) {
            Ok(value) => value,
            Err(_) => continue, // corrupt cache is disposable; capture ignores it
        };
        let Some(entries) = value.get("entries").and_then(Value::as_object) else {
            continue;
        };
        let root_id = path
            .file_stem()
            .and_then(|stem| stem.to_str())
            .unwrap_or("?");
        for (entry_path, entry) in entries {
            let Some(hash) = entry.get("hash").and_then(Value::as_str) else {
                continue;
            };
            if hash.len() != 64 || !blob_path(store.root(), hash).is_file() {
                findings.push(FsckFinding {
                    kind: FsckFindingKind::CacheStale,
                    path: relative(store, &path),
                    detail: format!(
                        "root {root_id}: cache entry {entry_path} points to missing blob {hash}"
                    ),
                    action: FsckAction::AutoRepair,
                    repaired: false,
                });
            }
        }
    }
    Ok(findings)
}

pub(crate) fn write_repair_journal(
    store: &Store,
    report: &FsckReport,
) -> Result<PathBuf, FsckError> {
    let at_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0);
    let journal_path = store
        .root()
        .join("gc")
        .join(format!("{at_ms:013}-fsck.json"));
    let planned: Vec<String> = report
        .findings
        .iter()
        .filter(|finding| finding.action == FsckAction::AutoRepair)
        .map(|finding| finding.path.clone())
        .collect();
    let body = serde_json::json!({
        "v": 1,
        "state": "planned",
        "at_ms": at_ms,
        "planned": planned,
    });
    let bytes = serde_json::to_vec(&body).map_err(|source| FsckError::Json {
        path: journal_path.clone(),
        source,
    })?;
    store.write_atomic(&journal_path, &bytes)?;
    Ok(journal_path)
}
