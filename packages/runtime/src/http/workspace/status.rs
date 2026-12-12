use super::*;

pub(crate) async fn workspace_status_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    match app.registry.status(&ws_id).await {
        Some(status) => Ok(AxumJson(serde_json::to_value(status).map_err(|error| {
            runtime_problem(RuntimeError::WorkspaceMaterializationFailed {
                workspace_id: ws_id.clone(),
                detail: format!("serialize workspace status: {error}"),
            })
        })?)),
        None => Err(runtime_problem(RuntimeError::ExecutionSpecNotFound(ws_id))),
    }
}

pub(crate) async fn workspace_import_start_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<ImportRequest>,
) -> Result<(StatusCode, AxumJson<serde_json::Value>), (StatusCode, AxumJson<serde_json::Value>)> {
    if !xihe_runtime::hydrate::is_safe_workspace_id(&ws_id) {
        return Err(runtime_problem(RuntimeError::InvalidPath(
            "workspaceId contains invalid route characters".to_string(),
        )));
    }
    let host_root = storage::host_root_from_env()
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    let status = app
        .imports
        .start(ws_id, host_root, request)
        .await
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    Ok((
        StatusCode::ACCEPTED,
        AxumJson(serde_json::to_value(status).unwrap_or_default()),
    ))
}

pub(crate) async fn source_directory_handler(
    State(_app): State<Arc<AppState>>,
    AxumJson(request): AxumJson<SourceDirectoryRequest>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let requested_path = request.path;
    let path_for_listing = requested_path.clone();
    let entries = tokio::task::spawn_blocking(move || list_source_directory(&path_for_listing))
        .await
        .map_err(|error| runtime_problem(RuntimeError::InvalidPath(error.to_string())))?
        .map_err(|detail| runtime_problem(RuntimeError::InvalidPath(detail)))?;
    Ok(AxumJson(serde_json::json!({
        "path": requested_path,
        "entries": entries,
    })))
}

pub(crate) async fn workspace_import_status_handler(
    Path((_ws_id, import_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let status = app.imports.get(&import_id).await.ok_or_else(|| {
        runtime_problem(RuntimeError::InvalidPath("import not found".to_string()))
    })?;
    Ok(AxumJson(serde_json::to_value(status).unwrap_or_default()))
}

pub(crate) async fn workspace_import_cancel_handler(
    Path((_ws_id, import_id)): Path<(String, String)>,
    State(app): State<Arc<AppState>>,
) -> Result<AxumJson<serde_json::Value>, (StatusCode, AxumJson<serde_json::Value>)> {
    let status = app.imports.cancel(&import_id).await.ok_or_else(|| {
        runtime_problem(RuntimeError::InvalidPath("import not found".to_string()))
    })?;
    Ok(AxumJson(serde_json::to_value(status).unwrap_or_default()))
}
