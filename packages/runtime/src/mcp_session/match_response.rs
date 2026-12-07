//! MCP line/response/env helpers split out of `mcp_session.rs`.

use serde_json::Value;

pub fn match_response(line: &[u8], request_id: Option<&Value>) -> Option<Value> {
    let value = serde_json::from_slice::<Value>(line).ok()?;
    let response_id = value.get("id")?;
    if request_id.is_some_and(|id| id != response_id) {
        return None;
    }
    Some(value)
}
