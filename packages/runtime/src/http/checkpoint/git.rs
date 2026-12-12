use super::*;

pub(crate) async fn workspace_git_status_handler(
    Path(ws_id): Path<String>,
    State(app): State<Arc<AppState>>,
) -> Response {
    app.refresh_checkpoint_work_tree(&ws_id).await;
    match app.checkpoints.git_status(&ws_id).await {
        Ok(status) => AxumJson(status).into_response(),
        Err(failure) => git_status_failure_response(failure),
    }
}

/// Parse repeated `?path=` values for the read-only git tools.
///
/// Repeated keys are the agreed wire shape (no comma-joined list); unknown query
/// keys are rejected so a typo cannot be silently ignored. Validation of each
/// pathspec happens in the checkpoint engine before git runs.
pub(crate) fn parse_git_read_paths(raw: &RawQuery) -> Result<Vec<String>, String> {
    let Some(query) = raw.0.as_deref() else {
        return Ok(Vec::new());
    };
    let mut paths = Vec::new();
    for (key, value) in url::form_urlencoded::parse(query.as_bytes()) {
        match key.as_ref() {
            "path" => paths.push(value.into_owned()),
            other => return Err(format!("unsupported query parameter {other:?}")),
        }
    }
    Ok(paths)
}

/// Value-source table: mode → (cwd, platform, shell).
pub(crate) fn facts_env_half(
    mode: Option<&str>,
) -> (Option<String>, Option<String>, Option<String>) {
    match mode {
        Some("docker") => (
            Some("/workspace".to_string()),
            Some("linux".to_string()),
            Some("xihe-shell".to_string()),
        ),
        Some("windows-host") | Some("windows-mxc") => (
            // Host-absolute cwd is model-invisible → unknown; platform is the
            // real execution face (no path involved); host direct launch has no
            // shell layer → unknown.
            None,
            Some(std::env::consts::OS.to_string()),
            None,
        ),
        _ => (None, None, None),
    }
}
