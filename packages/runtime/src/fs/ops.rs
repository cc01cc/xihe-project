//! File CRUD + container file-service ops.
//!
//! task-1269: moved verbatim out of `fs.rs` (pure split, no behaviour change).

use super::*;

pub async fn read_file(path: &str, workspace: &str) -> Result<String> {
    // Prefer container file service socket when available
    let socket = file_socket_path(workspace);
    if socket.exists() {
        let lines = call_file_service(&socket, "read", path, None).await?;
        return Ok(lines.join("\n"));
    }
    let full_path = resolve_read_path(path, workspace)?;
    Ok(tokio::fs::read_to_string(&full_path).await?)
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct ReadFileRangeRequest {
    pub path: String,
    pub offset: Option<usize>,
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct ReadFileRangeResult {
    pub content: String,
    pub total_lines: usize,
    pub is_binary: bool,
}

pub async fn read_file_range(
    path: &str,
    offset: Option<usize>,
    limit: Option<usize>,
    workspace: &str,
) -> Result<ReadFileRangeResult> {
    let full_path = resolve_read_path(path, workspace)?;
    let bytes = tokio::fs::read(&full_path).await?;

    // Binary detection: check first 8KB for null bytes
    let check_len = bytes.len().min(8192);
    let is_binary = bytes[..check_len].contains(&0x00);

    if is_binary {
        // PLAN-292 T6: base64 previews target images/docs opened in the UI;
        // cap the payload so an accidental huge binary cannot inflate the
        // MCP response (16 MiB raw ≈ 22 MiB base64).
        const BINARY_PREVIEW_MAX_BYTES: usize = 16 * 1024 * 1024;
        if bytes.len() > BINARY_PREVIEW_MAX_BYTES {
            return Err(RuntimeError::InvalidPath(format!(
                "file too large for binary preview: {} bytes (limit {} bytes)",
                bytes.len(),
                BINARY_PREVIEW_MAX_BYTES
            )));
        }
        let content = crate::BASE64_STANDARD_ENGINE.encode(&bytes);
        return Ok(ReadFileRangeResult {
            content,
            total_lines: 0,
            is_binary: true,
        });
    }

    let text = String::from_utf8(bytes)
        .map_err(|e| RuntimeError::InvalidPath(format!("Not valid UTF-8: {e}")))?;
    let lines: Vec<&str> = text.lines().collect();
    let total_lines = lines.len();

    let offset = offset.unwrap_or(1).max(1);
    let limit = limit.unwrap_or(total_lines);

    let start = (offset - 1).min(total_lines);
    let end = (start + limit).min(total_lines);

    let content: String = lines[start..end]
        .iter()
        .enumerate()
        .map(|(i, line)| format!("{} | {}", start + i + 1, line))
        .collect::<Vec<_>>()
        .join("\n");

    Ok(ReadFileRangeResult {
        content,
        total_lines,
        is_binary: false,
    })
}

pub async fn write_file_binary(path: &str, data: &[u8], workspace: &str) -> Result<String> {
    #[cfg(target_os = "linux")]
    let full_path = secure_write_beneath(path, workspace)?;
    #[cfg(not(target_os = "linux"))]
    let full_path = resolve_write_path(path, workspace)?;
    if let Some(parent) = full_path.parent() {
        tokio::fs::create_dir_all(parent).await?;
    }
    tokio::fs::write(&full_path, data).await?;
    Ok(format!("Written {} bytes to {}", data.len(), path))
}

pub async fn write_file(path: &str, content: &str, workspace: &str) -> Result<String> {
    write_file_checked(path, content, workspace, None).await
}

/// task-2272 T3.2: optional compare-and-swap write. `expectedSha256` is the
/// hex SHA-256 of the file's current content; a missing or different file is a
/// `FILE_CONFLICT`, never a silent overwrite. Callers that create a new file
/// omit the expectation.
pub async fn write_file_checked(
    path: &str,
    content: &str,
    workspace: &str,
    expected_sha256: Option<&str>,
) -> Result<String> {
    let socket = file_socket_path(workspace);
    #[cfg(target_os = "linux")]
    let full_path = secure_write_beneath(path, workspace)?;
    #[cfg(not(target_os = "linux"))]
    let full_path = resolve_write_path(path, workspace)?;
    verify_expected_sha256(path, &full_path, expected_sha256).await?;
    if socket.exists() {
        call_file_service(&socket, "write", path, Some(content)).await?;
        return Ok(format!("Written {} bytes to {}", content.len(), path));
    }
    if let Some(parent) = full_path.parent() {
        tokio::fs::create_dir_all(parent).await?;
    }
    tokio::fs::write(&full_path, content).await?;
    Ok(format!("Written {} bytes to {}", content.len(), path))
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct EditFileRequest {
    pub file_path: String,
    pub old_string: String,
    pub new_string: String,
    pub replace_all: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct EditFileResult {
    pub success: bool,
    pub replacements: usize,
    pub message: String,
}

pub async fn edit_file(
    file_path: &str,
    old_string: &str,
    new_string: &str,
    replace_all: bool,
    workspace: &str,
) -> Result<EditFileResult> {
    edit_file_checked(
        file_path,
        old_string,
        new_string,
        replace_all,
        workspace,
        None,
    )
    .await
}

/// task-2272 T3.2: edit with the same optional compare-and-swap precondition as
/// `write_file_checked`. The hash is over the whole pre-edit file, not the
/// `old_string` fragment.
pub async fn edit_file_checked(
    file_path: &str,
    old_string: &str,
    new_string: &str,
    replace_all: bool,
    workspace: &str,
    expected_sha256: Option<&str>,
) -> Result<EditFileResult> {
    let full_path = resolve_read_path(file_path, workspace)?;
    let content = match tokio::fs::read_to_string(&full_path).await {
        Ok(content) => content,
        Err(error)
            if error.kind() == std::io::ErrorKind::NotFound
                && normalize_expected_sha256(expected_sha256)?.is_some() =>
        {
            return Err(RuntimeError::FileConflict {
                path: file_path.to_string(),
            });
        }
        Err(error) => return Err(error.into()),
    };
    verify_expected_sha256(file_path, &full_path, expected_sha256).await?;

    if old_string.is_empty() {
        return Err(RuntimeError::InvalidPath(
            "old_string cannot be empty".into(),
        ));
    }

    let replacements: Vec<String> = content
        .match_indices(old_string)
        .map(|(pos, _)| format!("match at position {pos}"))
        .collect();

    if replacements.is_empty() {
        return Err(RuntimeError::FileNotFound(format!(
            "No match found for: {old_string}"
        )));
    }

    if !replace_all && replacements.len() > 1 {
        return Err(RuntimeError::InvalidPath(format!(
            "Found {} matches for '{}'. Set replace_all=true or narrow the pattern.",
            replacements.len(),
            old_string
        )));
    }

    let new_content = if replace_all {
        content.replace(old_string, new_string)
    } else {
        content.replacen(old_string, new_string, 1)
    };

    let replacement_count = new_content
        .match_indices(new_string)
        .count()
        .saturating_sub(content.match_indices(old_string).count())
        .saturating_add(if replace_all { replacements.len() } else { 1 });

    #[cfg(target_os = "linux")]
    let _ = secure_write_beneath(file_path, workspace)?;
    #[cfg(not(target_os = "linux"))]
    let _ = resolve_write_path(file_path, workspace)?;
    tokio::fs::write(&full_path, &new_content).await?;

    Ok(EditFileResult {
        success: true,
        replacements: replacement_count,
        message: format!("Replaced {replacement_count} occurrence(s) in {file_path}"),
    })
}

fn normalize_expected_sha256(expected_sha256: Option<&str>) -> Result<Option<String>> {
    let Some(raw) = expected_sha256 else {
        return Ok(None);
    };
    let value = raw.trim();
    if value.is_empty() {
        return Ok(None);
    }
    if value.len() != 64 || !value.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return Err(RuntimeError::InvalidPath(
            "expectedSha256 must be 64 hexadecimal characters".into(),
        ));
    }
    Ok(Some(value.to_ascii_lowercase()))
}

async fn verify_expected_sha256(
    display_path: &str,
    full_path: &std::path::Path,
    expected_sha256: Option<&str>,
) -> Result<()> {
    let Some(expected) = normalize_expected_sha256(expected_sha256)? else {
        return Ok(());
    };
    let current = match tokio::fs::read(full_path).await {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Err(RuntimeError::FileConflict {
                path: display_path.to_string(),
            });
        }
        Err(error) => return Err(error.into()),
    };
    let actual = crate::checkpoint_store::sha256_hex_bytes(current);
    if actual != expected {
        return Err(RuntimeError::FileConflict {
            path: display_path.to_string(),
        });
    }
    Ok(())
}

pub async fn delete_file(path: &str, workspace: &str) -> Result<String> {
    #[cfg(target_os = "linux")]
    secure_beneath_check(path, workspace)?;
    let socket = file_socket_path(workspace);
    if socket.exists() {
        call_file_service(&socket, "rm", path, None).await?;
        return Ok(format!("Deleted file: {path}"));
    }
    let full_path = resolve_write_path(path, workspace)?;
    if !full_path.exists() {
        return Err(RuntimeError::FileNotFound(format!(
            "File not found: {path}"
        )));
    }
    if !full_path.is_file() {
        return Err(RuntimeError::InvalidPath(format!("Not a file: {path}")));
    }
    tokio::fs::remove_file(&full_path).await?;
    Ok(format!("Deleted file: {path}"))
}

pub async fn delete_directory(path: &str, recursive: bool, workspace: &str) -> Result<String> {
    let socket = file_socket_path(workspace);
    if socket.exists() {
        let action = if recursive { "rmdir" } else { "rm" };
        call_file_service(&socket, action, path, None).await?;
        return Ok(format!(
            "Deleted directory{}: {}",
            if recursive { " (recursive)" } else { "" },
            path
        ));
    }
    let full_path = resolve_write_path(path, workspace)?;
    if !full_path.exists() {
        return Err(RuntimeError::FileNotFound(format!(
            "Directory not found: {path}"
        )));
    }
    if !full_path.is_dir() {
        return Err(RuntimeError::InvalidPath(format!(
            "Not a directory: {path}"
        )));
    }
    if full_path == Path::new(workspace) {
        return Err(RuntimeError::InvalidPath(
            "Cannot delete workspace root".into(),
        ));
    }
    if recursive {
        tokio::fs::remove_dir_all(&full_path).await?;
        Ok(format!("Deleted directory (recursive): {path}"))
    } else {
        tokio::fs::remove_dir(&full_path).await?;
        Ok(format!("Deleted directory: {path}"))
    }
}

pub async fn move_file(from: &str, to: &str, workspace: &str) -> Result<String> {
    #[cfg(target_os = "linux")]
    {
        secure_beneath_check(from, workspace)?;
        secure_beneath_check(to, workspace)?;
    }
    let src = resolve_write_path(from, workspace)?;
    let dst = resolve_write_path(to, workspace)?;
    if !src.exists() {
        return Err(RuntimeError::FileNotFound(format!(
            "Source not found: {from}"
        )));
    }
    if let Some(parent) = dst.parent() {
        tokio::fs::create_dir_all(parent).await?;
    }
    tokio::fs::rename(&src, &dst).await?;
    Ok(format!("Moved {from} to {to}"))
}

pub async fn copy_file(from: &str, to: &str, workspace: &str) -> Result<String> {
    #[cfg(target_os = "linux")]
    {
        secure_beneath_check(from, workspace)?;
        secure_beneath_check(to, workspace)?;
    }
    let src = resolve_read_path(from, workspace)?;
    let dst = resolve_write_path(to, workspace)?;
    if !src.exists() {
        return Err(RuntimeError::FileNotFound(format!(
            "Source not found: {from}"
        )));
    }
    if let Some(parent) = dst.parent() {
        tokio::fs::create_dir_all(parent).await?;
    }
    tokio::fs::copy(&src, &dst).await?;
    Ok(format!("Copied {from} to {to}"))
}

pub async fn mkdir(path: &str, workspace: &str) -> Result<String> {
    #[cfg(target_os = "linux")]
    secure_beneath_check(path, workspace)?;
    let socket = file_socket_path(workspace);
    if socket.exists() {
        call_file_service(&socket, "mkdir", path, None).await?;
        return Ok(format!("Created directory: {path}"));
    }
    let full_path = resolve_write_path(path, workspace)?;
    tokio::fs::create_dir_all(&full_path).await?;
    Ok(format!("Created directory: {path}"))
}

pub async fn extract_pdf_text(path: &str, workspace: &str) -> Result<String> {
    let full_path = resolve_read_path(path, workspace)?;
    let bytes = tokio::fs::read(&full_path).await?;
    let text = pdf_extract::extract_text_from_mem(&bytes)
        .map_err(|e| RuntimeError::InvalidPath(format!("PDF extract failed: {e}")))?;
    Ok(text)
}
