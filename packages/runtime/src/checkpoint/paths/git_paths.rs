use super::*;

/// Validate one workspace-relative git pathspec for the read-only git tools.
///
/// The process cwd is the repository work tree, so a pathspec must stay inside
/// it: absolute POSIX/UNC paths, drive-qualified paths, `..` segments (including
/// ones that only appear after normalising `\\` to `/`), NUL bytes and empty
/// segments are rejected before git runs. `.` segments are dropped; a leading
/// `-` is rejected so a path can never be mistaken for an argv option even though
/// paths are passed after `--`.
pub(crate) fn normalize_user_git_path(raw: &str) -> Result<String> {
    fn invalid(raw: &str, detail: &str) -> CheckpointError {
        CheckpointError::InvalidIdentifier {
            kind: "git path",
            value: raw.to_string(),
            detail: detail.to_string(),
        }
    }
    if raw.is_empty() || raw.contains('\0') {
        return Err(invalid(raw, "path must be non-empty and NUL-free"));
    }
    let unified = raw.replace('\\', "/");
    if unified.starts_with('/') {
        return Err(invalid(raw, "absolute and UNC paths are not allowed"));
    }
    let mut segments: Vec<&str> = Vec::new();
    for segment in unified.split('/') {
        match segment {
            "" => return Err(invalid(raw, "empty path segment")),
            "." => continue,
            ".." => return Err(invalid(raw, "parent traversal is not allowed")),
            _ => {}
        }
        let bytes = segment.as_bytes();
        if bytes.len() > 1 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
            return Err(invalid(raw, "drive-qualified paths are not allowed"));
        }
        segments.push(segment);
    }
    if segments.is_empty() {
        return Err(invalid(raw, "path must name an entry inside the workspace"));
    }
    let normalized = segments.join("/");
    if normalized.starts_with('-') || normalized.split('/').any(|segment| segment == "..") {
        return Err(invalid(raw, "path must stay inside the workspace"));
    }
    Ok(normalized)
}

pub(crate) fn normalize_user_git_paths(paths: &[String]) -> Result<Vec<String>> {
    paths
        .iter()
        .map(|path| normalize_user_git_path(path))
        .collect()
}

/// Cap a raw `git diff` patch at [`GIT_DIFF_PATCH_CAP`] without splitting UTF-8.
pub(crate) fn bounded_git_diff_patch(stdout: Vec<u8>) -> WorkspaceGitDiff {
    let patch_bytes = stdout.len() as u64;
    let truncated = stdout.len() > GIT_DIFF_PATCH_CAP;
    let mut patch = String::from_utf8_lossy(&stdout).into_owned();
    if truncated {
        let mut cut = GIT_DIFF_PATCH_CAP.min(patch.len());
        while cut > 0 && !patch.is_char_boundary(cut) {
            cut -= 1;
        }
        patch.truncate(cut);
    }
    WorkspaceGitDiff {
        is_repository: true,
        patch,
        truncated,
        patch_bytes,
    }
}

/// Validate the `limit` window for `git_log`.
pub(crate) fn validate_git_log_limit(limit: usize) -> Result<()> {
    if (1..=GIT_LOG_MAX_LIMIT).contains(&limit) {
        Ok(())
    } else {
        Err(CheckpointError::InvalidIdentifier {
            kind: "git log limit",
            value: limit.to_string(),
            detail: format!("limit must be between 1 and {GIT_LOG_MAX_LIMIT}"),
        })
    }
}

/// Validate a two-dot `A..B` revision range before it reaches git.
///
/// Same strength as a pathspec on the injection face: no NUL, whitespace or
/// control characters, no leading `-` (never an argv option), no `...`, no extra
/// `..`; both sides must be non-empty. Resolution to a commit is verified
/// separately with `rev-parse --verify <rev>^{commit}`.
pub(crate) fn validate_git_log_range(raw: &str) -> Result<(&str, &str)> {
    fn invalid(raw: &str, detail: &str) -> CheckpointError {
        CheckpointError::InvalidIdentifier {
            kind: "git log range",
            value: raw.to_string(),
            detail: detail.to_string(),
        }
    }
    if raw.is_empty() || raw.contains('\0') {
        return Err(invalid(raw, "range must be a non-empty NUL-free A..B"));
    }
    if raw.chars().any(|ch| ch.is_control() || ch.is_whitespace()) {
        return Err(invalid(
            raw,
            "range must not contain whitespace or control characters",
        ));
    }
    if raw.starts_with('-') {
        return Err(invalid(raw, "range must not start with '-'"));
    }
    if raw.contains("...") {
        return Err(invalid(raw, "three-dot ranges are not supported; use A..B"));
    }
    let Some((left, right)) = raw.split_once("..") else {
        return Err(invalid(
            raw,
            "range must be A..B (a single revision is not a range)",
        ));
    };
    if left.is_empty() || right.is_empty() || left.contains("..") || right.contains("..") {
        return Err(invalid(raw, "range must be A..B with both sides non-empty"));
    }
    for side in [left, right] {
        if side.starts_with('-') {
            return Err(invalid(raw, "range sides must not start with '-'"));
        }
    }
    Ok((left, right))
}

/// Parse `git log -z --format=%H%x00%h%x00%an%x00%aI%x00%s` output.
///
/// `-z` separates commits with NUL and the format's `%x00` separates fields with
/// NUL, so the stream is a flat list of five fields per commit. A commit message
/// may legally contain `0x1e`/`0x1f`, so neither may be used as a delimiter; a
/// NUL cannot appear in a commit message or an ident produced by git.
pub(crate) fn parse_git_log_entries(stdout: &[u8]) -> Result<Vec<GitLogEntry>> {
    let text = String::from_utf8_lossy(stdout);
    let text = text.strip_suffix('\0').unwrap_or(&text);
    if text.is_empty() {
        return Ok(Vec::new());
    }
    let fields: Vec<&str> = text.split('\0').collect();
    if !fields.len().is_multiple_of(5) {
        return Err(CheckpointError::GitCommand {
            command: "git log --format".to_string(),
            detail: format!("expected 5 fields per commit, got {}", fields.len()),
        });
    }
    Ok(fields
        .chunks_exact(5)
        .map(|chunk| GitLogEntry {
            hash: chunk[0].to_string(),
            short_hash: chunk[1].to_string(),
            author: sanitize_git_log_field(chunk[2]),
            committed_at: chunk[3].to_string(),
            subject: sanitize_git_log_field(chunk[4]),
        })
        .collect())
}

/// Replace control characters (notably `0x1e`/`0x1f`) in human git fields with a
/// space so a crafted commit message cannot inject record separators downstream.
pub(crate) fn sanitize_git_log_field(value: &str) -> String {
    value
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect()
}

pub(crate) fn normalize_path_for_git(path: &Path) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// Absolute path for a git env value. `checkpoint.rs` runs git with
/// `cwd=Some(work_tree)` for some commands, so a relative `GIT_DIR` would be
/// interpreted against the work tree. Keep the invariant local to the
/// engine so embedders/tests cannot violate it.
pub(crate) fn absolute_for_git(path: &Path) -> String {
    let absolute = if path.is_absolute() {
        path.to_path_buf()
    } else {
        match std::path::absolute(path) {
            Ok(absolute) => absolute,
            Err(_) => path.to_path_buf(),
        }
    };
    normalize_path_for_git(&absolute)
}

pub(crate) fn absolutize_host_root_lossy(path: PathBuf) -> PathBuf {
    if path.is_absolute() {
        return path;
    }
    match std::path::absolute(&path) {
        Ok(absolute) => {
            tracing::warn!(
                raw = %path.display(),
                resolved = %absolute.display(),
                "checkpoint host root is relative; resolved against the process working directory"
            );
            absolute
        }
        Err(_) => path,
    }
}

pub(crate) fn null_device() -> &'static str {
    #[cfg(windows)]
    {
        "NUL"
    }
    #[cfg(not(windows))]
    {
        "/dev/null"
    }
}
