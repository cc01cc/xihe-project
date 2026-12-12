use super::*;

/// Encodes a binary write frame for the worker stdin.
pub fn encode_binary_request(
    path: &str,
    root_id: Option<&str>,
    data: &[u8],
    request_id: Option<&str>,
) -> Result<Vec<u8>> {
    ensure_payload_size(data.len())?;
    let header = serde_json::to_vec(&serde_json::json!({
        "operation": "write_binary",
        "payload": {"path": path, "rootId": root_id},
        "requestId": request_id,
    }))
    .map_err(|error| RuntimeError::Command(format!("serialize file worker header: {error}")))?;
    let mut frame = Vec::with_capacity(header.len() + 1 + 8 + data.len());
    frame.extend_from_slice(&header);
    frame.push(b'\n');
    frame.extend_from_slice(&(data.len() as u64).to_le_bytes());
    frame.extend_from_slice(data);
    Ok(frame)
}

pub fn ensure_payload_size(size: usize) -> Result<()> {
    if size > MAX_FILE_OPERATION_BYTES {
        return Err(RuntimeError::PayloadTooLarge {
            actual: size,
            limit: MAX_FILE_OPERATION_BYTES,
        });
    }
    Ok(())
}

/// Parse repeated `--root <rootId>=<absolute hostPath>` arguments.
pub(crate) fn parse_root_table(args: &[String]) -> anyhow::Result<Vec<(String, PathBuf)>> {
    let mut roots = Vec::new();
    for pair in args.windows(2) {
        if pair[0] != "--root" {
            continue;
        }
        let (root_id, host_path) = pair[1]
            .split_once('=')
            .ok_or_else(|| anyhow::anyhow!("--root must be <rootId>=<absolute hostPath>"))?;
        if root_id.trim().is_empty() || host_path.trim().is_empty() {
            anyhow::bail!("--root carries a blank rootId or hostPath");
        }
        let path = PathBuf::from(host_path);
        if !path.is_absolute() {
            anyhow::bail!("--root hostPath is not absolute: {host_path}");
        }
        roots.push((root_id.to_string(), path));
    }
    Ok(roots)
}

/// Select the explicitly declared root boundary for one operation.
/// A missing/blank `rootId` or an unknown id fails closed.
pub(crate) fn resolve_boundary<'a>(
    roots: &'a [(String, PathBuf)],
    root_id: Option<&str>,
) -> Result<&'a Path> {
    let root_id = root_id
        .map(str::trim)
        .filter(|root_id| !root_id.is_empty())
        .ok_or_else(|| RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()))?;
    roots
        .iter()
        .find(|(id, _)| id == root_id)
        .map(|(_, path)| path.as_path())
        .ok_or_else(|| RuntimeError::InvalidPath(format!("unknown rootId {root_id:?}")))
}
