//! Background job management via /tmp/xihe-jobs.

use super::*;

// ── Job management via /tmp/xihe-jobs ────────────────────────────────────
// Serialization contract: camelCase field names must match `sandbox::BackgroundProcess`;
// MCP `get/list_background_process` reads these keys, and a casing mismatch makes
// every field lookup fail.
#[derive(Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub(crate) struct JobInfo {
    pub(crate) job_id: String,
    pub(crate) workspace_id: String,
    pub(crate) command: String,
    pub(crate) status: String,
    pub(crate) pid: Option<String>,
    pub(crate) exit_code: Option<i32>,
    pub(crate) created_at: String,
    pub(crate) updated_at: Option<String>,
    pub(crate) stdout_preview: Option<String>,
    pub(crate) stderr_preview: Option<String>,
    /// CP profile's `timeoutSecs` (0 or absent = no limit).
    pub(crate) timeout_secs: Option<u64>,
}

pub(crate) async fn start_background_job(
    workspace_id: &str,
    command: &str,
    args: Vec<String>,
    timeout_secs: u64,
) -> Result<String, RuntimeError> {
    start_background_job_at(
        Path::new(JOB_DIR),
        workspace_id,
        command,
        args,
        timeout_secs,
    )
    .await
}

// Keep the wrapper script fixed and pass all user-controlled values as
// positional arguments. This preserves the explicit shell-command contract
// without interpolating command text, arguments, or paths into shell syntax.
/// Default background-job run limit: 60 minutes, overridable per request.
/// A caller passing 0 opts out of the limit.
pub(crate) const DEFAULT_JOB_TIMEOUT_SECS: u64 = 60 * 60;

pub(crate) fn resolve_job_timeout(requested: Option<u64>) -> u64 {
    match requested {
        None => DEFAULT_JOB_TIMEOUT_SECS,
        Some(0) => 0,
        Some(secs) => secs,
    }
}

pub(crate) const BACKGROUND_JOB_WRAPPER: &str = r#"job_dir="$1"
command="$2"
shift 2
printf '%s\n' "$$" > "$job_dir/pid"
sh -c "$command" xihe-shell "$@"
exit_code=$?
printf '%s\n' "$exit_code" > "$job_dir/exit"
printf '%s\n' succeeded > "$job_dir/meta"
"#;

pub(crate) fn background_wrapper_args(
    job_dir: &Path,
    command: &str,
    args: &[String],
) -> Vec<OsString> {
    let mut wrapper_args = vec![
        OsString::from("sh"),
        OsString::from("-c"),
        OsString::from(BACKGROUND_JOB_WRAPPER),
        OsString::from("xihe-job-wrapper"),
        job_dir.as_os_str().to_owned(),
        OsString::from(command),
    ];
    wrapper_args.extend(args.iter().map(OsString::from));
    wrapper_args
}

pub(crate) fn build_background_command(
    job_dir: &Path,
    command: &str,
    args: &[String],
    stdout: std::fs::File,
    stderr: std::fs::File,
) -> Command {
    // The job must run in its own session via `setsid`: otherwise it belongs to the
    // docker exec session and is killed when the oneshot process exits (measured).
    // The session leader's PGID equals the `$$` written to the `pid` file, so
    // `/bin/kill -- -<pid>` terminates the whole group.
    let mut cmd = Command::new("setsid");
    cmd.args(background_wrapper_args(job_dir, command, args))
        .stdin(Stdio::null())
        .stdout(Stdio::from(stdout))
        .stderr(Stdio::from(stderr))
        // Dropping the Tokio child handle must not terminate the detached job.
        .kill_on_drop(false);
    cmd
}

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

pub(crate) fn cancel_job(job_id: &str) -> Result<String, RuntimeError> {
    if !is_safe_job_id(job_id) {
        return Err(RuntimeError::InvalidPath(format!(
            "invalid job id: {job_id}"
        )));
    }
    let job_path = PathBuf::from(JOB_DIR).join(job_id);
    if !job_path.exists() {
        return Err(RuntimeError::InvalidPath(format!(
            "job not found: {job_id}"
        )));
    }
    let pid_str = std::fs::read_to_string(job_path.join("pid"))
        .map_err(|_| RuntimeError::InvalidPath("pid not found".into()))?;
    let pid_str = pid_str.trim();
    let pid_num: i32 = pid_str
        .parse()
        .map_err(|_| RuntimeError::InvalidPath("invalid pid".into()))?;

    // Phase 1: SIGTERM to process group (graceful shutdown)
    let _ = std::process::Command::new("sh")
        .arg("-c")
        .arg(format!("/bin/kill -TERM -- -{pid_num} 2>/dev/null"))
        .status();

    // Phase 2: Wait up to 3 seconds for graceful termination
    let mut terminated = false;
    for _ in 0..6 {
        std::thread::sleep(Duration::from_millis(500));
        if !process_group_alive(pid_num) {
            terminated = true;
            break;
        }
    }

    // Phase 3: SIGKILL if still running (force kill)
    if !terminated {
        let _ = std::process::Command::new("sh")
            .arg("-c")
            .arg(format!(
                "/bin/kill -9 -- -{pid_num} 2>/dev/null; kill -9 {pid_num} 2>/dev/null"
            ))
            .status();
        std::thread::sleep(Duration::from_millis(200));
    }

    // Phase 4: Verify process is gone (zombies do not count as alive)
    let still_alive = process_group_alive(pid_num);

    let status = if still_alive { "failed" } else { "cancelled" };
    std::fs::write(job_path.join("meta"), status).map_err(RuntimeError::Io)?;
    std::fs::write(job_path.join("updated_at"), chrono::Utc::now().to_rfc3339())
        .map_err(RuntimeError::Io)?;
    Ok(status.to_string())
}

/// Structured job-output paging: the single Runtime point read by CP's continue endpoint.
///
/// * `stream` = `stdout`（缺省）或 `stderr`；
/// * `limit` 按字节，缺省读到文件末尾；
/// * job 目录/输出文件缺失时返回 `available=false`（由 CP 决定 LOST/EXPIRED，
///   Runtime 不替调用方下结论）；
/// * `truncated` = 文件已达 `JOB_CAP`（周期清理用 `head -c` 封顶）。
pub(crate) fn read_job_output_json_at(
    job_root: &Path,
    job_id: &str,
    stream: &str,
    offset: Option<usize>,
    limit: Option<usize>,
) -> Result<serde_json::Value, RuntimeError> {
    if !is_safe_job_id(job_id) {
        return Err(RuntimeError::InvalidPath(format!(
            "invalid job id: {job_id}"
        )));
    }
    let stream = match stream {
        "" | "stdout" => "stdout",
        "stderr" => "stderr",
        other => {
            return Err(RuntimeError::InvalidPath(format!(
                "invalid stream: {other} (expected stdout|stderr)"
            )));
        }
    };
    let job_path = job_root.join(job_id);
    if !job_path.exists() {
        return Ok(serde_json::json!({
            "available": false,
            "jobId": job_id,
            "stream": stream,
            "reason": "job_missing",
        }));
    }
    let bytes = match std::fs::read(job_path.join(stream)) {
        Ok(bytes) => bytes,
        Err(_) => {
            return Ok(serde_json::json!({
                "available": false,
                "jobId": job_id,
                "stream": stream,
                "reason": "output_missing",
            }));
        }
    };
    let (start, end) = utf8_safe_chunk(&bytes, offset, limit);
    let job_status = std::fs::read_to_string(job_path.join("meta"))
        .map(|value| value.trim().to_string())
        .unwrap_or_else(|_| "unknown".to_string());
    Ok(serde_json::json!({
        "available": true,
        "jobId": job_id,
        "stream": stream,
        "data": String::from_utf8_lossy(&bytes[start..end]),
        "offset": start,
        "nextOffset": end,
        "sizeBytes": bytes.len(),
        "truncated": bytes.len() >= JOB_CAP,
        "jobStatus": job_status,
    }))
}

pub(crate) fn cleanup_expired_jobs() -> Result<usize, RuntimeError> {
    cleanup_expired_jobs_with(Path::new(JOB_DIR), JOB_TTL_SECS, process_group_alive)
}

/// Reclaims finished jobs whose last file activity is older than `ttl_secs`.
///
/// Guards:
///   * running jobs are never touched — liveness is decided by the job's
///     `meta` state plus a `kill -0` probe on the process group, never by a
///     directory mtime (long-running jobs do not update it);
///   * the expiry clock uses the newest **file** mtime inside the job dir
///     (meta/exit/stdout/...), not the directory entry itself.
pub(crate) fn cleanup_expired_jobs_with(
    job_dir: &Path,
    ttl_secs: u64,
    alive: impl Fn(i32) -> bool,
) -> Result<usize, RuntimeError> {
    let mut cleaned = 0;
    if !job_dir.exists() {
        return Ok(0);
    }
    let now = std::time::SystemTime::now();
    for entry in std::fs::read_dir(job_dir).map_err(RuntimeError::Io)? {
        let entry = entry.map_err(RuntimeError::Io)?;
        let job_path = entry.path();
        if !job_path.is_dir() {
            continue;
        }
        if job_is_running_with(&job_path, &alive) {
            continue;
        }
        let expired = job_last_file_activity(&job_path)
            .and_then(|last| now.duration_since(last).ok())
            .is_some_and(|elapsed| elapsed.as_secs() > ttl_secs);
        if expired {
            let _ = std::fs::remove_dir_all(&job_path);
            cleaned += 1;
            continue;
        }
        for fname in ["stdout", "stderr"] {
            let fpath = job_path.join(fname);
            if let Ok(md) = std::fs::metadata(&fpath)
                && md.len() > JOB_CAP as u64
            {
                let _ = std::process::Command::new("sh")
                    .arg("-c")
                    .arg(format!(
                        "head -c {} {} > {}.tmp && mv {}.tmp {}",
                        JOB_CAP,
                        fpath.display(),
                        fpath.display(),
                        fpath.display(),
                        fpath.display()
                    ))
                    .status();
            }
        }
    }
    Ok(cleaned)
}

/// A job is running when its recorded state says so and its process group is
/// still alive. Unknown or unreadable state is treated as running (fail safe:
/// never delete metadata we cannot judge).
pub(crate) fn job_is_running_with(job_path: &Path, alive: &impl Fn(i32) -> bool) -> bool {
    let meta = std::fs::read_to_string(job_path.join("meta")).unwrap_or_default();
    if meta.trim() != "running" {
        return false;
    }
    let Ok(pid) = std::fs::read_to_string(job_path.join("pid")) else {
        return true;
    };
    let pid = pid.trim();
    let Ok(pid_num) = pid.parse::<i32>() else {
        return true;
    };
    alive(pid_num)
}

/// Newest mtime across the job directory's files (never the directory itself).
pub(crate) fn job_last_file_activity(job_path: &Path) -> Option<std::time::SystemTime> {
    let entries = std::fs::read_dir(job_path).ok()?;
    let mut latest: Option<std::time::SystemTime> = None;
    for entry in entries.flatten() {
        if let Ok(md) = entry.metadata()
            && md.is_file()
            && let Ok(modified) = md.modified()
        {
            latest = Some(match latest {
                Some(prev) if prev >= modified => prev,
                _ => modified,
            });
        }
    }
    latest
}

/// Terminate jobs past their run limit and record the `timeout` terminal state.
/// Driven periodically by the host's cleanup channel (`cleanup_jobs` op), so no
/// watchdog process stays resident inside the container.
pub(crate) fn enforce_job_timeouts() -> Result<Vec<String>, RuntimeError> {
    enforce_job_timeouts_with(
        Path::new(JOB_DIR),
        chrono::Utc::now(),
        |pid| {
            std::process::Command::new("sh")
                .arg("-c")
                .arg(format!(
                    "/bin/kill -0 -- -{pid} 2>/dev/null || kill -0 {pid} 2>/dev/null"
                ))
                .status()
                .map(|s| s.success())
                .unwrap_or(false)
        },
        |pid| {
            let _ = std::process::Command::new("sh")
                .arg("-c")
                .arg(format!("/bin/kill -TERM -- -{pid} 2>/dev/null"))
                .status();
            std::thread::sleep(Duration::from_secs(1));
            let _ = std::process::Command::new("sh")
                .arg("-c")
                .arg(format!(
                    "/bin/kill -9 -- -{pid} 2>/dev/null; kill -9 {pid} 2>/dev/null"
                ))
                .status();
        },
    )
}

pub(crate) fn enforce_job_timeouts_with(
    job_dir: &Path,
    now: chrono::DateTime<chrono::Utc>,
    alive: impl Fn(i32) -> bool,
    kill: impl Fn(i32),
) -> Result<Vec<String>, RuntimeError> {
    let mut enforced = Vec::new();
    if !job_dir.exists() {
        return Ok(enforced);
    }
    for entry in std::fs::read_dir(job_dir).map_err(RuntimeError::Io)? {
        let entry = entry.map_err(RuntimeError::Io)?;
        let job_path = entry.path();
        if !job_path.is_dir() || !job_is_running_with(&job_path, &alive) {
            continue;
        }
        let limit = std::fs::read_to_string(job_path.join("timeout_secs"))
            .ok()
            .and_then(|raw| raw.trim().parse::<u64>().ok())
            .unwrap_or(0);
        if limit == 0 {
            continue;
        }
        let started = std::fs::read_to_string(job_path.join("started_at"))
            .ok()
            .and_then(|raw| chrono::DateTime::parse_from_rfc3339(raw.trim()).ok())
            .map(|parsed| parsed.with_timezone(&chrono::Utc));
        let Some(started) = started else { continue };
        let elapsed = (now - started).num_seconds().max(0) as u64;
        // The run limit is judged on accumulated running time: time frozen while the
        // container was paused (docker pause / idle reclaim) is subtracted from elapsed.
        let paused_total = std::fs::read_to_string(job_path.join("paused_total_secs"))
            .ok()
            .and_then(|raw| raw.trim().parse::<u64>().ok())
            .unwrap_or(0);
        let effective_elapsed = elapsed.saturating_sub(paused_total);
        // 到达时限即终止（`num_seconds` 截断到秒：elapsed==limit 时已到点）。
        if effective_elapsed < limit {
            continue;
        }
        let pid = std::fs::read_to_string(job_path.join("pid"))
            .ok()
            .and_then(|raw| raw.trim().parse::<i32>().ok());
        if let Some(pid) = pid {
            kill(pid);
        }
        let _ = std::fs::write(job_path.join("meta"), "timeout");
        let _ = std::fs::write(job_path.join("exit"), "143");
        let _ = std::fs::write(job_path.join("updated_at"), chrono::Utc::now().to_rfc3339());
        enforced.push(entry.file_name().to_string_lossy().to_string());
    }
    Ok(enforced)
}

/// Mark running jobs with `paused_at` before the container is paused.
/// The host calls this before `pause_container`, while the container can still exec.
pub(crate) fn mark_jobs_paused_at(
    job_dir: &Path,
    now: chrono::DateTime<chrono::Utc>,
    alive: impl Fn(i32) -> bool,
) -> Result<usize, RuntimeError> {
    let mut marked = 0;
    if !job_dir.exists() {
        return Ok(0);
    }
    for entry in std::fs::read_dir(job_dir).map_err(RuntimeError::Io)? {
        let entry = entry.map_err(RuntimeError::Io)?;
        let job_path = entry.path();
        if !job_path.is_dir() || !job_is_running_with(&job_path, &alive) {
            continue;
        }
        if job_path.join("paused_at").exists() {
            continue;
        }
        let _ = std::fs::write(job_path.join("paused_at"), now.to_rfc3339());
        marked += 1;
    }
    Ok(marked)
}

/// 容器恢复后把暂停时长累加进 `paused_total_secs` 并清除标记；
/// 暂停期不要求进程可探活（冻结中的探活必然失败）。
pub(crate) fn resume_jobs_paused_at(
    job_dir: &Path,
    now: chrono::DateTime<chrono::Utc>,
) -> Result<usize, RuntimeError> {
    let mut resumed = 0;
    if !job_dir.exists() {
        return Ok(0);
    }
    for entry in std::fs::read_dir(job_dir).map_err(RuntimeError::Io)? {
        let entry = entry.map_err(RuntimeError::Io)?;
        let job_path = entry.path();
        if !job_path.is_dir() {
            continue;
        }
        let paused_at_path = job_path.join("paused_at");
        let Ok(raw) = std::fs::read_to_string(&paused_at_path) else {
            continue;
        };
        let delta = chrono::DateTime::parse_from_rfc3339(raw.trim())
            .map(|parsed| {
                (now - parsed.with_timezone(&chrono::Utc))
                    .num_seconds()
                    .max(0) as u64
            })
            .unwrap_or(0);
        let total = std::fs::read_to_string(job_path.join("paused_total_secs"))
            .ok()
            .and_then(|value| value.trim().parse::<u64>().ok())
            .unwrap_or(0)
            .saturating_add(delta);
        let _ = std::fs::write(job_path.join("paused_total_secs"), total.to_string());
        let _ = std::fs::remove_file(&paused_at_path);
        resumed += 1;
    }
    Ok(resumed)
}
