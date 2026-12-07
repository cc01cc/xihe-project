//! Split out of `remote_mcp.rs` to keep the file-size gate green.

//! PLAN-0654 T1.2: the transport classifier is `pub(crate)`, so its tests live next
//! to it. A real connection to a closed loopback port yields a genuine
//! `reqwest::Error` without any network beyond loopback.

use super::{RemoteMcpError, classify_send_error};

async fn sample_reqwest_error() -> reqwest::Error {
    reqwest::Client::new()
        .get("http://127.0.0.1:1/")
        .send()
        .await
        .expect_err("connecting to a closed port must fail")
}

#[tokio::test]
async fn closed_port_classifies_into_the_transport_vocabulary() {
    let error = sample_reqwest_error().await;
    let message = format!("{error:#}").to_lowercase();
    let classified = classify_send_error(error);
    let is_transport_class = matches!(
        classified,
        RemoteMcpError::ConnectRefused
            | RemoteMcpError::TransportFailed
            | RemoteMcpError::DnsFailed
            | RemoteMcpError::TlsFailed
    );
    assert!(
        is_transport_class,
        "closed-port error must classify into the transport vocabulary, got {message}"
    );
}

#[tokio::test]
async fn unknown_error_form_stays_in_the_transport_vocabulary() {
    // A builder error (illegal header) is neither connect nor timeout; per the
    // conservative-classification ruling it must land in the transport bucket
    // (wire code REMOTE_MCP_TRANSPORT_FAILED), never in a caller-error class.
    let error = reqwest::Client::new()
        .get("http://127.0.0.1:1/")
        .header("x-bad", "`n")
        .send()
        .await
        .expect_err("invalid header value must fail before any I/O");
    let classified = classify_send_error(error);
    assert!(
        matches!(
            classified,
            RemoteMcpError::Request(_) | RemoteMcpError::TransportFailed
        ),
        "unknown error form must stay in the transport vocabulary, got {classified:?}"
    );
}
