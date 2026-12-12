use super::*;

/// Resolve the install directory from an env snapshot. Mirrors
/// `WorkspaceBackendPolicy.mxcInstallDir` on the CP side: product-owned only.
pub fn install_dir_from<F>(env: F) -> PathBuf
where
    F: Fn(&str) -> Option<String>,
{
    if let Some(raw) = env(MXC_INSTALL_DIR_ENV) {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed);
        }
    }
    if let Some(local) = env("LOCALAPPDATA").filter(|value| !value.trim().is_empty()) {
        return Path::new(local.trim()).join("Xihe").join("mxc");
    }
    if let Some(home) = env("HOME").filter(|value| !value.trim().is_empty()) {
        return Path::new(home.trim()).join(".xihe").join("mxc");
    }
    PathBuf::from(".xihe").join("mxc")
}

/// Product entry point: resolve using the live process environment.
pub fn resolve_mxc_executable() -> Result<ResolvedMxcExecutable, MxcResolveError> {
    resolve_from(|key| std::env::var(key).ok())
}

/// Launch-path variant: when nothing is installed we keep the historical bare
/// `wxc-exec.exe` program so the OS/PATH decides and the spawn error stays as
/// actionable as before. Every *invalid* state (bad manifest, checksum mismatch,
/// dangling override) still fails closed — only `NotFound` degrades.
pub fn resolve_mxc_executable_or_path() -> Result<ResolvedMxcExecutable, MxcResolveError> {
    match resolve_mxc_executable() {
        Ok(resolved) => Ok(resolved),
        Err(MxcResolveError::NotFound) => Ok(ResolvedMxcExecutable {
            path: PathBuf::from(WXC_EXEC_NAME),
            source: MxcExecutableSource::Path,
            version: None,
            checksum_verified: false,
            shadowed: None,
        }),
        Err(error) => Err(error),
    }
}

/// The probe gate shared by the CLI route tests and the capability probe.
///
/// Resolve through the product resolver first (`env > instance override > managed >
/// PATH`), then confirm the resolved **literal file** answers `--probe`. A bare
/// `wxc-exec.exe` name must not pass: `resolve_from` accepts real files only, so a
/// `Some` here is always a value the launch path accepts.
pub fn resolve_answering_probe() -> Option<PathBuf> {
    resolve_answering_probe_from(|key| std::env::var(key).ok())
}

/// Testable core for `resolve_answering_probe`: the env snapshot drives resolution
/// exactly like `resolve_from`, so synthetic inputs can be asserted without mutating
/// the process environment.
pub(crate) fn resolve_answering_probe_from<F>(env: F) -> Option<PathBuf>
where
    F: Fn(&str) -> Option<String> + Copy,
{
    let resolved = resolve_from(env).ok()?;
    let mut command = std::process::Command::new(&resolved.path);
    command
        .arg("--probe")
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // Same `CREATE_NO_WINDOW` (`0x0800_0000`) that
        // `process_guard::hide_console_window` applies; a bare probe must not
        // flash a console window and steal focus.
        command.creation_flags(0x0800_0000);
    }
    command
        .status()
        .map(|status| status.success())
        .unwrap_or(false)
        .then_some(resolved.path)
}

/// Testable core: every decision is driven by an explicit env snapshot.
pub fn resolve_from<F>(env: F) -> Result<ResolvedMxcExecutable, MxcResolveError>
where
    F: Fn(&str) -> Option<String> + Copy,
{
    let install_dir = install_dir_from(env);
    let mut shadowed: Option<MxcExecutableSource> = None;

    if let Some(raw) = env(MXC_EXECUTABLE_ENV) {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            let path = PathBuf::from(trimmed);
            if !path.is_file() {
                // Fail closed: an operator typo must not silently fall back to a
                // managed build the operator was trying to bypass.
                return Err(MxcResolveError::EnvOverrideMissing(path));
            }
            return Ok(ResolvedMxcExecutable {
                path,
                source: MxcExecutableSource::EnvOverride,
                version: None,
                checksum_verified: false,
                shadowed: shadow_probe(&install_dir),
            });
        }
    }

    if let Some(resolved) = read_instance_override(&install_dir)? {
        shadowed = shadow_probe(&install_dir);
        return Ok(ResolvedMxcExecutable {
            source: MxcExecutableSource::InstanceOverride,
            shadowed,
            ..resolved
        });
    }

    match read_managed_manifest(&install_dir) {
        Ok(Some(resolved)) => {
            return Ok(ResolvedMxcExecutable {
                shadowed: None,
                ..resolved
            });
        }
        Ok(None) => {}
        Err(error) => {
            // A manifest exists but is invalid or its checksum does not match. Returning
            // here (instead of continuing to PATH) is the whole point: "installed but
            // tampered with" must never execute.
            return Err(error);
        }
    }

    match find_on_path(env) {
        Some(path) => Ok(ResolvedMxcExecutable {
            path,
            source: MxcExecutableSource::Path,
            version: None,
            checksum_verified: false,
            shadowed,
        }),
        None => Err(MxcResolveError::NotFound),
    }
}
