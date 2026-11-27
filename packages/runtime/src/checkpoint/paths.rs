//! Free helpers: identifier and path validation, git output parsers, environment builders.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

/// Validate one workspace-relative git pathspec for the read-only G8 tools.
///
/// The process cwd is the repository work tree, so a pathspec must stay inside
/// it: absolute POSIX/UNC paths, drive-qualified paths, `..` segments (including
/// ones that only appear after normalising `\\` to `/`), NUL bytes and empty
/// segments are rejected before git runs. `.` segments are dropped; a leading
/// `-` is rejected so a path can never be mistaken for an argv option even though
/// paths are passed after `--`.
fn normalize_user_git_path(raw: &str) -> Result<String> {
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

pub(super) fn normalize_user_git_paths(paths: &[String]) -> Result<Vec<String>> {
    paths
        .iter()
        .map(|path| normalize_user_git_path(path))
        .collect()
}

/// Cap a raw `git diff` patch at [`GIT_DIFF_PATCH_CAP`] without splitting UTF-8.
pub(super) fn bounded_git_diff_patch(stdout: Vec<u8>) -> WorkspaceGitDiff {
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

/// Validate the `limit` window for `git_log` (G8, PLAN-0686).
pub(super) fn validate_git_log_limit(limit: usize) -> Result<()> {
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
pub(super) fn validate_git_log_range(raw: &str) -> Result<(&str, &str)> {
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
pub(super) fn parse_git_log_entries(stdout: &[u8]) -> Result<Vec<GitLogEntry>> {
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
fn sanitize_git_log_field(value: &str) -> String {
    value
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect()
}

/// Validate a workspace id against the storage-ref contract (W2 API surface).
pub fn validate_workspace_id(workspace_id: &str) -> Result<()> {
    if storage::is_valid_storage_ref(workspace_id) {
        Ok(())
    } else {
        Err(CheckpointError::InvalidIdentifier {
            kind: "workspace id",
            value: workspace_id.to_string(),
            detail:
                "must match ^[A-Za-z0-9_-]{1,64}$ (same contract as WorkspaceStorage storageRef)"
                    .to_string(),
        })
    }
}

/// Validate a run id as a safe single ref/file component (W2 API surface).
///
/// The reserved C0 capture id `"c0"` (workspace materialization baseline) is a
/// plain 2-character id and passes this validation unchanged.
pub fn validate_run_id(run_id: &str) -> Result<()> {
    let safe = !run_id.is_empty()
        && run_id.len() <= MAX_RUN_ID_LEN
        && !run_id.contains("..")
        && !run_id.starts_with('.')
        && !run_id.ends_with('.')
        && !run_id.ends_with(".lock")
        && run_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.'));
    if safe {
        Ok(())
    } else {
        Err(CheckpointError::InvalidIdentifier {
            kind: "run id",
            value: run_id.to_string(),
            detail: format!("must be a safe single ref component (1..={MAX_RUN_ID_LEN} chars)"),
        })
    }
}

pub(super) fn parse_git_version(output: &str) -> Option<(u32, u32)> {
    let after = output.trim().strip_prefix("git version ")?;
    let numbers: Vec<&str> = after.split_whitespace().next()?.split('.').collect();
    let major = numbers.first()?.parse::<u32>().ok()?;
    let minor = numbers.get(1)?.parse::<u32>().ok()?;
    Some((major, minor))
}

/// Parse `refs/xihe/slices/<epochMs>-<sha1>`; only canonical leaves are accepted.
pub(crate) fn parse_slice_ref(name: &str) -> Option<SliceRef> {
    let leaf = name.strip_prefix(SLICE_REF_PREFIX)?;
    let (epoch, hash) = leaf.split_once('-')?;
    if hash.len() != 40
        || !hash
            .chars()
            .all(|c| c.is_ascii_digit() || matches!(c, 'a'..='f'))
    {
        return None;
    }
    if epoch.is_empty() || !epoch.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let epoch_ms = epoch.parse::<i64>().ok()?;
    Some(SliceRef {
        name: name.to_string(),
        epoch_ms,
        commit: hash.to_string(),
    })
}

pub(super) fn parse_slice_refs(stdout: &[u8]) -> Vec<SliceRef> {
    String::from_utf8_lossy(stdout)
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .filter_map(|line| {
            let parsed = parse_slice_ref(line);
            if parsed.is_none() {
                debug!(refname = line, "unrecognized ref under the slice namespace");
            }
            parsed
        })
        .collect()
}

pub(super) fn parse_name_status_z(bytes: &[u8]) -> Result<Vec<ChangedFile>> {
    let tokens: Vec<String> = bytes
        .split(|byte| *byte == 0)
        .filter(|token| !token.is_empty())
        .map(|token| String::from_utf8_lossy(token).into_owned())
        .collect();
    let mut changed = Vec::new();
    let mut cursor = 0;
    while cursor < tokens.len() {
        let status = tokens[cursor].clone();
        cursor += 1;
        let class = status.chars().next().unwrap_or('?');
        if class == 'R' || class == 'C' {
            let old_path = tokens.get(cursor).cloned();
            let path = tokens.get(cursor + 1).cloned();
            match (old_path, path) {
                (Some(old_path), Some(path)) => {
                    changed.push(ChangedFile {
                        status,
                        path,
                        old_path: Some(old_path),
                    });
                }
                _ => {
                    return Err(CheckpointError::GitCommand {
                        command: "git diff --name-status".to_string(),
                        detail: format!("truncated rename entry in {status:?}"),
                    });
                }
            }
            cursor += 2;
        } else {
            match tokens.get(cursor) {
                Some(path) => changed.push(ChangedFile {
                    status,
                    path: path.clone(),
                    old_path: None,
                }),
                None => {
                    return Err(CheckpointError::GitCommand {
                        command: "git diff --name-status".to_string(),
                        detail: format!("truncated entry in {status:?}"),
                    });
                }
            }
            cursor += 1;
        }
    }
    Ok(changed)
}

/// Parse `git status --porcelain -z --untracked-files=all` output for embedded
/// repository directories.
///
/// With an empty index every work-tree entry is untracked. Git refuses to recurse
/// into a directory that is itself a repository and instead emits ONE record for
/// it — `?? <dir>/` with a trailing slash — exactly the boundary `git add -A`
/// would record as a mode-160000 gitlink. This is the index-free equivalent of
/// [`parse_staged_gitlinks`] used by the nested-repo probe (task-9).
///
/// Records whose path does not end in `/` are ordinary untracked files and are
/// skipped, as are the status letters of non-untracked entries.
pub(super) fn parse_nested_dir_records(bytes: &[u8]) -> Vec<String> {
    let mut paths = Vec::new();
    for field in bytes.split(|byte| *byte == 0) {
        if field.len() < 4 || field[0] != b'?' || field[1] != b'?' || field[2] != b' ' {
            continue;
        }
        let path = &field[3..];
        let Some(trimmed) = path.strip_suffix(b"/") else {
            continue;
        };
        if trimmed.is_empty() {
            continue;
        }
        paths.push(String::from_utf8_lossy(trimmed).into_owned());
    }
    paths
}

/// Parse `git ls-files --stage -z` output for mode 160000 (gitlink) entries.
///
/// Records look like `160000 <oid> 0\t<path>\0`; nested repository directories
/// are recorded as opaque gitlinks whose contents are neither captured nor
/// restorable (PLAN-0338 §1 / PLAN-0361).
pub(super) fn parse_staged_gitlinks(bytes: &[u8]) -> Vec<String> {
    let mut paths = Vec::new();
    for field in bytes.split(|byte| *byte == 0) {
        if field.is_empty() {
            continue;
        }
        let Some(tab) = field.iter().position(|byte| *byte == b'\t') else {
            continue;
        };
        let header = String::from_utf8_lossy(&field[..tab]);
        let mut parts = header.split_whitespace();
        let mode = parts.next().unwrap_or_default();
        if mode == "160000" {
            paths.push(String::from_utf8_lossy(&field[tab + 1..]).into_owned());
        }
    }
    paths
}

/// Parse `git status --porcelain=v1 -z` output into wire entries.
///
/// Records are `XY <path>\0`; rename/copy records (`R`/`C` in either column) carry
/// the original path as the next NUL field, which is consumed but not reported
/// (the wire entry is `{status, path}` only). Malformed trailing fragments are
/// skipped rather than failing the whole status read.
pub(super) fn parse_porcelain_status_z(bytes: &[u8]) -> Vec<GitStatusEntry> {
    let mut entries = Vec::new();
    let mut fields = bytes
        .split(|byte| *byte == 0)
        .filter(|field| !field.is_empty());
    while let Some(field) = fields.next() {
        if field.len() < 3 || field[2] != b' ' {
            continue;
        }
        let status = String::from_utf8_lossy(&field[..2]).into_owned();
        let path = String::from_utf8_lossy(&field[3..]).into_owned();
        let class = |index: usize| status.as_bytes().get(index).copied().map(char::from);
        if matches!(class(0), Some('R' | 'C')) || matches!(class(1), Some('R' | 'C')) {
            let _ = fields.next();
        }
        entries.push(GitStatusEntry { status, path });
    }
    entries
}

/// Commit message of one slice: provenance only, never file contents.
pub(super) fn slice_message(run_id: &str, actor: &str, call_id: &str) -> String {
    format!(
        "slice\n\nrunId: {}\nactor: {}\ncallId: {}\n",
        sanitize_message_field(run_id),
        sanitize_message_field(actor),
        sanitize_message_field(call_id)
    )
}

pub(crate) fn sanitize_message_field(value: &str) -> String {
    let sanitized: String = value
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    sanitized.chars().take(200).collect()
}

pub(crate) fn scratch_index_path(shadow: &Path, token: &str) -> PathBuf {
    shadow.join(format!("index.{token}.capture"))
}

pub(crate) fn scratch_excludes_path(shadow: &Path, token: &str) -> PathBuf {
    shadow.join(format!("exclude.{token}.capture"))
}

pub(super) fn restore_lock_key(workspace_id: &str) -> String {
    // Workspace ids cannot contain `#` (storage-ref contract), so the key is
    // unambiguous and distinct from the capture lock key.
    format!("{workspace_id}#restore")
}

/// gitignore line that matches exactly one workspace-relative path.
pub(crate) fn gitignore_literal(relative: &str) -> String {
    let mut pattern = String::from("/");
    for c in relative.chars() {
        match c {
            '\\' | '*' | '?' | '[' | ']' | '!' | '#' => {
                pattern.push('\\');
                pattern.push(c);
            }
            _ => pattern.push(c),
        }
    }
    pattern
}

pub(super) fn normalize_path_for_git(path: &Path) -> String {
    let raw = path.to_string_lossy();
    let stripped = raw.strip_prefix(r"\\?\").unwrap_or(&raw);
    stripped.replace('\\', "/")
}

/// Absolute path for a git env value. `checkpoint.rs` runs git with
/// `cwd=Some(work_tree)` for some commands, so a relative `GIT_DIR` would be
/// interpreted against the work tree (BL-118). Keep the invariant local to the
/// engine so embedders/tests cannot violate it.
pub(super) fn absolute_for_git(path: &Path) -> String {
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

pub(super) fn absolutize_host_root_lossy(path: PathBuf) -> PathBuf {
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

pub(super) fn null_device() -> &'static str {
    #[cfg(windows)]
    {
        "NUL"
    }
    #[cfg(not(windows))]
    {
        "/dev/null"
    }
}

pub(super) fn platform_env() -> Vec<(String, String)> {
    const KEYS: &[&str] = &[
        "PATH",
        "PATHEXT",
        "SystemRoot",
        "SystemDrive",
        "windir",
        "COMSPEC",
        "TEMP",
        "TMP",
        "HOME",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "LANG",
    ];
    KEYS.iter()
        .filter_map(|key| {
            std::env::var(key)
                .ok()
                .map(|value| (key.to_string(), value))
        })
        .collect()
}

/// Resolve `<workTree>/.git` (directory or `gitdir:` pointer file) for read-only
/// introspection in `git-status` / `git-diff`; `None` when the workspace has no
/// `.git` marker at all.
///
/// Linked worktrees and submodules carry a `.git` *file* whose `gitdir:` line
/// points at the real git directory. A malformed marker is still reported as a
/// repository (the `.git` path itself) so git fails explicitly instead of the
/// workspace silently looking non-Git.
pub(super) async fn resolve_user_git_dir(work_tree: &Path) -> Option<PathBuf> {
    let dot_git = work_tree.join(".git");
    let metadata = tokio::fs::symlink_metadata(&dot_git).await.ok()?;
    if metadata.is_dir() {
        return Some(dot_git);
    }
    if metadata.is_file() {
        let content = tokio::fs::read_to_string(&dot_git).await.ok()?;
        let target = content
            .lines()
            .next()
            .and_then(|line| line.strip_prefix("gitdir:"))
            .map(str::trim)
            .filter(|target| !target.is_empty());
        return Some(match target {
            Some(target) => {
                let path = Path::new(target);
                if path.is_absolute() {
                    path.to_path_buf()
                } else {
                    work_tree.join(path)
                }
            }
            None => dot_git,
        });
    }
    None
}

pub(super) fn wall_clock_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| i64::try_from(duration.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

pub(super) fn rfc3339_ms(epoch_ms: i64) -> String {
    chrono::DateTime::<chrono::Utc>::from_timestamp_millis(epoch_ms)
        .map(|value| value.to_rfc3339_opts(chrono::SecondsFormat::Millis, true))
        .unwrap_or_else(|| format!("epoch-ms:{epoch_ms}"))
}
