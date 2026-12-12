//! One-shot Workspace file worker used by the Windows MXC Router path.
//!
//! The worker has no mutable session state. Its stdin contains one operation
//! frame and it emits one JSON response before exiting. Binary writes use a
//! JSON header followed by an unsigned little-endian length and exactly that
//! many raw bytes.

pub(crate) use std::path::{Path, PathBuf};

pub(crate) use serde_json::Value;
pub(crate) use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

pub(crate) use crate::error::{Result, RuntimeError};
pub(crate) use crate::fs;
mod codec;
mod run;
mod types;
pub use codec::*;
pub use run::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn binary_frame_has_length_prefix_and_exact_payload() {
        let frame =
            encode_binary_request("x.bin", None, &[0, 1, 0xff], Some("req-bin")).expect("frame");
        let header_end = frame
            .iter()
            .position(|byte| *byte == b'\n')
            .expect("header");
        let header: Value =
            serde_json::from_slice(&frame[..header_end]).expect("binary header json");
        assert_eq!(header["requestId"], "req-bin");
        assert_eq!(
            u64::from_le_bytes(frame[header_end + 1..header_end + 9].try_into().unwrap()),
            3
        );
        assert_eq!(&frame[header_end + 9..], &[0, 1, 0xff]);
    }

    #[test]
    fn binary_frame_rejects_payload_over_cap() {
        let error =
            encode_binary_request("x.bin", None, &vec![0; MAX_FILE_OPERATION_BYTES + 1], None)
                .expect_err("oversized payload");
        assert!(matches!(error, RuntimeError::PayloadTooLarge { .. }));
    }

    #[test]
    fn response_echoes_request_id_on_success_and_error() {
        let ok = serde_json::to_value(finish(Some("req-ok".into()), Ok(Value::Null)))
            .expect("success json");
        assert_eq!(ok["requestId"], "req-ok");
        let failed = serde_json::to_value(finish(
            Some("req-err".into()),
            Err(RuntimeError::InvalidPath("bad".into())),
        ))
        .expect("error json");
        assert_eq!(failed["requestId"], "req-err");
        assert_eq!(failed["errorCode"], "INVALID_PATH");
    }

    #[test]
    fn request_header_accepts_snake_and_camel_request_id() {
        for (key, value) in [("request_id", "req-snake"), ("requestId", "req-camel")] {
            let header = serde_json::json!({
                "operation": "read_file",
                "payload": {"path": "probe.txt"},
                key: value,
            });
            let request: OperationRequest = serde_json::from_value(header).expect("worker header");
            assert_eq!(request.request_id.as_deref(), Some(value), "{key}");
        }
    }

    /// The worker must route a `rootId` to that root's own host path
    /// instead of always resolving against the primary `--workspace`.
    #[tokio::test]
    async fn root_table_routes_reads_and_writes_to_the_selected_root() {
        let primary = tempfile::TempDir::new().expect("primary tempdir");
        let root_b = tempfile::TempDir::new().expect("root b tempdir");
        let roots = vec![
            ("ws-primary".to_string(), primary.path().to_path_buf()),
            ("root-b".to_string(), root_b.path().to_path_buf()),
        ];

        let write = OperationRequest {
            operation: "write_file".to_string(),
            payload: serde_json::json!({"path": "probe.txt", "content": "from-root-b", "rootId": "root-b"}),
            request_id: None,
        };
        dispatch(&write, None, &roots)
            .await
            .expect("write through root-b");
        assert_eq!(
            std::fs::read_to_string(root_b.path().join("probe.txt")).expect("root b file"),
            "from-root-b"
        );
        assert!(!primary.path().join("probe.txt").exists());

        let read = OperationRequest {
            operation: "read_file".to_string(),
            payload: serde_json::json!({"path": "probe.txt", "rootId": "root-b"}),
            request_id: None,
        };
        let value = dispatch(&read, None, &roots)
            .await
            .expect("read through root-b");
        assert_eq!(value["content"], "from-root-b");

        let unknown = OperationRequest {
            operation: "read_file".to_string(),
            payload: serde_json::json!({"path": "probe.txt", "rootId": "root-unknown"}),
            request_id: None,
        };
        assert!(matches!(
            dispatch(&unknown, None, &roots).await,
            Err(RuntimeError::InvalidPath(_))
        ));

        let missing = OperationRequest {
            operation: "read_file".to_string(),
            payload: serde_json::json!({"path": "probe.txt"}),
            request_id: None,
        };
        match dispatch(&missing, None, &roots).await {
            Err(RuntimeError::InvalidPath(detail)) => {
                assert_eq!(detail, "ROOT_ID_REQUIRED");
            }
            other => panic!("missing rootId must fail closed: {other:?}"),
        }
    }

    #[tokio::test]
    async fn expected_sha256_mismatch_is_file_conflict() {
        let root = tempfile::TempDir::new().expect("tempdir");
        std::fs::write(root.path().join("guarded.txt"), "before").expect("seed");
        let roots = vec![("root-a".to_string(), root.path().to_path_buf())];
        let request = OperationRequest {
            operation: "write_file".to_string(),
            payload: serde_json::json!({
                "path": "guarded.txt",
                "content": "after",
                "expectedSha256": "0".repeat(64),
                "rootId": "root-a",
            }),
            request_id: None,
        };

        let error = dispatch(&request, None, &roots)
            .await
            .expect_err("stale hash must fail closed");
        assert!(matches!(error, RuntimeError::FileConflict { .. }));
        assert_eq!(
            std::fs::read_to_string(root.path().join("guarded.txt")).expect("unchanged"),
            "before"
        );
    }
}
