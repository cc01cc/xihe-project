use super::*;

/// Send a line-based request to the container file service via Unix socket.
/// Protocol: first line = action, second line = path, optional third line = content.
/// Response: first line = "ok" or "error", remaining lines = payload.
#[cfg(unix)]
pub(crate) async fn call_file_service(
    socket_path: &Path,
    action: &str,
    path: &str,
    content: Option<&str>,
) -> Result<Vec<String>> {
    let stream = UnixStream::connect(socket_path)
        .await
        .map_err(|e| RuntimeError::InvalidPath(format!("file service socket: {e}")))?;
    let (reader, mut writer) = stream.into_split();

    let mut buf = format!("{action}\n{path}\n");
    if let Some(c) = content {
        buf.push_str(c);
        buf.push('\n');
    }
    writer
        .write_all(buf.as_bytes())
        .await
        .map_err(|e| RuntimeError::InvalidPath(format!("file service write: {e}")))?;
    writer.shutdown().await.ok();

    let mut lines = Vec::new();
    let mut buf_reader = BufReader::new(reader);
    let mut line = String::new();
    loop {
        line.clear();
        let n = buf_reader
            .read_line(&mut line)
            .await
            .map_err(|e| RuntimeError::InvalidPath(format!("file service read: {e}")))?;
        if n == 0 {
            break;
        }
        lines.push(line.trim_end().to_string());
    }

    if lines.is_empty() {
        return Err(RuntimeError::InvalidPath(
            "empty response from file service".into(),
        ));
    }
    if lines[0] == "error" && lines.len() > 1 {
        return Err(RuntimeError::InvalidPath(lines[1..].join("\n")));
    }
    if lines[0] != "ok" {
        return Err(RuntimeError::InvalidPath(format!(
            "file service unexpected status: {}",
            lines[0]
        )));
    }
    Ok(lines[1..].to_vec())
}

#[cfg(not(unix))]
pub(crate) async fn call_file_service(
    _socket_path: &Path,
    _action: &str,
    _path: &str,
    _content: Option<&str>,
) -> Result<Vec<String>> {
    Err(RuntimeError::InvalidPath(
        "file service Unix socket is unavailable on this platform".into(),
    ))
}

/// notify 9 changed `Config` from "all events" to an explicit `EventKindMask`.
/// Pin the mask to exactly what notify v8 reported: create / remove / all modify
/// plus open and close-after-write access events. Without this, a future default
/// change could silently drop create/remove events.
pub fn watch_event_config() -> notify::Config {
    notify::Config::default().with_event_kinds(
        notify::EventKindMask::CORE
            | notify::EventKindMask::ACCESS_OPEN
            | notify::EventKindMask::ACCESS_CLOSE,
    )
}
