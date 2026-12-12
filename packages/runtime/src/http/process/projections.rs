use super::*;

/// The engine's `TimedOut` status is projected as the wire word `timeout` for CP.
pub(crate) fn job_wire_status(status: JobStatus) -> &'static str {
    match status {
        JobStatus::TimedOut => "timeout",
        other => other.as_str(),
    }
}

/// Keep the keys CP already reads (`jobId`, `status`, `exitCode`,
/// `createdAt`) and add the engine keys additively. Transport details (pid,
/// policy path, tier) are never projected.
pub(crate) fn job_snapshot_projection(job_id: &str, snapshot: &JobSnapshot) -> serde_json::Value {
    serde_json::json!({
        "jobId": job_id,
        "status": job_wire_status(snapshot.status),
        "exitCode": snapshot.exit_code,
        "createdAt": snapshot.started_at,
        "startedAt": snapshot.started_at,
        "finishedAt": snapshot.finished_at,
        "stdoutBytes": snapshot.stdout_bytes,
        "stderrBytes": snapshot.stderr_bytes,
        "truncated": snapshot.truncated,
        "cleanupStatus": snapshot.cleanup_status,
    })
}

pub(crate) fn job_output_projection(
    chunk: &xihe_runtime::job_engine::OutputChunk,
) -> serde_json::Value {
    serde_json::json!({
        "available": true,
        "stream": chunk.stream,
        "offset": chunk.offset,
        "nextOffset": chunk.next_offset,
        "sizeBytes": chunk.size_bytes,
        "truncated": chunk.truncated,
        "data": chunk.data,
    })
}

pub(crate) fn job_engine_problem(
    error: JobEngineError,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = match error {
        JobEngineError::LaunchPending(_) => StatusCode::NOT_IMPLEMENTED,
        JobEngineError::NotFound => StatusCode::NOT_FOUND,
        JobEngineError::Unavailable(_)
        | JobEngineError::InvalidPath(_)
        | JobEngineError::OutputMissing(_)
        | JobEngineError::Unsupported(_) => StatusCode::BAD_GATEWAY,
        // A policy refusal is a deliberate "not allowed with this artifact", not
        // a broken backend, so it must not read as 502 RUNTIME_UNAVAILABLE.
        JobEngineError::PolicyDenied(_) => StatusCode::CONFLICT,
    };
    (
        status,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/job-engine",
            "title": status.canonical_reason().unwrap_or("Job Engine Error"),
            "status": status.as_u16(),
            "code": error.code(),
            "detail": error.reason(),
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}

/// 取消结果折叠：容器侧返回 `{"status":"cancelled"|"failed"}`；
/// 缺失/未知状态一律按 `failed`（终止未确认）上报。
pub(crate) fn job_cancel_response(job_id: &str, value: &serde_json::Value) -> serde_json::Value {
    let status = match value.get("status").and_then(|value| value.as_str()) {
        Some("cancelled") => "cancelled",
        _ => "failed",
    };
    serde_json::json!({"jobId": job_id, "status": status})
}

/// Normalize the `start_background_process` result into the opaque job id
/// string. The executor returns a bare `String`, but the contract allows an
/// object payload, so accept a string `Value`, an object with `jobId`, or an
/// object with snake_case `job_id`; anything else falls back to the raw `Value`
/// rendering.
pub(crate) fn normalize_job_id(value: &serde_json::Value) -> String {
    if let Some(id) = value.as_str() {
        return id.to_string();
    }
    if let Some(id) = value
        .get("jobId")
        .or_else(|| value.get("job_id"))
        .and_then(|inner| inner.as_str())
    {
        return id.to_string();
    }
    value.to_string()
}

/// `PROCESS_BACKEND_LAUNCH_PENDING` is not a client error: the direct-attach
/// backend adapter is not available yet. Map it to 501 with the same
/// Problem-Details shape as `runtime_problem`, carrying the reason as the
/// `detail` message.
pub(crate) fn job_backend_launch_pending_problem(
    reason: &str,
) -> (StatusCode, AxumJson<serde_json::Value>) {
    let status = StatusCode::NOT_IMPLEMENTED;
    (
        status,
        AxumJson(serde_json::json!({
            "type": "https://xihe.dev/problems/job-backend-launch-pending",
            "title": status.canonical_reason().unwrap_or("Not Implemented"),
            "status": status.as_u16(),
            "code": "JOB_BACKEND_LAUNCH_PENDING",
            "detail": reason,
            "requestId": xihe_runtime::request_id::current(),
        })),
    )
}
