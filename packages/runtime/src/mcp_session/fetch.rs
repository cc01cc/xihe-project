//! stdio MCP spec fetch: one CP lookup that returns a hash plus the server specs.

use serde_json::Value;

use super::StdioServerSpec;

/// CP stdio 配置拉取：`Err` 与「空配置」必须可区分，调用方在错误时保留现有会话。
pub async fn fetch_stdio_specs(
    cp_url: &str,
    api_token: &str,
    workspace_id: &str,
) -> std::result::Result<(String, Vec<StdioServerSpec>), String> {
    let url = format!("{cp_url}/internal/v1/workspaces/{workspace_id}/stdio-servers");
    let resp = reqwest::Client::new()
        .get(&url)
        .bearer_auth(api_token)
        .send()
        .await
        .map_err(|error| format!("stdio-servers request failed: {error}"))?;
    if !resp.status().is_success() {
        return Err(format!("stdio-servers returned {}", resp.status()));
    }
    let config = resp
        .json::<Value>()
        .await
        .map_err(|error| format!("failed to parse stdio-servers: {error}"))?;
    let hash = config
        .get("hash")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let mut specs = Vec::new();
    if let Some(servers) = config.get("servers").and_then(Value::as_array) {
        for server in servers {
            let server_id = server.get("name").and_then(Value::as_str).unwrap_or("");
            if server_id.is_empty() {
                continue;
            }
            let config_obj = server.get("config");
            let command = config_obj
                .and_then(|c| c.get("command"))
                .and_then(Value::as_str)
                .unwrap_or("");
            if command.is_empty() {
                continue;
            }
            let args: Vec<String> = config_obj
                .and_then(|c| c.get("args"))
                .and_then(Value::as_array)
                .map(|values| {
                    values
                        .iter()
                        .filter_map(|value| value.as_str().map(String::from))
                        .collect()
                })
                .unwrap_or_default();
            specs.push(StdioServerSpec {
                server_id: server_id.to_string(),
                command: command.to_string(),
                args,
                spec_hash: hash.clone(),
            });
        }
    }
    Ok((hash, specs))
}
