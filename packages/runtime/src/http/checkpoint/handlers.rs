use super::*;

/// `POST .../checkpoints/capture` — the single capture point (Run terminal,
/// abnormal re-capture and the C0 baseline). `noChange` responses carry no ref.
///
/// `rootId` is required and names the declared root to capture. Missing/blank
/// values fail closed; there is no `workspaceId` fallback.
pub(crate) async fn capture_checkpoint_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<CaptureCheckpointRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    match app
        .checkpoints
        .capture_for_root(
            &ws_id,
            root_id,
            &request.run_id,
            &request.actor,
            &request.call_id,
            request.abnormal,
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(CaptureFailure::Validation { detail }) => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        Err(CaptureFailure::Unavailable { reason, detail }) => checkpoint_problem_response(
            StatusCode::SERVICE_UNAVAILABLE,
            "CHECKPOINT_UNAVAILABLE",
            Some(reason.as_ref()),
            &detail,
        ),
    }
}

pub(crate) async fn checkpoint_gc_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.gc(&ws_id).await {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(GcFailure::Validation { detail }) => checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            &detail,
        ),
        Err(GcFailure::Disabled { detail }) => checkpoint_problem_response(
            StatusCode::CONFLICT,
            "CHECKPOINT_GC_DISABLED",
            Some("STORE_GC_DISABLED"),
            &detail,
        ),
        Err(GcFailure::Unavailable { reason, detail }) => {
            // STORE_BUSY keeps the frozen 409 contract; every other GC failure
            // stays 503.
            let status = if reason.as_ref() == "STORE_BUSY" {
                StatusCode::CONFLICT
            } else {
                StatusCode::SERVICE_UNAVAILABLE
            };
            checkpoint_problem_response(
                status,
                "CHECKPOINT_UNAVAILABLE",
                Some(reason.as_ref()),
                &detail,
            )
        }
    }
}

pub(crate) async fn checkpoint_cleanup_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    body: Bytes,
) -> Response {
    let request = if body.is_empty() {
        CleanupRequest::default()
    } else {
        match serde_json::from_slice::<CleanupRequest>(&body) {
            Ok(request) => request,
            Err(error) => {
                return checkpoint_problem_response(
                    StatusCode::BAD_REQUEST,
                    "CHECKPOINT_INVALID_REQUEST",
                    None,
                    &format!("invalid cleanup request body: {error}"),
                );
            }
        }
    };
    match app.checkpoints.cleanup(&ws_id, &request.root_ids).await {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => checkpoint_cleanup_failure_response(failure),
    }
}

pub(crate) async fn restore_preview_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<RestorePreviewRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    if request.path_prefix.is_some() && !request.paths.is_empty() {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "pathPrefix and paths are mutually exclusive",
        );
    }
    if !request.paths.is_empty() {
        return match app
            .checkpoints
            .restore_preview_for_root_paths(&ws_id, root_id, &request.slice_ref, &request.paths)
            .await
        {
            Ok(outcome) => AxumJson(outcome).into_response(),
            Err(failure) => restore_failure_response(failure),
        };
    }
    match app
        .checkpoints
        .restore_preview_for_root_path(
            &ws_id,
            root_id,
            &request.slice_ref,
            request.path_prefix.as_deref(),
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => restore_failure_response(failure),
    }
}

pub(crate) async fn restore_execute_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<RestoreExecuteRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = request
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    if request.path_prefix.is_some() && !request.paths.is_empty() {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "pathPrefix and paths are mutually exclusive",
        );
    }
    if !request.paths.is_empty() {
        return match app
            .checkpoints
            .restore_execute_for_root_paths(
                &ws_id,
                root_id,
                &request.slice_ref,
                &request.acknowledge_type_changes,
                request.force,
                &request.acknowledge_nested_repos,
                &request.paths,
            )
            .await
        {
            Ok(outcome) => AxumJson(outcome).into_response(),
            Err(failure) => restore_failure_response(failure),
        };
    }
    match app
        .checkpoints
        .restore_execute_for_root_path(
            &ws_id,
            root_id,
            &request.slice_ref,
            &request.acknowledge_type_changes,
            request.force,
            &request.acknowledge_nested_repos,
            request.path_prefix.as_deref(),
        )
        .await
    {
        Ok(outcome) => AxumJson(outcome).into_response(),
        Err(failure) => restore_failure_response(failure),
    }
}

pub(crate) async fn checkpoint_blob_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    query: Result<Query<CheckpointBlobQuery>, QueryRejection>,
) -> Response {
    let Ok(Query(query)) = query else {
        return checkpoint_problem_response(
            StatusCode::BAD_REQUEST,
            "CHECKPOINT_INVALID_REQUEST",
            None,
            "blob query requires sliceRef and path",
        );
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    let Some(root_id) = query
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
    else {
        return root_id_required_response();
    };
    match app
        .checkpoints
        .slice_blob_for_root(&ws_id, root_id, &query.slice_ref, &query.path)
        .await
    {
        Ok(blob) => {
            // Only regular text previews are served: binaries are rejected here so
            // the response is always a valid plain-text document.
            match std::str::from_utf8(&blob.content) {
                Ok(text) if !text.as_bytes().contains(&0) => (
                    StatusCode::OK,
                    [(
                        axum::http::header::CONTENT_TYPE,
                        "text/plain; charset=utf-8",
                    )],
                    text.to_string(),
                )
                    .into_response(),
                _ => checkpoint_problem_response(
                    StatusCode::BAD_REQUEST,
                    "CHECKPOINT_INVALID_REQUEST",
                    None,
                    &format!("blob {} is not valid plain text", blob.path),
                ),
            }
        }
        Err(failure) => blob_failure_response(failure),
    }
}

pub(crate) async fn workspace_git_diff_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    raw: RawQuery,
) -> Response {
    let paths = match parse_git_read_paths(&raw) {
        Ok(paths) => paths,
        Err(detail) => {
            return checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            );
        }
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_diff(&ws_id, &paths).await {
        Ok(diff) => AxumJson(diff).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// Parse the `git_log` query: repeated `?path=`, single `?limit=` (1..=200,
/// default 20) and single optional `?range=A..B`. Unknown keys, repeated
/// non-path keys and non-integer limits are client errors; range/limit bounds
/// are validated in the checkpoint engine before any git process runs.
pub(crate) fn parse_git_log_query(
    raw: &RawQuery,
) -> Result<(Vec<String>, usize, Option<String>), String> {
    let mut paths = Vec::new();
    let mut limit: Option<usize> = None;
    let mut range: Option<String> = None;
    if let Some(query) = raw.0.as_deref() {
        for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
            match key.as_ref() {
                "path" => paths.push(value.into_owned()),
                "limit" => {
                    if limit.is_some() {
                        return Err("limit must not be repeated".to_string());
                    }
                    let parsed = value.parse::<usize>().map_err(|_| {
                        format!("limit must be an integer, got {:?}", value.as_ref())
                    })?;
                    limit = Some(parsed);
                }
                "range" => {
                    if range.is_some() {
                        return Err("range must not be repeated".to_string());
                    }
                    range = Some(value.into_owned());
                }
                other => return Err(format!("unsupported query parameter {other:?}")),
            }
        }
    }
    Ok((paths, limit.unwrap_or(GIT_LOG_DEFAULT_LIMIT), range))
}

pub(crate) async fn workspace_git_log_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    raw: RawQuery,
) -> Response {
    let (paths, limit, range) = match parse_git_log_query(&raw) {
        Ok(query) => query,
        Err(detail) => {
            return checkpoint_problem_response(
                StatusCode::BAD_REQUEST,
                "CHECKPOINT_INVALID_REQUEST",
                None,
                &detail,
            );
        }
    };
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app
        .checkpoints
        .git_log(&ws_id, limit, &paths, range.as_deref())
        .await
    {
        Ok(log) => AxumJson(log).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// Cold probe: one throwaway staging pass + bare readdir, five-kind
/// classification. The TTL cache lives CP-side.
pub(crate) async fn nested_repos_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.detect_nested_repos(&ws_id).await {
        Ok(items) => AxumJson(NestedReposBody { items }).into_response(),
        Err(failure) => nested_repos_failure_response(failure),
    }
}

/// Classify-only: warm the CP cache from a capture's `nestedRepos` without
/// staging.
pub(crate) async fn classify_nested_repos_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<ClassifyNestedReposRequest>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app
        .checkpoints
        .classify_nested_repos(&ws_id, &request.paths)
    {
        Ok(items) => AxumJson(NestedReposBody { items }).into_response(),
        Err(failure) => nested_repos_failure_response(failure),
    }
}

/// Branch + short HEAD (no dirty); the response also carries execution env
/// facts (cwd/platform/shell/observedAt).
pub(crate) async fn workspace_git_facts_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_facts(&ws_id).await {
        Ok(git) => {
            let (cwd, platform, shell) =
                facts_env_half(app.router.execution_mode(&ws_id).as_deref());
            AxumJson(WorkspaceFactsResult {
                git,
                cwd,
                platform,
                shell,
                observed_at: chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
            })
            .into_response()
        }
        Err(failure) => git_status_failure_response(failure),
    }
}
