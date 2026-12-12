use super::*;

/// 引擎错误 → RuntimeError（保持既有对外错误面）。
/// The file worker answers on stdout, but `JobEngine` caps a single
/// `read_output` at `READ_MAX_LIMIT` (1 MiB). Reading only once truncated any
/// JSON response above ~1 MiB and surfaced as `parse file worker response:
/// EOF while parsing a string at line 1 column 1048576`.
///
/// Read the captured stream in 1 MiB chunks instead, and fail closed past
/// `FILE_WORKER_OUTPUT_LIMIT` rather than handing a silently short buffer to
/// `serde_json` (the declared policy must match the real capability).
pub(crate) fn read_file_worker_stdout(
    job_engine: &crate::job_engine::JobEngine,
    job_id: &str,
) -> Result<String> {
    let mut output = String::new();
    let mut offset = 0usize;
    loop {
        let chunk = job_engine
            .read_output(job_id, "stdout", Some(offset), Some(FILE_WORKER_READ_CHUNK))
            .map_err(job_engine_error)?;
        if chunk.data.is_empty() || chunk.next_offset <= offset {
            break;
        }
        offset = chunk.next_offset;
        output.push_str(&chunk.data);
        if output.len() >= FILE_WORKER_OUTPUT_LIMIT {
            return Err(output_capture_limit_error());
        }
    }
    Ok(output)
}

/// Explicit, non-silent failure for a response above the capture budget
/// (the caller must never receive a short buffer that later parses as
/// `EOF while parsing a string`).
pub(crate) fn output_capture_limit_error() -> RuntimeError {
    RuntimeError::Command(format!(
        "file worker response exceeds the 32 MiB capture limit ({FILE_WORKER_OUTPUT_LIMIT} bytes)"
    ))
}

/// Capture budget for the file worker job: its stdout carries the whole JSON
/// response, so it needs the UI `<10 MB` "load fully" policy plus headroom for
/// JSON escaping and envelope. Ordinary jobs keep the 1 MiB default.
pub(crate) const FILE_WORKER_CAPTURE_CAP: u64 = 32 * 1024 * 1024;

pub(crate) const FILE_WORKER_OUTPUT_LIMIT: usize = FILE_WORKER_CAPTURE_CAP as usize;

/// `JobEngine::read_output` refuses a single read above 1 MiB (`READ_MAX_LIMIT`).
pub(crate) const FILE_WORKER_READ_CHUNK: usize = 1024 * 1024;

pub(crate) fn job_engine_error(error: crate::job_engine::JobEngineError) -> RuntimeError {
    match error.code() {
        "PROCESS_BACKEND_LAUNCH_PENDING" => RuntimeError::Unsupported {
            capability: "process-backend".to_string(),
            reason: error.reason(),
        },
        "JOB_NOT_FOUND" => RuntimeError::Unsupported {
            capability: "job-handle".to_string(),
            reason: error.reason(),
        },
        _ => RuntimeError::Unsupported {
            capability: "process-execution".to_string(),
            reason: format!("{}: {}", error.code(), error.reason()),
        },
    }
}

/// Per-execution handles kept by the running call.
pub(crate) struct InFlightState {
    pub(crate) tool_call_id: String,
    pub(crate) token: CancellationToken,
    pub(crate) outcome: tokio::sync::watch::Sender<Option<ExecutionEnd>>,
}

/// 中止确认的有界等待（容器回帧）与 EOF 兜底等待。
pub(crate) const ABORT_CONFIRM_WAIT: Duration = Duration::from_secs(5);

pub(crate) const ABORT_EOF_WAIT: Duration = Duration::from_secs(2);

/// 执行输出收集结果：stdout / stderr / 流错误。
pub(crate) type CollectResult = (Vec<u8>, Vec<u8>, Option<String>);

pub(crate) type CollectJoin = std::result::Result<CollectResult, tokio::task::JoinError>;
