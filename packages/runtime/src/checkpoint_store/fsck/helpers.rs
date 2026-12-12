use super::*;

pub(crate) fn io_error(path: &Path, source: std::io::Error) -> FsckError {
    FsckError::Io {
        path: path.to_path_buf(),
        source,
    }
}

pub(crate) fn collect_files(root: &Path, suffix: Option<&str>) -> Result<Vec<PathBuf>, FsckError> {
    let mut out = Vec::new();
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let entries = match fs::read_dir(&dir) {
            Ok(entries) => entries,
            Err(source) if source.kind() == std::io::ErrorKind::NotFound => continue,
            Err(source) => return Err(io_error(&dir, source)),
        };
        for entry in entries {
            let entry = entry.map_err(|source| io_error(&dir, source))?;
            let path = entry.path();
            let metadata = fs::symlink_metadata(&path).map_err(|source| io_error(&path, source))?;
            if metadata.is_dir() {
                stack.push(path);
            } else if metadata.is_file()
                && suffix.is_none_or(|suffix| path.extension().is_some_and(|ext| ext == suffix))
            {
                out.push(path);
            }
        }
    }
    out.sort();
    Ok(out)
}

pub(crate) fn relative(store: &Store, path: &Path) -> String {
    path.strip_prefix(store.root())
        .unwrap_or(path)
        .to_string_lossy()
        .replace('\\', "/")
}

pub(crate) fn read_json(path: &Path) -> Result<Value, FsckError> {
    let bytes = fs::read(path).map_err(|source| io_error(path, source))?;
    serde_json::from_slice(&bytes).map_err(|source| FsckError::Json {
        path: path.to_path_buf(),
        source,
    })
}

pub(crate) struct ManifestScan {
    pub(crate) manifests: HashMap<String, Manifest>,
    pub(crate) findings: Vec<FsckFinding>,
}

pub(crate) fn scan_manifests(store: &Store) -> Result<ManifestScan, FsckError> {
    let mut manifests = HashMap::new();
    let mut findings = Vec::new();
    for path in collect_files(&store.root().join("manifests"), Some("json"))? {
        let Some(stem) = path.file_stem().and_then(|stem| stem.to_str()) else {
            continue;
        };
        let bytes = fs::read(&path).map_err(|source| io_error(&path, source))?;
        match Manifest::parse(&bytes) {
            Ok(manifest) => match manifest.manifest_id() {
                Ok(id) if id == stem => {
                    manifests.insert(id, manifest);
                }
                Ok(id) => findings.push(FsckFinding {
                    kind: FsckFindingKind::CorruptManifest,
                    path: relative(store, &path),
                    detail: format!("filename id {stem} != content id {id}"),
                    action: FsckAction::Unrepairable,
                    repaired: false,
                }),
                Err(error) => findings.push(FsckFinding {
                    kind: FsckFindingKind::CorruptManifest,
                    path: relative(store, &path),
                    detail: error.to_string(),
                    action: FsckAction::Unrepairable,
                    repaired: false,
                }),
            },
            Err(error) => findings.push(FsckFinding {
                kind: FsckFindingKind::CorruptManifest,
                path: relative(store, &path),
                detail: error.to_string(),
                action: FsckAction::Unrepairable,
                repaired: false,
            }),
        }
    }
    Ok(ManifestScan {
        manifests,
        findings,
    })
}
