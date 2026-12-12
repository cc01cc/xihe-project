use super::*;

pub(crate) fn checkpoint_problem_response(
    status: StatusCode,
    code: &'static str,
    reason: Option<&str>,
    detail: &str,
) -> Response {
    checkpoint_problem_response_with(status, code, reason, detail, serde_json::Map::new())
}

pub(crate) fn root_id_required_response() -> Response {
    checkpoint_problem_response(
        StatusCode::BAD_REQUEST,
        "ROOT_ID_REQUIRED",
        None,
        "rootId is required",
    )
}

/// Single busy token for capture/restore/GC/cleanup contention. The operation
/// is a separate Problem field so callers can retry/back off uniformly.
pub(crate) fn checkpoint_busy_response(operation: &str) -> Response {
    let mut extra = serde_json::Map::new();
    extra.insert("operation".to_string(), serde_json::json!(operation));
    checkpoint_problem_response_with(
        StatusCode::CONFLICT,
        "CHECKPOINT_BUSY",
        Some("STORE_BUSY"),
        "a checkpoint operation currently owns the store/workspace",
        extra,
    )
}

/// Same frozen Problem+JSON shape with additional contract fields (e.g. the
/// unacknowledged type-change paths).
pub(crate) fn checkpoint_problem_response_with(
    status: StatusCode,
    code: &'static str,
    reason: Option<&str>,
    detail: &str,
    extra: serde_json::Map<String, serde_json::Value>,
) -> Response {
    let mut body = serde_json::json!({
        "type": format!("https://xihe.dev/problems/{}", code.to_ascii_lowercase()),
        "title": status.canonical_reason().unwrap_or("Run checkpoint request failed"),
        "status": status.as_u16(),
        "code": code,
        "detail": detail,
        "requestId": xihe_runtime::request_id::current(),
    });
    if let Some(reason) = reason {
        body["reason"] = serde_json::Value::String(reason.to_string());
    }
    if let Some(object) = body.as_object_mut() {
        for (key, value) in extra {
            object.insert(key, value);
        }
    }
    (
        status,
        [(axum::http::header::CONTENT_TYPE, "application/problem+json")],
        AxumJson(body),
    )
        .into_response()
}

/// `POST .../checkpoints/cleanup` — explicit cleanup (Runtime side): removes the
/// whole shadow repository of one workspace; a capture or restore in progress
/// answers 409 `CHECKPOINT_BUSY` (no queueing). CP-side projection invalidation
/// and the user confirmation flow live in the Control Plane.
pub(crate) fn checkpoint_cleanup_failure_response(failure: CleanupFailure) -> Response {
    match failure {
        CleanupFailure::Validation { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        CleanupFailure::Busy => checkpoint_busy_response("cleanup"),
        CleanupFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

/// Restore + slice-blob host API.
///
/// `revert/preview` is read-only; `revert` executes per path after an explicit
/// acknowledgement of every type change and fails fast while another restore
/// runs; `blob` serves one plain-text file from the slice tree; `git-status` is
/// the read-only user-repository status for the dual-diff separation.
pub(crate) fn restore_failure_response(failure: RestoreFailure) -> Response {
    match failure {
        RestoreFailure::NotFound { detail } => checkpoint_problem_response(
            StatusCode::NOT_FOUND,
            "CHECKPOINT_NOT_FOUND",
            None,
            &detail,
        ),
        RestoreFailure::TypeChangesUnacknowledged { paths } => {
            let mut extra = serde_json::Map::new();
            extra.insert("paths".to_string(), serde_json::json!(paths));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "CHECKPOINT_TYPE_CHANGES_UNACKNOWLEDGED",
                None,
                "type-change paths must be acknowledged from the preview before restoring",
                extra,
            )
        }
        RestoreFailure::RestoreLocked => checkpoint_problem_response(
            StatusCode::CONFLICT,
            "CHECKPOINT_RESTORE_LOCKED",
            None,
            "another checkpoint restore is already running for this workspace",
        ),
        // Undeclared nested-repo gates. The repo roots travel in `nestedRepos`
        // so a client can list them without parsing prose.
        RestoreFailure::NestedRepoDirty { repos } => {
            let mut extra = serde_json::Map::new();
            extra.insert("nestedRepos".to_string(), serde_json::json!(repos));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "NESTED_REPO_DIRTY",
                None,
                "undeclared nested repositories have uncommitted changes; commit/stash them or repeat with force=true",
                extra,
            )
        }
        RestoreFailure::NestedReposUnacknowledged { repos } => {
            let mut extra = serde_json::Map::new();
            extra.insert("nestedRepos".to_string(), serde_json::json!(repos));
            checkpoint_problem_response_with(
                StatusCode::CONFLICT,
                "NESTED_REPO_UNCONFIRMED",
                None,
                "head-drifted nested repositories must be acknowledged in acknowledgeNestedRepos",
                extra,
            )
        }
        RestoreFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) fn blob_failure_response(failure: BlobFailure) -> Response {
    match failure {
        BlobFailure::NotFound { detail } => checkpoint_problem_response(
            StatusCode::NOT_FOUND,
            "CHECKPOINT_NOT_FOUND",
            None,
            &detail,
        ),
        BlobFailure::Invalid { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        BlobFailure::TooLarge { path, size, max } => {
            let mut extra = serde_json::Map::new();
            extra.insert("path".to_string(), serde_json::json!(path));
            extra.insert("size".to_string(), serde_json::json!(size));
            extra.insert("max".to_string(), serde_json::json!(max));
            checkpoint_problem_response_with(
                StatusCode::PAYLOAD_TOO_LARGE,
                "CHECKPOINT_BLOB_TOO_LARGE",
                None,
                &format!("blob {path} exceeds the {max}-byte preview cap"),
                extra,
            )
        }
        BlobFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) fn git_status_failure_response(failure: GitStatusFailure) -> Response {
    match failure {
        GitStatusFailure::Validation { detail } => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        GitStatusFailure::Unavailable { reason, detail } => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) fn nested_repos_failure_response(
    failure: xihe_runtime::checkpoint::CheckpointError,
) -> Response {
    match failure {
        xihe_runtime::checkpoint::CheckpointError::WorkspaceMissing(path) => {
            checkpoint_problem_response(
                StatusCode::NOT_FOUND,
                "WORKSPACE_NOT_FOUND",
                None,
                &format!("workspace directory is unavailable: {}", path),
            )
        }
        xihe_runtime::checkpoint::CheckpointError::InvalidIdentifier { detail, .. } => {
            checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            )
        }
        other => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            None,
            &other.to_string(),
        ),
    }
}
