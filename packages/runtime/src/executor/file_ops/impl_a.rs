use super::*;

impl WorkspaceExecutionRouter {
    pub async fn read_file(&self, workspace_id: &str, path: &str) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot(workspace_id, "read_file", payload)
            .await?;
        Ok(val
            .get("content")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    /// Declared-root-aware read. The boundary is explicit and this
    /// method never falls back to a first or implicit primary root.
    pub async fn read_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "read_file", payload)
            .await?;
        Ok(val
            .get("content")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    // Binary-safe read: the sandbox op detects binary content
    // and returns {content, total_lines, is_binary} (base64 when binary).
    pub async fn read_file_range(
        &self,
        workspace_id: &str,
        path: &str,
        offset: Option<usize>,
        limit: Option<usize>,
    ) -> Result<serde_json::Value> {
        let payload = serde_json::json!({"path": path, "offset": offset, "limit": limit});
        self.exec_oneshot(workspace_id, "read_file_range", payload)
            .await
    }

    pub async fn write_file(
        &self,
        workspace_id: &str,
        path: &str,
        content: &str,
    ) -> Result<String> {
        self.write_file_checked(workspace_id, path, content, None)
            .await
    }

    pub async fn write_file_checked(
        &self,
        workspace_id: &str,
        path: &str,
        content: &str,
        expected_sha256: Option<&str>,
    ) -> Result<String> {
        let payload = serde_json::json!({
            "path": path,
            "content": content,
            "expectedSha256": expected_sha256,
        });
        let val = self
            .exec_oneshot(workspace_id, "write_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("ok")
            .to_string())
    }

    /// Declared-root-aware text write. The path resolves
    /// against the selected root's own host path, never the primary root.
    pub async fn write_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
        content: &str,
    ) -> Result<String> {
        self.write_file_in_root_checked(workspace_id, boundary, path, content, None)
            .await
    }

    pub async fn write_file_in_root_checked(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
        content: &str,
        expected_sha256: Option<&str>,
    ) -> Result<String> {
        let payload = serde_json::json!({
            "path": path,
            "content": content,
            "expectedSha256": expected_sha256,
        });
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "write_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("ok")
            .to_string())
    }

    /// Declared-root-aware binary write. Binary writes do
    /// not pass through `exec_oneshot_in_root`, so the support matrix is
    /// applied here with the same codes.
    pub async fn write_file_binary_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
        data: &[u8],
    ) -> Result<String> {
        let root_id = boundary.root_id.as_str();
        file_worker::ensure_payload_size(data.len())?;
        let instance = self.ensure(workspace_id).await?;
        declared_root_operation_support(&instance.execution_mode, "write_binary").map_err(
            |reason| RuntimeError::Unsupported {
                capability: format!("file-operation:write_binary:root:{root_id}"),
                reason,
            },
        )?;
        if instance.execution_mode == "windows-mxc" {
            let result = self
                .execute_mxc_file_operation(
                    workspace_id,
                    &instance.workspace_path,
                    root_id,
                    "write_binary",
                    serde_json::json!({"path": path}),
                    Some(data),
                )
                .await?;
            return Ok(result
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("ok")
                .to_string());
        }
        fs::write_file_binary(path, data, &boundary.host_path.to_string_lossy()).await
    }

    pub async fn list_directory(&self, workspace_id: &str, path: &str) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot(workspace_id, "list_directory", payload)
            .await
    }

    /// Resolve the declared-root boundary for one MCP tool call.
    ///
    /// Composes the SAME two steps the HTTP file path composes: read the root
    /// declarations from the ExecutionSpec, then let [fs::select_root_boundary]
    /// do the selection. Parsing stays single-sourced there; this method only
    /// puts the two calls in one place for the MCP side.
    ///
    /// Why this is a second composition of the same pair instead of a shared
    /// helper: the HTTP twin (`ws_file_handler::resolve_request_root`) also owns
    /// the RootAccess policy and the 400/501 Problem+JSON mapping, so its
    /// composition cannot be reused verbatim.
    /// Do NOT deduplicate the two by hand — a THIRD composition is where a shared
    /// helper starts to pay for itself; two is not.
    ///
    /// The instance is taken from the registry when it is already materialized
    /// (the common case: the UI has been browsing this workspace), and materialized
    /// on demand otherwise. A registry miss is NOT an error here: the very first
    /// tool call of a session reaches this before [`Self::exec_oneshot`] has ever
    /// run, so requiring a pre-materialized instance would turn the first
    /// root-scoped read into a spurious "workspace not materialized".
    ///
    pub async fn resolve_root_boundary(
        &self,
        workspace_id: &str,
        root_id: &str,
    ) -> Result<fs::RootBoundary> {
        let root_id = root_id.trim();
        if root_id.is_empty() {
            return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
        }
        let roots = self.ensurer.declared_roots(workspace_id).await?.paths();
        fs::select_root_boundary(&roots, root_id)
    }

    /// Declared-root-aware directory listing.
    pub async fn list_directory_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot_in_root(workspace_id, boundary, "list_directory", payload)
            .await
    }

    pub async fn glob(&self, workspace_id: &str, pattern: &str, path: &str) -> Result<Value> {
        let payload = serde_json::json!({"pattern": pattern, "path": path});
        self.exec_oneshot(workspace_id, "glob", payload).await
    }

    /// Declared-root-aware glob (mirrors the `glob` / `glob_in_root` pairing).
    pub async fn glob_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        pattern: &str,
        path: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"pattern": pattern, "path": path});
        self.exec_oneshot_in_root(workspace_id, boundary, "glob", payload)
            .await
    }

    /// Declared-root-aware grep.
    pub async fn grep_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        pattern: &str,
        path: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"pattern": pattern, "path": path});
        self.exec_oneshot_in_root(workspace_id, boundary, "grep", payload)
            .await
    }

    /// Declared-root-aware ranged read.
    pub async fn read_file_range_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
        offset: Option<usize>,
        limit: Option<usize>,
    ) -> Result<Value> {
        let payload = serde_json::json!({"path": path, "offset": offset, "limit": limit});
        self.exec_oneshot_in_root(workspace_id, boundary, "read_file_range", payload)
            .await
    }

    pub async fn grep(&self, workspace_id: &str, pattern: &str, path: &str) -> Result<Value> {
        let payload = serde_json::json!({"pattern": pattern, "path": path});
        self.exec_oneshot(workspace_id, "grep", payload).await
    }

    pub async fn get_file_info(&self, workspace_id: &str, path: &str) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot(workspace_id, "get_file_info", payload)
            .await
    }

    /// Declared-root-aware stat.
    pub async fn get_file_info_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot_in_root(workspace_id, boundary, "get_file_info", payload)
            .await
    }

    pub async fn watch_directory(&self, workspace_id: &str, path: &str) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot(workspace_id, "watch_directory", payload)
            .await
    }

    pub async fn watch_directory_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<Value> {
        let payload = serde_json::json!({"path": path});
        self.exec_oneshot_in_root(workspace_id, boundary, "watch_directory", payload)
            .await
    }

    pub async fn edit_file(
        &self,
        workspace_id: &str,
        file_path: &str,
        old_string: &str,
        new_string: &str,
        replace_all: bool,
    ) -> Result<Value> {
        self.edit_file_checked(
            workspace_id,
            file_path,
            old_string,
            new_string,
            replace_all,
            None,
        )
        .await
    }

    pub async fn edit_file_checked(
        &self,
        workspace_id: &str,
        file_path: &str,
        old_string: &str,
        new_string: &str,
        replace_all: bool,
        expected_sha256: Option<&str>,
    ) -> Result<Value> {
        let payload = serde_json::json!({
            "file_path": file_path,
            "old_string": old_string,
            "new_string": new_string,
            "replace_all": replace_all,
            "expectedSha256": expected_sha256,
        });
        self.exec_oneshot(workspace_id, "edit_file", payload).await
    }

    pub async fn edit_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        file_path: &str,
        old_string: &str,
        new_string: &str,
        replace_all: bool,
    ) -> Result<Value> {
        self.edit_file_in_root_checked(
            workspace_id,
            boundary,
            file_path,
            old_string,
            new_string,
            replace_all,
            None,
        )
        .await
    }
}
