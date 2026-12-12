use super::*;

/// Best-effort view of what a managed install would answer, for the CP snapshot.
pub(crate) fn shadow_probe(install_dir: &Path) -> Option<MxcExecutableSource> {
    if install_dir.join(INSTALL_MANIFEST_NAME).is_file() {
        Some(MxcExecutableSource::ManagedManifest)
    } else {
        None
    }
}

pub(crate) fn read_instance_override(
    install_dir: &Path,
) -> Result<Option<ResolvedMxcExecutable>, MxcResolveError> {
    let manifest = install_dir.join(INSTANCE_OVERRIDE_NAME);
    if !manifest.is_file() {
        return Ok(None);
    }
    let raw = std::fs::read_to_string(&manifest)
        .map_err(|error| MxcResolveError::OverrideInvalid(error.to_string()))?;
    let parsed: InstanceOverride = serde_json::from_str(&raw)
        .map_err(|error| MxcResolveError::OverrideInvalid(error.to_string()))?;
    let path = PathBuf::from(parsed.executable.trim());
    if path.as_os_str().is_empty() || !path.is_absolute() {
        return Err(MxcResolveError::OverrideInvalid(
            "override executable must be an absolute path".to_string(),
        ));
    }
    if !path.is_file() {
        return Err(MxcResolveError::InstanceOverrideMissing(path));
    }
    Ok(Some(ResolvedMxcExecutable {
        path,
        source: MxcExecutableSource::InstanceOverride,
        version: None,
        checksum_verified: false,
        shadowed: None,
    }))
}

pub(crate) fn read_managed_manifest(
    install_dir: &Path,
) -> Result<Option<ResolvedMxcExecutable>, MxcResolveError> {
    let manifest_path = install_dir.join(INSTALL_MANIFEST_NAME);
    if !manifest_path.is_file() {
        return Ok(None);
    }
    let raw = std::fs::read_to_string(&manifest_path)
        .map_err(|error| MxcResolveError::ManifestInvalid(error.to_string()))?;
    let parsed: InstallManifest = serde_json::from_str(&raw)
        .map_err(|error| MxcResolveError::ManifestInvalid(error.to_string()))?;
    let declared = PathBuf::from(parsed.executable.trim());
    let path = if declared.is_absolute() {
        declared
    } else {
        install_dir.join(declared)
    };
    if !path.is_file() {
        return Err(MxcResolveError::ManifestInvalid(format!(
            "manifest executable not found: {}",
            path.display()
        )));
    }
    let actual =
        sha256_file(&path).map_err(|error| MxcResolveError::ManifestInvalid(error.to_string()))?;
    let expected = parsed.sha256.trim().to_ascii_lowercase();
    if actual.to_ascii_lowercase() != expected {
        return Err(MxcResolveError::ChecksumMismatch { expected, actual });
    }
    Ok(Some(ResolvedMxcExecutable {
        path,
        source: MxcExecutableSource::ManagedManifest,
        version: Some(parsed.version),
        checksum_verified: true,
        shadowed: None,
    }))
}

pub(crate) fn find_on_path<F>(env: F) -> Option<PathBuf>
where
    F: Fn(&str) -> Option<String>,
{
    let raw = env("PATH")?;
    let separator = if cfg!(windows) { ';' } else { ':' };
    for entry in raw.split(separator) {
        let trimmed = entry.trim().trim_matches('"');
        if trimmed.is_empty() {
            continue;
        }
        let candidate = Path::new(trimmed).join(WXC_EXEC_NAME);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

pub fn sha256_file(path: &Path) -> std::io::Result<String> {
    use std::io::Read;
    let mut file = std::fs::File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0u8; 64 * 1024];
    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
    }
    Ok(hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect())
}
