use super::*;

pub(crate) fn spawn_pump<R: Read + Send + 'static>(
    reader: R,
    path: PathBuf,
    entry: Arc<JobEntry>,
    stream: OutputStream,
) {
    let _ = std::thread::Builder::new()
        .name(format!("job-pump-{}", stream.as_str()))
        .spawn(move || {
            let counters = match stream {
                OutputStream::Stdout => &entry.stdout,
                OutputStream::Stderr => &entry.stderr,
            };
            output::pump_stream(reader, &path, counters);
        });
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn build_command(plan: &LaunchPlan) -> Command {
    if plan.shell {
        let mut command = Command::new("cmd");
        command.arg("/C").arg(&plan.program).args(&plan.args);
        command
    } else {
        let mut command = Command::new(&plan.program);
        command.args(&plan.args);
        command
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn is_transient_spawn_error(error: &std::io::Error) -> bool {
    error
        .raw_os_error()
        .map(|code| TRANSIENT_SPAWN_ERROR_CODES.contains(&code))
        .unwrap_or(false)
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn process_creation_message(error: &std::io::Error, attempts: usize) -> String {
    let detail = match error.raw_os_error() {
        Some(code) => {
            let hint = match code {
                8 => " ERROR_NOT_ENOUGH_MEMORY",
                14 => " ERROR_OUTOFMEMORY",
                1450 => " ERROR_NO_SYSTEM_RESOURCES",
                232 => " (0x800700E8 reported by CreateProcess)",
                _ => "",
            };
            let hresult = 0x8007_0000u32 | (code as u32);
            format!(" (os error {code}, 0x{hresult:08X}{hint})")
        }
        None => String::new(),
    };
    format!(
        "process creation failed after {attempts} attempt(s){detail}: {error}; \
         when the host is under memory pressure retry after other jobs finish"
    )
}

/// Spawns a job child, retrying only transient resource-exhaustion failures.
///
/// `ERROR_NOT_ENOUGH_MEMORY` and friends can hit when several MXC jobs start at
/// the same moment; the scheduler is still making progress, so a short bounded
/// backoff is enough. Everything else (bad path, access denied) fails at once.
#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn spawn_with_bounded_retry(command: &mut Command) -> Result<Child, JobEngineError> {
    spawn_with_retry(|| command.spawn())
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn spawn_with_retry<F>(mut spawn: F) -> Result<Child, JobEngineError>
where
    F: FnMut() -> std::io::Result<Child>,
{
    let mut retries = 0usize;
    loop {
        match spawn() {
            Ok(child) => return Ok(child),
            Err(error) => {
                if retries < SPAWN_RETRY_DELAYS_MS.len() && is_transient_spawn_error(&error) {
                    let delay_ms = SPAWN_RETRY_DELAYS_MS[retries];
                    retries += 1;
                    tracing::warn!(
                        os_error = error.raw_os_error().unwrap_or_default(),
                        attempt = retries,
                        delay_ms,
                        "job engine: transient process creation failure; retrying"
                    );
                    std::thread::sleep(Duration::from_millis(delay_ms));
                    continue;
                }
                return Err(JobEngineError::Unavailable(process_creation_message(
                    &error,
                    retries + 1,
                )));
            }
        }
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
/// The `cwd` must resolve inside the authorized grants; anything else fails
/// closed (spec invariant #2).
pub(crate) fn validate_cwd(plan: &LaunchPlan) -> Result<PathBuf, JobEngineError> {
    let candidate = match plan.cwd.clone() {
        Some(path) if !path.as_os_str().is_empty() => path,
        _ => plan
            .grants
            .read_write_roots
            .first()
            .cloned()
            .ok_or_else(|| {
                JobEngineError::InvalidPath(
                    "launch plan has no cwd and no writable grant".to_string(),
                )
            })?,
    };
    let canonical = fs::canonicalize(&candidate)
        .map_err(|error| JobEngineError::InvalidPath(format!("cwd is not accessible: {error}")))?;
    let mut roots: Vec<PathBuf> = Vec::new();
    roots.extend(plan.grants.read_write_roots.iter().cloned());
    roots.extend(plan.grants.read_only_roots.iter().cloned());
    let normalized = normalize_path(&canonical);
    let allowed = roots.iter().any(|root| {
        fs::canonicalize(root)
            .map(|canonical_root| path_is_within(&normalized, &normalize_path(&canonical_root)))
            .unwrap_or(false)
    });
    if allowed {
        Ok(canonical)
    } else {
        Err(JobEngineError::InvalidPath(format!(
            "cwd {} is outside the authorized grants",
            canonical.display()
        )))
    }
}

pub(crate) fn sanitize_job_id(job_id: &str) -> String {
    let mut sanitized: String = job_id
        .chars()
        .map(|value| {
            if value.is_ascii_alphanumeric() || value == '-' || value == '_' {
                value
            } else {
                '_'
            }
        })
        .take(96)
        .collect();
    if sanitized.is_empty() {
        sanitized.push_str("job");
    }
    sanitized
}
