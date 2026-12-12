use super::*;

#[tool_handler]
impl ServerHandler for XiheRuntime {
    fn supported_protocol_versions(&self) -> Cow<'static, [ProtocolVersion]> {
        xihe_runtime::mcp_protocol::server_supported_versions()
    }

    // 读取 CP 随请求下发的等待值（含性质标记），按三条判断得出生效值并以
    // task_local 传给 executor；无头时退回本模块 ENV / 默认。
    async fn call_tool(
        &self,
        request: rmcp::model::CallToolRequestParams,
        context: rmcp::service::RequestContext<rmcp::RoleServer>,
    ) -> Result<rmcp::model::CallToolResponse, rmcp::ErrorData> {
        let effective = tool_timeout::resolve_from_extensions(&context.extensions)
            .unwrap_or_else(tool_timeout::current_or_resolve);
        // 关联键随请求透传：exec 日志与超时错误携带同一 toolCallId。
        let correlation = tool_timeout::correlation_from_extensions(&context.extensions);
        // CP 下发的输出上限授权：调用方只可收窄。
        let output_limit = tool_timeout::output_limit_from_extensions(&context.extensions);
        let request_headers = context
            .extensions
            .get::<axum::http::request::Parts>()
            .map(|parts| parts.headers.clone())
            .unwrap_or_default();
        // CP freezes the scoped root set per run. A malformed header is a protocol
        // error, never a silent fallback to the whole workspace.
        let root_grants = match context
            .extensions
            .get::<axum::http::request::Parts>()
            .and_then(|parts| {
                parts
                    .headers
                    .get(xihe_runtime::run_scope::ROOT_GRANTS_HEADER)
            })
            .and_then(|value| value.to_str().ok())
        {
            Some(raw) => Some(
                xihe_runtime::run_scope::parse_header(raw)
                    .map_err(|detail| rmcp::ErrorData::invalid_params(detail, None))?,
            ),
            None => None,
        };
        let working_root_id = match context
            .extensions
            .get::<axum::http::request::Parts>()
            .and_then(|parts| {
                parts
                    .headers
                    .get(xihe_runtime::run_scope::WORKING_ROOT_HEADER)
            })
            .map(|value| {
                value.to_str().map_err(|_| {
                    rmcp::ErrorData::invalid_params("working-root header is not valid ASCII", None)
                })
            })
            .transpose()?
        {
            Some(raw) => xihe_runtime::run_scope::parse_working_root_header(Some(raw))
                .map_err(|detail| rmcp::ErrorData::invalid_params(detail, None))?,
            None => None,
        };
        if let (Some(grants), Some(working_root_id)) =
            (root_grants.as_ref(), working_root_id.as_ref())
            && !grants.iter().any(|grant| &grant.root_id == working_root_id)
        {
            return Err(rmcp::ErrorData::invalid_params(
                "working root is not part of the frozen root grants",
                None,
            ));
        }
        tracing::info!(
            target: "timeout",
            tool = %request.name,
            "tool call wait: {}{} outputLimit={}",
            effective.signature(),
            correlation.render(),
            output_limit.map(|v| v.to_string()).unwrap_or_else(|| "-".to_string())
        );
        let tool_call_context =
            rmcp::handler::server::tool::ToolCallContext::new(self, request, context);
        let tool_router = Self::tool_router();
        let scoped_router = tool_timeout::scope_tool_call(
            effective,
            correlation,
            output_limit,
            tool_router.call(tool_call_context),
        );
        let call = fetch::scope_request_headers(request_headers, scoped_router);
        let scoped = async move {
            match root_grants {
                Some(grants) => xihe_runtime::run_scope::scope_root_grants(grants, call).await,
                None => call.await,
            }
        };
        let result = match working_root_id {
            Some(root_id) => xihe_runtime::run_scope::scope_working_root(root_id, scoped).await,
            None => scoped.await,
        };
        match result {
            Err(error) => match file_conflict_tool_result(&error) {
                Some(conflict) => Ok(conflict.into()),
                None => Err(error),
            },
            Ok(response) => Ok(response),
        }
    }
}
