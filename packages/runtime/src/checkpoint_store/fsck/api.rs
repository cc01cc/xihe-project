use super::*;

pub fn fsck_store(store: &Store, repair: bool) -> Result<FsckReport, FsckError> {
    let _lock = store.lock()?;
    let manifest_scan = scan_manifests(store)?;
    let corrupt_manifests = !manifest_scan.findings.is_empty();
    let refs = referenced_blobs(&manifest_scan.manifests);
    let mut findings = manifest_scan.findings;
    findings.extend(scan_slices(store, &manifest_scan.manifests)?);
    findings.extend(scan_blobs(store, &refs, corrupt_manifests)?);
    findings.extend(scan_cache(store)?);
    findings
        .sort_by(|left, right| (left.kind as u8, &left.path).cmp(&(right.kind as u8, &right.path)));

    let mut report = FsckReport {
        findings,
        repaired: false,
        journal: None,
    };
    if !repair || report.is_clean() {
        return Ok(report);
    }
    // Never unlink an orphan blob while a corrupt manifest could still refer to it.
    if corrupt_manifests {
        for finding in &mut report.findings {
            if finding.kind == FsckFindingKind::OrphanBlob
                && finding.action == FsckAction::AutoRepair
            {
                finding.action = FsckAction::ReportOnly;
                finding
                    .detail
                    .push_str(" (repair skipped: corrupt manifest exists)");
            }
        }
    }
    let journal = write_repair_journal(store, &report)?;
    report.journal = Some(journal);
    report.repaired = true;

    for finding in &mut report.findings {
        if finding.action != FsckAction::AutoRepair {
            continue;
        }
        let path = store.root().join(&finding.path);
        if finding.kind == FsckFindingKind::OrphanBlob
            || finding.kind == FsckFindingKind::TruncatedBlob
        {
            match fs::remove_file(&path) {
                Ok(()) => finding.repaired = true,
                Err(source) if source.kind() == std::io::ErrorKind::NotFound => {
                    finding.repaired = true;
                }
                Err(source) => return Err(io_error(&path, source)),
            }
        } else if finding.kind == FsckFindingKind::CacheStale {
            // Cache is disposable; rewrite it after removing stale entries.
            let value = read_json(&path)?;
            let Some(entries) = value.get("entries").and_then(Value::as_object) else {
                continue;
            };
            let mut retained = serde_json::Map::new();
            for (entry_path, entry) in entries {
                let Some(hash) = entry.get("hash").and_then(Value::as_str) else {
                    continue;
                };
                if blob_path(store.root(), hash).is_file() {
                    retained.insert(entry_path.clone(), entry.clone());
                }
            }
            let rewritten = serde_json::json!({ "v": 1, "entries": retained });
            let bytes = serde_json::to_vec(&rewritten).map_err(|source| FsckError::Json {
                path: path.clone(),
                source,
            })?;
            // Cache has no durability contract; missing on crash means full rehash.
            let _ = fs::remove_file(&path);
            store.write_atomic(&path, &bytes)?;
            finding.repaired = true;
        }
    }
    Ok(report)
}
