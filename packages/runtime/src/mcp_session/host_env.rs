//! MCP line/response/env helpers split out of `mcp_session.rs`.

use std::collections::HashMap;

use crate::plugin::spec::INHERITED_ENV_KEYS;

/// Host MCP children get the OS discovery keys they need, never the Runtime's
/// API tokens or provider credentials. CP-owned execution modes remain the
/// authority for network/egress policy.
pub(super) fn mcp_host_env() -> HashMap<String, String> {
    mcp_host_env_from(std::env::vars_os())
}

pub(super) fn mcp_host_env_from<I>(vars: I) -> HashMap<String, String>
where
    I: IntoIterator<Item = (std::ffi::OsString, std::ffi::OsString)>,
{
    const MCP_EXTRA_KEYS: &[&str] = &[
        "USERPROFILE",
        "APPDATA",
        "LOCALAPPDATA",
        "PROGRAMDATA",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
        "PROGRAMW6432",
        "NUMBER_OF_PROCESSORS",
        "PROCESSOR_ARCHITECTURE",
        "PROCESSOR_IDENTIFIER",
    ];
    let mut env = HashMap::new();
    for (key, value) in vars {
        let Some(name) = key.to_str() else {
            continue;
        };
        let upper = name.to_ascii_uppercase();
        if !INHERITED_ENV_KEYS.contains(&upper.as_str())
            && !MCP_EXTRA_KEYS.contains(&upper.as_str())
        {
            continue;
        }
        let Some(text) = value.to_str() else {
            continue;
        };
        env.insert(upper, text.to_string());
    }
    env
}
