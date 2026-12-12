use super::*;

pub(crate) async fn start_background_job_at(
    job_dir: &Path,
    workspace_id: &str,
    command: &str,
    args: Vec<String>,
    timeout_secs: u64,
) -> Result<String, RuntimeError> {
    std::fs::create_dir_all(job_dir).map_err(RuntimeError::Io)?;
    // The slot budget counts only directories that hold a `command` file:
    // sync-output bundles use their own 100 slots (JOB_DIR_SLOTS) and do not
    // consume background-job slots.
    let jobs = count_background_jobs(job_dir);
    if jobs >= JOB_DIR_SLOTS {
        return Err(RuntimeError::InvalidPath(format!(
            "job limit reached ({JOB_DIR_SLOTS})"
        )));
    }
    let job_id = uuid::Uuid::new_v4().to_string();
    let job_path = job_dir.join(&job_id);
    std::fs::create_dir_all(&job_path).map_err(RuntimeError::Io)?;
    let now = chrono::Utc::now().to_rfc3339();
    std::fs::write(job_path.join("meta"), "running").map_err(RuntimeError::Io)?;
    std::fs::write(job_path.join("command"), command).map_err(RuntimeError::Io)?;
    std::fs::write(job_path.join("workspace_id"), workspace_id).map_err(RuntimeError::Io)?;
    std::fs::write(job_path.join("started_at"), &now).map_err(RuntimeError::Io)?;
    std::fs::write(job_path.join("updated_at"), &now).map_err(RuntimeError::Io)?;
    if timeout_secs > 0 {
        std::fs::write(job_path.join("timeout_secs"), timeout_secs.to_string())
            .map_err(RuntimeError::Io)?;
    }
    let stdout = std::fs::File::create(job_path.join("stdout")).map_err(RuntimeError::Io)?;
    let stderr = std::fs::File::create(job_path.join("stderr")).map_err(RuntimeError::Io)?;
    let mut cmd = build_background_command(&job_path, command, &args, stdout, stderr);
    let child = cmd
        .spawn()
        .map_err(|e| RuntimeError::Command(format!("failed to detach background job: {e}")))?;
    let pid = child
        .id()
        .ok_or_else(|| RuntimeError::Command("detached background job has no pid".into()))?;
    // `setsid` makes this PID both the process-group leader and its PGID on
    // Linux. Write it before dropping the handle so cancel/status can race
    // safely with the wrapper's own metadata initialization.
    std::fs::write(job_path.join("pid"), pid.to_string()).map_err(RuntimeError::Io)?;
    drop(child);
    Ok(job_id)
}

pub(crate) fn list_jobs() -> Result<Vec<JobInfo>, RuntimeError> {
    list_jobs_at(Path::new(JOB_DIR))
}

pub(crate) fn list_jobs_at(job_dir: &Path) -> Result<Vec<JobInfo>, RuntimeError> {
    let mut jobs = Vec::new();
    if !job_dir.exists() {
        return Ok(jobs);
    }
    // A directory without a `command` file is a sync-output bundle, not a background
    // process; it must not masquerade as a job through `list_background_processes`.
    let job_ids: Vec<String> = std::fs::read_dir(job_dir)
        .map_err(RuntimeError::Io)?
        .filter_map(Result::ok)
        .filter(|entry| entry.path().is_dir() && entry.path().join("command").exists())
        .map(|entry| entry.file_name().to_string_lossy().to_string())
        .collect();
    for job_id in job_ids {
        if let Ok(job) = get_job_at(job_dir, &job_id) {
            jobs.push(job);
        }
    }
    Ok(jobs)
}

/// 后台 job 槽位计数：只数含 `command` 的目录（同步 bundle 走独立预算）。
pub(crate) fn count_background_jobs(job_dir: &Path) -> usize {
    std::fs::read_dir(job_dir)
        .map(|entries| {
            entries
                .filter_map(Result::ok)
                .filter(|entry| entry.path().is_dir() && entry.path().join("command").exists())
                .count()
        })
        .unwrap_or_default()
}

pub(crate) fn get_job(job_id: &str) -> Result<JobInfo, RuntimeError> {
    get_job_at(Path::new(JOB_DIR), job_id)
}

pub(crate) fn get_job_at(job_dir: &Path, job_id: &str) -> Result<JobInfo, RuntimeError> {
    if !is_safe_job_id(job_id) {
        return Err(RuntimeError::InvalidPath(format!(
            "invalid job id: {job_id}"
        )));
    }
    let job_path = job_dir.join(job_id);
    if !job_path.exists() {
        return Err(RuntimeError::InvalidPath(format!(
            "job not found: {job_id}"
        )));
    }
    // A directory without a `command` file is a sync-output bundle; reading it as a
    // background job would return an empty-command pseudo job, so reject it here.
    if !job_path.join("command").exists() {
        return Err(RuntimeError::InvalidPath(format!(
            "not a background job: {job_id}"
        )));
    }
    let meta = std::fs::read_to_string(job_path.join("meta"))
        .unwrap_or_else(|_| "unknown".to_string())
        .trim()
        .to_string();
    let command = std::fs::read_to_string(job_path.join("command"))
        .unwrap_or_default()
        .trim()
        .to_string();
    let workspace_id = std::fs::read_to_string(job_path.join("workspace_id"))
        .unwrap_or_default()
        .trim()
        .to_string();
    let pid = std::fs::read_to_string(job_path.join("pid"))
        .ok()
        .map(|s| s.trim().to_string());
    let started_at = std::fs::read_to_string(job_path.join("started_at"))
        .unwrap_or_default()
        .trim()
        .to_string();
    let updated_at = std::fs::read_to_string(job_path.join("updated_at"))
        .ok()
        .map(|s| s.trim().to_string());
    let exit_code = std::fs::read_to_string(job_path.join("exit"))
        .ok()
        .and_then(|s| s.trim().parse::<i32>().ok());
    let timeout_secs = std::fs::read_to_string(job_path.join("timeout_secs"))
        .ok()
        .and_then(|s| s.trim().parse::<u64>().ok());
    let stdout_preview = std::fs::read(job_path.join("stdout")).ok().map(|bytes| {
        let preview =
            String::from_utf8_lossy(&bytes[..bytes.len().min(JOB_PREVIEW_BYTES)]).to_string();
        if bytes.len() > JOB_PREVIEW_BYTES {
            preview + "..."
        } else {
            preview
        }
    });
    let stderr_preview = std::fs::read(job_path.join("stderr")).ok().map(|bytes| {
        let preview =
            String::from_utf8_lossy(&bytes[..bytes.len().min(JOB_PREVIEW_BYTES)]).to_string();
        if bytes.len() > JOB_PREVIEW_BYTES {
            preview + "..."
        } else {
            preview
        }
    });
    let status = if meta == "running" {
        if let Some(pid_str) = &pid {
            if let Ok(pid_num) = pid_str.parse::<i32>() {
                let still_running = std::process::Command::new("sh")
                    .arg("-c")
                    .arg(format!(
                        "/bin/kill -0 -- -{pid_num} 2>/dev/null || kill -0 {pid_num} 2>/dev/null"
                    ))
                    .status()
                    .map(|s| s.success())
                    .unwrap_or(false);
                if !still_running {
                    if exit_code.is_some() {
                        "succeeded".to_string()
                    } else {
                        "failed".to_string()
                    }
                } else {
                    "running".to_string()
                }
            } else {
                meta
            }
        } else {
            meta
        }
    } else {
        meta
    };
    Ok(JobInfo {
        job_id: job_id.to_string(),
        workspace_id,
        command,
        status,
        pid,
        exit_code,
        created_at: started_at,
        updated_at,
        stdout_preview,
        stderr_preview,
        timeout_secs,
    })
}
