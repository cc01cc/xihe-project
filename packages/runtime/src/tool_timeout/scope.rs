use super::*;

/// 在 task_local 作用域内执行本次工具调用；`exec_oneshot` 由此读取生效值。
pub async fn scope<F: std::future::Future>(effective: EffectiveWait, future: F) -> F::Output {
    EFFECTIVE_WAIT.scope(effective, future).await
}

/// 同 `scope`，并携带本次调用的关联键。
#[cfg(test)]
pub async fn scope_with_correlation<F: std::future::Future>(
    effective: EffectiveWait,
    correlation: Correlation,
    future: F,
) -> F::Output {
    EFFECTIVE_WAIT
        .scope(effective, CORRELATION.scope(correlation, future))
        .await
}

/// 完整作用域：生效值 + 关联键 + 输出上限授权。
pub async fn scope_tool_call<F: std::future::Future>(
    effective: EffectiveWait,
    correlation: Correlation,
    output_limit: Option<u64>,
    future: F,
) -> F::Output {
    EFFECTIVE_WAIT
        .scope(
            effective,
            CORRELATION.scope(correlation, OUTPUT_LIMIT.scope(output_limit, future)),
        )
        .await
}

/// 当前关联键；无 scope（直连 MCP / 单测）时全空。
pub fn current_correlation() -> Correlation {
    CORRELATION
        .try_with(|value| value.clone())
        .unwrap_or_default()
}

/// 当前输出上限授权；无 scope 时为 None（沿用调用方值 / 沙盒默认）。
pub fn current_output_limit() -> Option<u64> {
    OUTPUT_LIMIT.try_with(|value| *value).ok().flatten()
}

/// 当前生效值；无 scope（直连 MCP / 单测）时返回 None。
pub fn current() -> Option<EffectiveWait> {
    EFFECTIVE_WAIT.try_with(|value| *value).ok()
}

/// 当前生效值；无 scope 时按"仅 ENV / 默认"即时解析（离线兜底路径）。
pub fn current_or_resolve() -> EffectiveWait {
    current().unwrap_or_else(|| resolve(None, env_override()))
}

/// 当前署名字符串（超时错误 detail 与日志使用）。
pub fn current_signature() -> String {
    current_or_resolve().signature()
}
