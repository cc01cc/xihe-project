// 工具超时的取值与传递统一在 `tool_timeout`：
// 生效值由 CP 下发 + 本模块 ENV 覆盖，经 task_local 传入本模块；此处只消费，不做计算。
pub(crate) use std::collections::HashMap;
pub(crate) use std::sync::{Arc, Mutex as StdMutex};
pub(crate) use std::time::Duration;

pub(crate) use crate::tool_timeout;

pub(crate) use bollard::Docker;
pub(crate) use bollard::exec::{CreateExecOptions, StartExecOptions, StartExecResults};
pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use serde_json::Value;
pub(crate) use tokio::io::AsyncWriteExt;
pub(crate) use tokio::sync::Mutex;
pub(crate) use tokio_stream::StreamExt;
pub(crate) use tokio_util::sync::CancellationToken;

pub(crate) use crate::error::{Result, RuntimeError};
pub(crate) use crate::file_worker::{self, MAX_FILE_OPERATION_BYTES};
pub(crate) use crate::fs;
pub(crate) use crate::gateway::WorkspaceRegistry;
pub(crate) use crate::hydrate::WorkspaceEnsurer;
pub(crate) use crate::workspace::WorkspaceManager;
mod file_worker_ops;
mod inflight;
mod operation;
pub(crate) use file_worker_ops::*;
pub use inflight::*;
pub use operation::*;

mod dispatch;

mod file_ops;

mod job_ops;

mod router;

#[cfg(test)]
mod in_flight_tests {
    use super::*;

    include!("tests_inflight.rs");
}

#[cfg(test)]
mod sandbox_error_mapping_tests {
    use super::*;
    use crate::tool_timeout::{self, ValueOrigin, WaitSource};

    include!("tests_sandbox_error.rs");
}

#[cfg(test)]
mod file_operation_tests {
    use super::*;

    include!("tests_file_ops.rs");
}

#[cfg(test)]
mod operation_response_tests {
    use super::OperationResponse;

    #[test]
    fn worker_camel_case_fields_are_parsed() {
        let response: OperationResponse = serde_json::from_value(serde_json::json!({
            "ok": false,
            "result": null,
            "error": {"code": "FILE_CONFLICT", "message": "conflict"},
            "errorCode": "FILE_CONFLICT",
            "requestId": "worker-req-1"
        }))
        .expect("worker response");
        assert_eq!(response.error_code.as_deref(), Some("FILE_CONFLICT"));
        assert_eq!(response.request_id.as_deref(), Some("worker-req-1"));
    }
}
