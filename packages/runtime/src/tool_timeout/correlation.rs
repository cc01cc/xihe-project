use super::*;

/// 一次工具调用的关联键（三层日志共用；缺失时留空不猜测）。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Correlation {
    pub tool_call_id: Option<String>,
    pub run_id: Option<String>,
    pub request_id: Option<String>,
    /// `X-Mcp-Invocation-Id`（迟到终止新 target）；无 gate 行时为空。
    pub invocation_id: Option<String>,
    /// `X-Job-Id`（job 场景关联，当前无生产方）。
    pub job_id: Option<String>,
}

impl Correlation {
    /// 单行追加载荷（署名后缀；无任何键时为空串）。
    pub fn render(&self) -> String {
        let mut out = String::new();
        if let Some(id) = &self.tool_call_id {
            out.push_str(&format!(" toolCallId={id}"));
        }
        if let Some(id) = &self.run_id {
            out.push_str(&format!(" runId={id}"));
        }
        if let Some(id) = &self.request_id {
            out.push_str(&format!(" requestId={id}"));
        }
        if let Some(id) = &self.invocation_id {
            out.push_str(&format!(" invocationId={id}"));
        }
        if let Some(id) = &self.job_id {
            out.push_str(&format!(" jobId={id}"));
        }
        out
    }
}

/// 从请求头解析关联键（HTTP transport 经 Parts 注入；直连/单测缺失时全空）。
pub fn correlation_from_headers(headers: &HeaderMap) -> Correlation {
    let value = |name: &str| {
        headers
            .get(name)
            .and_then(|raw| raw.to_str().ok())
            .map(str::trim)
            .filter(|raw| !raw.is_empty())
            .map(str::to_string)
    };
    Correlation {
        tool_call_id: value(HEADER_TOOL_CALL_ID),
        run_id: value(HEADER_RUN_ID),
        request_id: value(HEADER_REQUEST_ID).or_else(crate::request_id::current_opt),
        invocation_id: value(HEADER_INVOCATION_ID),
        job_id: value(HEADER_JOB_ID),
    }
}

/// 从 rmcp 请求上下文 extensions 取关联键。
pub fn correlation_from_extensions(extensions: &rmcp::model::Extensions) -> Correlation {
    extensions
        .get::<request::Parts>()
        .map(|parts| correlation_from_headers(&parts.headers))
        .unwrap_or_default()
}
