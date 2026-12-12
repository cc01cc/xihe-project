use super::*;

#[tool_router(router = tools_a, vis = "pub(crate)")]
impl XiheRuntime {
    /// 仅由单元测试使用；bin 目标里没有调用方，故显式豁免 dead_code。
    #[allow(dead_code)]
    pub fn new(
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        router: Arc<WorkspaceExecutionRouter>,
    ) -> Self {
        Self::with_browser(
            ws_id,
            workspace_path,
            profile,
            router,
            Arc::new(browser_tools::BrowserTools::new(workspace_path)),
            Arc::new(xihe_runtime::terminal::TerminalManager::new()),
        )
    }

    /// The browser handle is supplied by the caller so a page survives across the
    /// per-tool-call MCP sessions (see `browser_tools::BrowserSessionRegistry`).
    pub fn with_browser(
        ws_id: &str,
        workspace_path: &str,
        profile: SecurityProfile,
        router: Arc<WorkspaceExecutionRouter>,
        browser: Arc<browser_tools::BrowserTools>,
        terminals: Arc<xihe_runtime::terminal::TerminalManager>,
    ) -> Self {
        Self {
            workspace: workspace_path.to_string(),
            ws_id: ws_id.to_string(),
            profile,
            router,
            browser,
            terminals,
        }
    }

    /// Resolve the root boundary for a file tool call.
    ///
    /// Every file tool goes through here so root policy lives in one place. An
    /// explicit `rootId` wins; otherwise the trusted Run working-root header is
    /// used. A call with neither fails closed with `ROOT_ID_REQUIRED`.
    pub(crate) fn tool_root_id(&self, explicit: Option<&str>) -> Result<String, String> {
        if let Some(root_id) = explicit {
            let root_id = root_id.trim();
            if root_id.is_empty() {
                return Err("ROOT_ID_REQUIRED: rootId must not be blank".to_string());
            }
            if root_id.contains('/') || root_id.contains('\\') || root_id.contains("..") {
                return Err("ROOT_ID_INVALID: rootId must be an opaque identifier".to_string());
            }
            return Ok(root_id.to_string());
        }
        xihe_runtime::run_scope::current_working_root_id().ok_or_else(|| {
            "ROOT_ID_REQUIRED: this tool has no explicit rootId and the Run has no frozen working root"
                .to_string()
        })
    }

    pub(crate) async fn root_boundary_for(
        &self,
        root_id: &str,
    ) -> Result<fs::RootBoundary, String> {
        self.router
            .resolve_root_boundary(&self.ws_id, root_id)
            .await
            .map_err(|error| error.to_string())
    }

    #[tool(description = "Read file content from the workspace")]
    pub(crate) async fn read_file(
        &self,
        Parameters(ReadFileRequest { path, root_id }): Parameters<ReadFileRequest>,
    ) -> Result<String, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        self.router
            .read_file_in_root(&self.ws_id, &boundary, &path)
            .await
            .map_err(|e| e.to_string())
    }

    #[tool(
        description = "Read file with line range support, binary detection, and line numbers (binary files return base64 with is_binary=true, capped at 16 MiB)"
    )]
    pub(crate) async fn read_file_range(
        &self,
        Parameters(ReadFileRangeRequest {
            path,
            offset,
            limit,
            root_id,
        }): Parameters<ReadFileRangeRequest>,
    ) -> Result<Json<ReadFileRangeResult>, String> {
        // Use the sandbox's binary-safe fs::read_file_range: a text-only reader
        // cannot report is_binary and fails on binary content.
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let val = self
            .router
            .read_file_range_in_root(&self.ws_id, &boundary, &path, offset, limit)
            .await
            .map_err(|e| e.to_string())?;
        let result: ReadFileRangeResult = serde_json::from_value(val).map_err(|e| e.to_string())?;
        Ok(Json(result))
    }

    #[tool(description = "Write file (creates parent directories as needed)")]
    pub(crate) async fn write_file(
        &self,
        Parameters(WriteFileRequest {
            path,
            content,
            expected_sha256,
            root_id,
        }): Parameters<WriteFileRequest>,
    ) -> Result<String, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        self.router
            .write_file_in_root_checked(
                &self.ws_id,
                &boundary,
                &path,
                &content,
                expected_sha256.as_deref(),
            )
            .await
            .map_err(file_tool_error)
    }

    #[tool(description = "List directory contents with file metadata")]
    pub(crate) async fn list_directory(
        &self,
        Parameters(ListDirectoryRequest { path, root_id }): Parameters<ListDirectoryRequest>,
    ) -> Result<Json<fs::DirectoryListing>, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let val = self
            .router
            .list_directory_in_root(&self.ws_id, &boundary, &path)
            .await
            .map_err(|e| e.to_string())?;
        let entries: Vec<fs::FileInfo> =
            serde_json::from_value(val.get("entries").cloned().unwrap_or(val))
                .map_err(|e| format!("deserialize list: {e}"))?;
        Ok(Json(fs::DirectoryListing { entries }))
    }

    #[tool(description = "Match files using glob pattern")]
    pub(crate) async fn glob(
        &self,
        Parameters(GlobRequest {
            pattern,
            path,
            root_id,
        }): Parameters<GlobRequest>,
    ) -> Result<Json<fs::GlobResults>, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let val = self
            .router
            .glob_in_root(&self.ws_id, &boundary, &pattern, &path)
            .await
            .map_err(|e| e.to_string())?;
        let matches: Vec<String> =
            serde_json::from_value(val.get("matches").cloned().unwrap_or(val))
                .map_err(|e| format!("deserialize glob: {e}"))?;
        Ok(Json(fs::GlobResults { matches }))
    }

    #[tool(description = "Search files using regular expression")]
    pub(crate) async fn grep(
        &self,
        Parameters(GrepRequest {
            pattern,
            path,
            root_id,
        }): Parameters<GrepRequest>,
    ) -> Result<Json<fs::GrepResults>, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let val = self
            .router
            .grep_in_root(&self.ws_id, &boundary, &pattern, &path)
            .await
            .map_err(|e| e.to_string())?;
        let matches: Vec<fs::MatchResult> =
            serde_json::from_value(val.get("matches").cloned().unwrap_or(val))
                .map_err(|e| format!("deserialize grep: {e}"))?;
        Ok(Json(fs::GrepResults { matches }))
    }

    #[tool(description = "Execute a shell command inside a sandboxed Docker container")]
    pub(crate) async fn execute_command(
        &self,
        Parameters(ExecuteCommandRequest {
            command,
            args,
            timeout,
            truncate_limit,
            cwd,
            root_id,
        }): Parameters<ExecuteCommandRequest>,
    ) -> Result<Json<CommandResult>, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let cwd = execution_cwd(&boundary, cwd.as_deref())?;
        let val = self
            .router
            .execute_command_in_root(
                &self.ws_id,
                &boundary,
                &cwd,
                &command,
                args,
                timeout,
                truncate_limit,
            )
            .await
            .map_err(|e| e.to_string())?;
        let result: CommandResult = serde_json::from_value(val).map_err(|e| e.to_string())?;
        Ok(Json(result))
    }

    #[tool(
        description = "Read one page of retained command output by artifact_id (stream=stdout|stderr, byte offset/limit; returns available/data/offset/nextOffset/sizeBytes/truncated, or available=false with a reason when expired or missing)"
    )]
    pub(crate) async fn read_command_output(
        &self,
        Parameters(ReadCommandOutputRequest {
            artifact_id,
            stream,
            offset,
            limit,
        }): Parameters<ReadCommandOutputRequest>,
    ) -> Result<Json<serde_json::Value>, String> {
        // 结构化分页页直出，不是行数组；stream 与 workspace 归属校验在容器侧
        // fail-closed，见 `spec/protocol/mcp.md` 的工具表。
        let stream = stream.as_deref().unwrap_or("stdout");
        let val = self
            .router
            .read_command_output(&self.ws_id, &artifact_id, stream, offset, limit)
            .await
            .map_err(|e| e.to_string())?;
        Ok(Json(val))
    }

    #[tool(description = "Get file or directory metadata")]
    pub(crate) async fn get_file_info(
        &self,
        Parameters(GetFileInfoRequest { path, root_id }): Parameters<GetFileInfoRequest>,
    ) -> Result<Json<FileInfo>, String> {
        let root_id = self.tool_root_id(root_id.as_deref())?;
        let boundary = self.root_boundary_for(&root_id).await?;
        let val = self
            .router
            .get_file_info_in_root(&self.ws_id, &boundary, &path)
            .await
            .map_err(|e| e.to_string())?;
        let info: FileInfo = serde_json::from_value(val).map_err(|e| e.to_string())?;
        Ok(Json(info))
    }
}

impl XiheRuntime {
    pub(crate) fn tool_router() -> rmcp::handler::server::router::tool::ToolRouter<Self> {
        Self::tools_a() + Self::tools_b() + Self::tools_c()
    }
}
