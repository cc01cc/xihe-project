use super::*;

pub(crate) async fn reap_host_child(
    workspace_id: &str,
    server_id: &str,
    mut child: tokio::process::Child,
) {
    let _ = child.start_kill();
    if tokio::time::timeout(Duration::from_secs(3), child.wait())
        .await
        .is_err()
    {
        warn!(
            workspace_id,
            server_id, "mcp session child did not exit during start-failure cleanup"
        );
    }
}

/// Host/MXC lane reader: newline framing over the child's OS pipes. stderr is
/// logged, never parsed as JSON-RPC.
pub(crate) async fn host_reader_task(
    stdout: tokio::process::ChildStdout,
    stderr: tokio::process::ChildStderr,
    tx: mpsc::UnboundedSender<LineEvent>,
) {
    tokio::spawn(async move {
        let mut lines = BufReader::new(stderr).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            warn!(
                frame = %crate::log_redact::redact_text(&line),
                "mcp session stderr"
            );
        }
    });
    let mut lines = BufReader::new(stdout).lines();
    loop {
        match lines.next_line().await {
            Ok(Some(line)) => {
                if line.len() > MAX_FRAME_BYTES {
                    let _ = tx.send(LineEvent::Closed(Some(format!(
                        "frame exceeds {MAX_FRAME_BYTES} bytes"
                    ))));
                    return;
                }
                if tx.send(LineEvent::Line(line.into_bytes())).is_err() {
                    return;
                }
            }
            Ok(None) => {
                let _ = tx.send(LineEvent::Closed(None));
                return;
            }
            Err(error) => {
                let _ = tx.send(LineEvent::Closed(Some(format!("stream error: {error}"))));
                return;
            }
        }
    }
}
