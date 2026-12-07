//! MCP execution-lane selection split out of `mcp_session.rs`.

use serde_json::Value;

/// Where the stdio MCP server process runs. Both Windows execution modes use
/// the same host-long-lived child; Docker is a terminal `UNSUPPORTED` state.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum McpExecutionLane {
    Host,
    Mxc,
    DockerFrozen,
    Unsupported,
}

impl McpExecutionLane {
    pub fn from_execution_mode(mode: &str) -> Self {
        match mode {
            "windows-host" => Self::Host,
            "windows-mxc" => Self::Mxc,
            "docker" => Self::DockerFrozen,
            _ => Self::Unsupported,
        }
    }

    /// Read-only capability projection for the execution lane. It states where
    /// the stdio MCP process runs; it does not alter the spawn path.
    pub fn capability(&self) -> Value {
        match self {
            Self::Host => serde_json::json!({
                "lane": "host",
                "processHost": "windows-host",
                "hostProcess": true,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": true,
                "available": true,
            }),
            Self::Mxc => serde_json::json!({
                "lane": "mxc",
                "processHost": "windows-host",
                "hostProcess": true,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": true,
            }),
            Self::DockerFrozen => serde_json::json!({
                "lane": "docker-frozen",
                "processHost": "windows-host",
                "hostProcess": false,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": false,
                "reason": self.unsupported_reason(),
            }),
            Self::Unsupported => serde_json::json!({
                "lane": "unsupported",
                "processHost": "windows-host",
                "hostProcess": false,
                "entersMxcSandbox": false,
                "pathScopeAdvisoryOnly": false,
                "available": false,
                "reason": self.unsupported_reason(),
            }),
        }
    }

    /// The only process carrier this lane supports. Both Windows execution
    /// modes share the host child; Docker and unknown modes have none.
    pub fn process_carrier(&self) -> Option<&'static str> {
        match self {
            Self::Host | Self::Mxc => Some("windows-host"),
            Self::DockerFrozen | Self::Unsupported => None,
        }
    }

    pub fn is_host(&self) -> bool {
        matches!(self, Self::Host | Self::Mxc)
    }

    pub fn code(&self) -> &'static str {
        match self {
            Self::Host => "host",
            Self::Mxc => "mxc",
            Self::DockerFrozen => "docker-frozen",
            Self::Unsupported => "unsupported",
        }
    }

    pub fn unsupported_reason(&self) -> Option<String> {
        match self {
            Self::Host | Self::Mxc => None,
            Self::DockerFrozen => {
                Some("UNSUPPORTED: Docker is frozen for stdio MCP; no host fallback".to_string())
            }
            Self::Unsupported => {
                Some("UNSUPPORTED: stdio MCP requires windows-host or windows-mxc".to_string())
            }
        }
    }
}
