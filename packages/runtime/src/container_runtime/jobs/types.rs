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
