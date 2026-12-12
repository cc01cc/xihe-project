use super::*;

/// Validate a workspace id against the storage-ref contract.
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

/// Validate a run id as a safe single ref/file component.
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

pub(crate) fn parse_git_version(output: &str) -> Option<(u32, u32)> {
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

pub(crate) fn parse_slice_refs(stdout: &[u8]) -> Vec<SliceRef> {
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

pub(crate) fn parse_name_status_z(bytes: &[u8]) -> Result<Vec<ChangedFile>> {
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
/// [`parse_staged_gitlinks`] used by the nested-repo probe.
///
/// Records whose path does not end in `/` are ordinary untracked files and are
/// skipped, as are the status letters of non-untracked entries.
pub(crate) fn parse_nested_dir_records(bytes: &[u8]) -> Vec<String> {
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
/// restorable.
pub(crate) fn parse_staged_gitlinks(bytes: &[u8]) -> Vec<String> {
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
pub(crate) fn parse_porcelain_status_z(bytes: &[u8]) -> Vec<GitStatusEntry> {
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
pub(crate) fn slice_message(run_id: &str, actor: &str, call_id: &str) -> String {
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
