use super::*;

/// 读取本模块 ENV 覆盖；非法值 WARN 后忽略（fail-closed，不放大）。
pub fn env_override() -> Option<u64> {
    match std::env::var(ENV_KEY) {
        Ok(raw) => match raw.trim().parse::<u64>() {
            Ok(value) if value > 0 => Some(value),
            _ => {
                tracing::warn!(key = ENV_KEY, value = %raw, "invalid tool timeout env; ignoring");
                None
            }
        },
        Err(_) => None,
    }
}

/// 取值顺序：per-call → 本模块 ENV → 下发值 → 默认。`delivered` = CP 下发的 (秒数, 性质)。
pub fn resolve(delivered: Option<(u64, Option<ValueOrigin>)>, env: Option<u64>) -> EffectiveWait {
    match (delivered, env) {
        // per-call 最高：压过本模块 ENV（署名记录被压制的 ENV 值）
        (Some((secs, Some(ValueOrigin::PerCall))), env_secs) => EffectiveWait {
            seconds: secs,
            source: WaitSource::Cp,
            value_origin: Some(ValueOrigin::PerCall),
            overridden_seconds: env_secs,
        },
        // 本模块 ENV 显式 → 用它，压制 config 下发值
        (Some((secs, origin)), Some(env_secs)) => EffectiveWait {
            seconds: env_secs,
            source: WaitSource::Env,
            value_origin: origin,
            overridden_seconds: Some(secs),
        },
        // 用下发值
        (Some((secs, origin)), None) => EffectiveWait {
            seconds: secs,
            source: WaitSource::Cp,
            value_origin: origin,
            overridden_seconds: None,
        },
        (None, Some(env_secs)) => EffectiveWait {
            seconds: env_secs,
            source: WaitSource::Env,
            value_origin: None,
            overridden_seconds: None,
        },
        (None, None) => EffectiveWait {
            seconds: DEFAULT_WAIT_SECS,
            source: WaitSource::Default,
            value_origin: None,
            overridden_seconds: None,
        },
    }
}

/// 从请求头解析下发值；缺头或非法值 → None（退回 ENV / 默认）。
pub fn delivered_from_headers(headers: &HeaderMap) -> Option<(u64, Option<ValueOrigin>)> {
    let secs = headers
        .get(HEADER_TIMEOUT)
        .and_then(|value| value.to_str().ok())
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .filter(|secs| *secs > 0)?;
    let origin = headers
        .get(HEADER_ORIGIN)
        .and_then(|value| value.to_str().ok())
        .and_then(ValueOrigin::parse);
    Some((secs, origin))
}

/// 从 rmcp 请求上下文 extensions 取头并解析（HTTP transport 由 `handle_post` 注入 Parts）。
pub fn resolve_from_extensions(extensions: &rmcp::model::Extensions) -> Option<EffectiveWait> {
    let parts = extensions.get::<request::Parts>()?;
    Some(resolve(
        delivered_from_headers(&parts.headers),
        env_override(),
    ))
}
