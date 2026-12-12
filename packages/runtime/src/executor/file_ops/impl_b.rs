use super::*;

impl WorkspaceExecutionRouter {
    #[allow(clippy::too_many_arguments)]
    pub async fn edit_file_in_root_checked(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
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
        self.exec_oneshot_in_root(workspace_id, boundary, "edit_file", payload)
            .await
    }

    pub async fn apply_patch(&self, workspace_id: &str, patches: Value) -> Result<Value> {
        let payload = serde_json::json!({"patches": patches});
        self.exec_oneshot(workspace_id, "apply_patch", payload)
            .await
    }

    pub async fn apply_patch_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        patches: Value,
    ) -> Result<Value> {
        let payload = serde_json::json!({"patches": patches});
        self.exec_oneshot_in_root(workspace_id, boundary, "apply_patch", payload)
            .await
    }

    pub async fn delete_file(&self, workspace_id: &str, path: &str) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot(workspace_id, "delete_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("deleted")
            .to_string())
    }

    /// Declared-root-aware delete. Resolves against the
    /// selected root, not the primary root.
    pub async fn delete_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "delete_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("deleted")
            .to_string())
    }

    pub async fn delete_directory(
        &self,
        workspace_id: &str,
        path: &str,
        recursive: bool,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path, "recursive": recursive});
        let val = self
            .exec_oneshot(workspace_id, "delete_directory", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("deleted")
            .to_string())
    }

    pub async fn delete_directory_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
        recursive: bool,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path, "recursive": recursive});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "delete_directory", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("deleted")
            .to_string())
    }

    pub async fn move_file(&self, workspace_id: &str, from: &str, to: &str) -> Result<String> {
        let payload = serde_json::json!({"from": from, "to": to});
        let val = self
            .exec_oneshot(workspace_id, "move_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("moved")
            .to_string())
    }

    pub async fn move_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        from: &str,
        to: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"from": from, "to": to});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "move_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("moved")
            .to_string())
    }

    pub async fn copy_file(&self, workspace_id: &str, from: &str, to: &str) -> Result<String> {
        let payload = serde_json::json!({"from": from, "to": to});
        let val = self
            .exec_oneshot(workspace_id, "copy_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("copied")
            .to_string())
    }

    pub async fn copy_file_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        from: &str,
        to: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"from": from, "to": to});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "copy_file", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("copied")
            .to_string())
    }

    pub async fn mkdir(&self, workspace_id: &str, path: &str) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self.exec_oneshot(workspace_id, "mkdir", payload).await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("created")
            .to_string())
    }

    /// Declared-root-aware mkdir.
    pub async fn mkdir_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "mkdir", payload)
            .await?;
        Ok(val
            .get("message")
            .and_then(|v| v.as_str())
            .unwrap_or("created")
            .to_string())
    }

    pub async fn extract_pdf_text(&self, workspace_id: &str, path: &str) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot(workspace_id, "extract_pdf_text", payload)
            .await?;
        Ok(val
            .get("content")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    pub async fn extract_pdf_text_in_root(
        &self,
        workspace_id: &str,
        boundary: &fs::RootBoundary,
        path: &str,
    ) -> Result<String> {
        let payload = serde_json::json!({"path": path});
        let val = self
            .exec_oneshot_in_root(workspace_id, boundary, "extract_pdf_text", payload)
            .await?;
        Ok(val
            .get("content")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    /// Router-level file capability projection. A missing MXC probe is
    /// intentionally unavailable; callers must not infer support from the
    /// backend name or fall back to unrestricted host execution.
    pub fn file_operations_capability(
        execution_mode: &str,
        probe: Option<&crate::process_guard::BackendCapabilitySnapshot>,
    ) -> Value {
        let backend_available = match execution_mode {
            "windows-host" => cfg!(windows),
            "windows-mxc" => probe.is_some_and(|value| value.available),
            "docker" => false,
            _ => false,
        };
        let backend_reason = if backend_available {
            Value::Null
        } else {
            Value::String(match execution_mode {
                "docker" => "DEFERRED_DOCKER_FILE_WORKER".to_string(),
                "windows-mxc" if probe.is_none() => "PROBE_REQUIRED".to_string(),
                _ => probe
                    .and_then(|value| value.reason.clone())
                    .unwrap_or_else(|| "UNSUPPORTED".to_string()),
            })
        };
        let operation_names = [
            "read_file",
            "read_file_range",
            "list_directory",
            "get_file_info",
            "glob",
            "grep",
            "watch_directory",
            "extract_pdf_text",
            "write_file",
            "write_binary",
            "edit_file",
            "delete_file",
            "delete_directory",
            "mkdir",
            "move_file",
            "copy_file",
        ];
        let operations = operation_names
            .into_iter()
            .map(|name| {
                let v1_unsupported = matches!(name, "watch_directory" | "extract_pdf_text");
                (
                    name.to_string(),
                    serde_json::json!({
                        "available": backend_available && !v1_unsupported,
                        "reason": if v1_unsupported {
                            serde_json::json!("UNSUPPORTED")
                        } else {
                            backend_reason.clone()
                        },
                        "cap": if FILE_MUTATIONS.contains(&name) {
                            serde_json::json!(FILE_OPERATION_MAX_PAYLOAD_BYTES)
                        } else {
                            Value::Null
                        },
                    }),
                )
            })
            .chain(std::iter::once((
                "apply_patch".to_string(),
                serde_json::json!({
                    "available": backend_available,
                    "reason": if backend_available { Value::Null } else { backend_reason.clone() },
                    "cap": FILE_OPERATION_MAX_PAYLOAD_BYTES,
                }),
            )))
            .collect::<serde_json::Map<_, _>>();
        serde_json::json!({
            "fileOperations": {
                "contractVersion": "v1",
                "executionMode": execution_mode,
                "maxMutationBytes": FILE_OPERATION_MAX_PAYLOAD_BYTES,
                "workerLifecycle": "per-operation",
                "operations": operations,
            }
        })
    }
}
