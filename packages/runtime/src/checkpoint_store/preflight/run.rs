use super::*;

pub fn run_preflight(
    store: &Store,
    options: &PreflightOptions,
) -> Result<PreflightReport, std::io::Error> {
    let mut report = PreflightReport {
        store_ok: true,
        ..PreflightReport::default()
    };
    let fsck = fsck_store(store, false)
        .map_err(|error| std::io::Error::other(format!("fsck failed during preflight: {error}")))?;
    report.fsck_clean = fsck.is_clean();
    for finding in &fsck.findings {
        let detail = format!("{:?} {}: {}", finding.kind, finding.path, finding.detail);
        if finding.action == FsckAction::Unrepairable {
            report.blockers.push(PreflightBlocker {
                code: "SELF_STORE_CORRUPT",
                root_id: String::new(),
                detail,
                paths: vec![finding.path.clone()],
            });
        } else {
            report.warnings.push(detail);
        }
    }

    for root_id in &options.roots {
        let root_report = preflight_root(store, root_id, options, &mut report)?;
        report.roots.push(root_report);
    }
    report.ok = report.blockers.is_empty();
    Ok(report)
}

pub(crate) fn preflight_root(
    store: &Store,
    root_id: &str,
    options: &PreflightOptions,
    report: &mut PreflightReport,
) -> Result<RootPreflight, std::io::Error> {
    let mut out = RootPreflight {
        root_id: root_id.to_owned(),
        ..RootPreflight::default()
    };
    let mut slices: BTreeMap<String, String> = BTreeMap::new();
    let dir = store.slice_dir(root_id);
    match fs::read_dir(&dir) {
        Ok(entries) => {
            for entry in entries {
                let entry = entry?;
                let path = entry.path();
                if path.extension().is_none_or(|ext| ext != "json") {
                    continue;
                }
                let bytes = match fs::read(&path) {
                    Ok(bytes) => bytes,
                    Err(error) => {
                        report.blockers.push(PreflightBlocker {
                            code: "SELF_STORE_CORRUPT",
                            root_id: root_id.to_owned(),
                            detail: format!("slice unreadable {}: {error}", path.display()),
                            paths: vec![path.display().to_string()],
                        });
                        continue;
                    }
                };
                let value: serde_json::Value = match serde_json::from_slice(&bytes) {
                    Ok(value) => value,
                    Err(error) => {
                        report.blockers.push(PreflightBlocker {
                            code: "SELF_STORE_CORRUPT",
                            root_id: root_id.to_owned(),
                            detail: format!("slice corrupt {}: {error}", path.display()),
                            paths: vec![path.display().to_string()],
                        });
                        continue;
                    }
                };
                let (Some(id), Some(manifest)) = (
                    value.get("id").and_then(|value| value.as_str()),
                    value.get("manifest").and_then(|value| value.as_str()),
                ) else {
                    report.blockers.push(PreflightBlocker {
                        code: "SELF_STORE_CORRUPT",
                        root_id: root_id.to_owned(),
                        detail: format!("slice missing id/manifest {}", path.display()),
                        paths: vec![path.display().to_string()],
                    });
                    continue;
                };
                slices.insert(id.to_owned(), manifest.to_owned());
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    out.store_slices = slices.len();

    let all_refs = refs::list_refs(store, root_id)?;
    out.mapped_refs = all_refs.len();
    let mapped_slices: BTreeSet<&str> = all_refs
        .iter()
        .map(|(_, record)| record.store_slice_id.as_str())
        .collect();
    for slice_id in slices.keys() {
        if !mapped_slices.contains(slice_id.as_str()) {
            out.unmapped_slices.push(slice_id.clone());
        }
    }
    if !out.unmapped_slices.is_empty() {
        report.blockers.push(PreflightBlocker {
            code: "STORE_SLICE_UNMAPPED",
            root_id: root_id.to_owned(),
            detail: format!(
                "{} store slices have no index/refs mapping",
                out.unmapped_slices.len()
            ),
            paths: out.unmapped_slices.clone(),
        });
    }
    for (_, record) in &all_refs {
        if !slices.contains_key(&record.store_slice_id) {
            report.blockers.push(PreflightBlocker {
                code: "SELF_REF_STORE_MISSING",
                root_id: root_id.to_owned(),
                detail: format!("ref {} points to missing store slice", record.git_ref),
                paths: vec![record.store_slice_id.clone()],
            });
        }
    }

    // Symlink scan over every mapped store slice manifest.
    let mut symlink_paths = Vec::new();
    for (slice_id, manifest_id) in &slices {
        let path = store.manifest_path(manifest_id);
        let bytes = match fs::read(&path) {
            Ok(bytes) => bytes,
            Err(error) => {
                report.blockers.push(PreflightBlocker {
                    code: "SELF_STORE_CORRUPT",
                    root_id: root_id.to_owned(),
                    detail: format!("manifest unreadable {}: {error}", path.display()),
                    paths: vec![slice_id.clone()],
                });
                continue;
            }
        };
        let manifest = match Manifest::parse_verified(&bytes, manifest_id) {
            Ok(manifest) => manifest,
            Err(error) => {
                report.blockers.push(PreflightBlocker {
                    code: "SELF_STORE_CORRUPT",
                    root_id: root_id.to_owned(),
                    detail: format!("manifest corrupt {}: {error}", path.display()),
                    paths: vec![slice_id.clone()],
                });
                continue;
            }
        };
        for entry in &manifest.entries {
            if entry.mode == FileMode::Symlink {
                symlink_paths.push(format!("{slice_id}:{}", entry.path));
            }
        }
    }
    out.symlink_blockers = symlink_paths;
    if !out.symlink_blockers.is_empty() {
        if options.allow_symlink_override {
            out.restricted = true;
            report.warnings.push(format!(
                "root {root_id} is restricted due to {} symlink entries (override set); restore must fail closed",
                out.symlink_blockers.len()
            ));
        } else {
            report.blockers.push(PreflightBlocker {
                code: "SELF_SYMLINK_BLOCKED",
                root_id: root_id.to_owned(),
                detail: format!(
                    "{} symlink entries; first: {}",
                    out.symlink_blockers.len(),
                    out.symlink_blockers.first().cloned().unwrap_or_default()
                ),
                paths: out.symlink_blockers.clone(),
            });
        }
    }
    Ok(out)
}
