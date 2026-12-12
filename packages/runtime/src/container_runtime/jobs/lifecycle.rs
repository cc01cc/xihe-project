use super::*;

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
