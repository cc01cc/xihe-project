use super::*;

// ---- Handlers ----

pub async fn handle_read_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<ReadFileRestRequest>,
) -> Result<Json<ReadFileResult>, (StatusCode, Json<Value>)> {
    // Reads go through the Sandbox executor router like MCP tools, so no
    // read path bypasses the executor. The response shape is REST-stable.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // rootId is required and selects the declared root boundary;
    // the per-root two-stage check runs here, authoritatively, before dispatch.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    // Absence is a domain fact, not an error — FileNotFound
    // (ENOENT classified in fs::resolve_canonical) answers 200 {found:false}.
    // Real traversal still fails via map_error below (403), and workspace
    // absence was already intercepted by ensure_workspace (404).
    let mut content = match app
        .router
        .read_file_in_root(&ws_id, &boundary, &req.path)
        .await
    {
        Ok(content) => content,
        Err(error @ RuntimeError::Unsupported { .. }) => {
            return Err(per_root_read_unsupported(&ws_id, &boundary, &error));
        }
        Err(RuntimeError::FileNotFound(_)) => {
            return Ok(Json(ReadFileResult {
                found: false,
                content: String::new(),
                truncated: false,
            }));
        }
        Err(e) => return Err(map_error(e)),
    };
    let truncated = if let Some(max) = req.max_bytes {
        if content.len() > max {
            content.truncate(max);
            true
        } else {
            false
        }
    } else {
        false
    };
    Ok(Json(ReadFileResult {
        found: true,
        content,
        truncated,
    }))
}

pub async fn handle_write_binary(
    State(app): State<Arc<AppState>>,
    Path((ws_id, raw_path)): Path<(String, String)>,
    Query(query): Query<WriteBinaryQuery>,
    body: Body,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    let path = percent_encoding::percent_decode_str(&raw_path)
        .decode_utf8()
        .map_err(|_| {
            (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "type": "https://xihe.dev/problems/invalid-request",
                    "title": "Bad Request",
                    "status": 400,
                    "code": "INVALID_REQUEST",
                    "detail": "Invalid file path",
                    "requestId": xihe_runtime::request_id::current(),
                })),
            )
        })?;
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, query.root_id.as_deref()).await?;
    preflight_write_path(&path, &boundary)?;
    let body = to_bytes(
        body,
        xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
    )
    .await
    .map_err(|_| {
        map_error(RuntimeError::PayloadTooLarge {
            actual: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES + 1,
            limit: xihe_runtime::executor::FILE_OPERATION_MAX_PAYLOAD_BYTES,
        })
    })?;
    let msg = app
        .router
        .write_file_binary_in_root(&ws_id, &boundary, &path, &body)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_list_directory(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::DirectoryListing>, (StatusCode, Json<Value>)> {
    // router.list_directory (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .list_directory_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let entries: Vec<fs::FileInfo> =
        serde_json::from_value(val.get("entries").cloned().unwrap_or(val))
            .map_err(serde_map_error)?;
    Ok(Json(fs::DirectoryListing { entries }))
}

pub async fn handle_delete_file(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // Mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let msg = app
        .router
        .delete_file_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_mkdir(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    // Mutations share the Sandbox executor with MCP tools.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative write preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_write_path(&req.path, &boundary)?;
    let msg = app
        .router
        .mkdir_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_write_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    Ok(Json(serde_json::json!({ "message": msg })))
}

pub async fn handle_stat(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<RootFileRequest>,
) -> Result<Json<fs::FileInfo>, (StatusCode, Json<Value>)> {
    // router.get_file_info (executor oneshot), same shape.
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    preflight_read_path(&req.path, &boundary)?;
    let val = app
        .router
        .get_file_info_in_root(&ws_id, &boundary, &req.path)
        .await
        .map_err(|error| match error {
            error @ RuntimeError::Unsupported { .. } => {
                per_root_read_unsupported(&ws_id, &boundary, &error)
            }
            other => map_error(other),
        })?;
    let info: fs::FileInfo = serde_json::from_value(val).map_err(serde_map_error)?;
    Ok(Json(info))
}

/// One-shot filename search over a workspace subtree.
///
/// Runs the traversal on the Runtime host (same as `glob` / `grep`, which have
/// no file-service socket branch either), so the search sees the host-resolved
/// root boundary rather than a container view. The traversal itself lives in
/// `fs::search_files` and reuses the `ignore` walker, so `.gitignore` semantics
/// are identical to the Agent `glob` tool.
pub async fn handle_search_files(
    State(app): State<Arc<AppState>>,
    Path(ws_id): Path<String>,
    Json(req): Json<SearchFilesRequest>,
) -> Result<Json<fs::FileSearchResult>, (StatusCode, Json<Value>)> {
    app.ensure_workspace(&ws_id).await.map_err(map_error)?;
    ensure_workspace_consistent(&app, &ws_id).await?;
    // Declared-root boundary + authoritative read preflight.
    let boundary = resolve_request_root(&app, &ws_id, req.root_id.as_deref()).await?;
    let path = req.path.as_deref().unwrap_or(".");
    preflight_read_path(path, &boundary)?;
    // A filename search walks a whole subtree. Blocking the async runtime for
    // a multi-hundred-ms traversal would stall unrelated requests, so it runs
    // on a blocking thread.
    let host_path = boundary.host_path.to_string_lossy().to_string();
    let query = req.query;
    let limit = req.limit;
    let path_owned = path.to_string();
    let result = tokio::task::spawn_blocking(move || {
        fs::search_files(&query, &path_owned, &host_path, limit)
    })
    .await
    .map_err(|error| RuntimeError::Command(format!("search task: {error}")))
    .map_err(map_error)?
    .map_err(map_error)?;
    Ok(Json(result))
}
