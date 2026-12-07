use std::path::{Component, Path, PathBuf};

use chrono::{DateTime, Utc};
use globset::Glob;
use ignore::Walk;
use ignore::WalkBuilder;
use notify::Watcher;
use regex::Regex;
use rmcp::schemars;
use serde::{Deserialize, Serialize};
#[cfg(unix)]
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
#[cfg(unix)]
use tokio::net::UnixStream;
use walkdir::WalkDir;

// PDF text extraction
use pdf_extract;

// Base64 encoding for binary files
use base64::Engine;

use crate::error::{Result, RuntimeError};

#[cfg(target_os = "linux")]
use rustix::fs as rustix_fs;

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileInfo {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_symlink: bool,
    pub size: u64,
    pub modified: String,
    pub created: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct MatchResult {
    pub file: String,
    pub line: usize,
    pub column: usize,
    pub content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileEvent {
    pub kind: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct DirectoryListing {
    pub entries: Vec<FileInfo>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct GlobResults {
    pub matches: Vec<String>,
}
/// task-77: one hit of a filename search. `isDir` is carried because users
/// search by name and a matching directory is a legitimate result.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchItem {
    pub path: String,
    pub name: String,
    #[serde(rename = "isDir")]
    pub is_dir: bool,
}

/// task-77: which ignore rule pruned part of the tree and where it came from.
/// A bare `ignoredSkipped` count is unactionable: the user learns that files
/// were skipped but not WHICH declaration skipped them.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchIgnoredRule {
    pub pattern: String,
    pub source: String,
}

/// task-77: one-shot filename search result.
///
/// `truncated` means the hit limit was reached and `items` is a PREFIX, never
/// a silently shortened complete answer. `ignoredSkipped` / `ignoredRules`
/// explain the ignore surface (a file that exists but is not found).
/// `scannedFiles` / `elapsedMs` report the work actually done so a fast
/// truncated answer is not mistaken for a full scan.
#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileSearchResult {
    pub items: Vec<FileSearchItem>,
    pub truncated: bool,
    #[serde(rename = "ignoredSkipped")]
    pub ignored_skipped: usize,
    #[serde(rename = "ignoredRules")]
    pub ignored_rules: Vec<FileSearchIgnoredRule>,
    #[serde(rename = "scannedFiles")]
    pub scanned_files: usize,
    #[serde(rename = "elapsedMs")]
    pub elapsed_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct GrepResults {
    pub matches: Vec<MatchResult>,
}

#[derive(Debug, Clone, Serialize, Deserialize, schemars::JsonSchema)]
pub struct FileEventList {
    pub events: Vec<FileEvent>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PatchResult {
    pub changed: Vec<String>,
    pub diff: String,
    pub new_hashes: std::collections::HashMap<String, String>,
}

/// Shared safe-coding-loop patch core used by Docker and the MXC file worker.
pub async fn apply_patch_at(workspace: &str, patches: &[serde_json::Value]) -> Result<PatchResult> {
    const DIFF_LIMIT: usize = 256 * 1024;
    if patches.is_empty() {
        return Err(RuntimeError::InvalidPath("empty patches array".into()));
    }
    let mut prepared = Vec::with_capacity(patches.len());
    let mut seen = std::collections::HashSet::new();
    for patch in patches {
        let relative = patch
            .get("path")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| RuntimeError::InvalidPath("missing path in patch".into()))?;
        let expected = patch
            .get("expectedHash")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| RuntimeError::InvalidPath("missing expectedHash in patch".into()))?;
        if !seen.insert(relative.to_string()) {
            return Err(RuntimeError::InvalidPath("duplicate patch path".into()));
        }
        let absolute = resolve_write_path(relative, workspace)?;
        let original_exists = absolute.exists();
        let original = if original_exists {
            tokio::fs::read_to_string(&absolute).await?
        } else {
            String::new()
        };
        if (original_exists && sha256_text(&original) != expected)
            || (!original_exists && !expected.is_empty())
        {
            return Err(RuntimeError::InvalidPath("patch hash mismatch".into()));
        }
        let hunks = patch
            .get("hunks")
            .and_then(serde_json::Value::as_array)
            .ok_or_else(|| RuntimeError::InvalidPath("missing hunks in patch".into()))?;
        let mut content = original.clone();
        for hunk in hunks {
            let before = hunk
                .get("before")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("");
            let after = hunk
                .get("after")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("");
            if before.is_empty() && content.is_empty() {
                content = after.to_string();
            } else if let Some(index) = content.find(before) {
                content.replace_range(index..index + before.len(), after);
            } else {
                return Err(RuntimeError::InvalidPath("patch hunk not found".into()));
            }
        }
        prepared.push((
            relative.to_string(),
            absolute,
            original_exists,
            original,
            content,
        ));
    }
    let mut applied = Vec::new();
    for (index, (_, absolute, _, _, content)) in prepared.iter().enumerate() {
        let result = async {
            if let Some(parent) = absolute.parent() {
                tokio::fs::create_dir_all(parent).await?;
            }
            tokio::fs::write(absolute, content).await
        }
        .await;
        if let Err(error) = result {
            let mut rollback_indices = applied.clone();
            rollback_indices.push(index);
            let mut rollback_errors = Vec::new();
            for applied_index in rollback_indices.iter().rev() {
                let (_, previous, existed, original, _) = &prepared[*applied_index];
                if *existed {
                    if let Err(rollback_error) = tokio::fs::write(previous, original).await {
                        rollback_errors.push(rollback_error.to_string());
                    }
                } else {
                    if let Err(rollback_error) = tokio::fs::remove_file(previous).await {
                        rollback_errors.push(rollback_error.to_string());
                    }
                }
            }
            if !rollback_errors.is_empty() {
                return Err(RuntimeError::PartialRollbackFailed {
                    detail: rollback_errors.join("; "),
                });
            }
            return Err(RuntimeError::Io(error));
        }
        applied.push(index);
    }
    let changed = prepared
        .iter()
        .map(|(path, _, _, _, _)| path.clone())
        .collect();
    let new_hashes = prepared
        .iter()
        .map(|(path, _, _, _, content)| (path.clone(), sha256_text(content)))
        .collect();
    let mut diff = String::new();
    for (path, _, _, _, content) in &prepared {
        diff.push_str(&format!("--- a/{path}\n+++ b/{path}\n"));
        for line in content.lines() {
            if diff.len() + line.len() + 2 > DIFF_LIMIT {
                diff.push_str("[diff truncated]\n");
                break;
            }
            diff.push('+');
            diff.push_str(line);
            diff.push('\n');
        }
    }
    Ok(PatchResult {
        changed,
        diff,
        new_hashes,
    })
}

fn sha256_text(value: &str) -> String {
    crate::checkpoint_store::sha256_hex_bytes(value)
}

/// Stage 1: Lexical validation — no filesystem access.
/// Rejects absolute paths, resolves `.` and `..` lexically,
/// and ensures the normalized path stays within the workspace root.
fn lexically_safe(path: &str, workspace: &Path) -> Result<PathBuf> {
    if Path::new(path).is_absolute() {
        return Err(RuntimeError::PathTraversal {
            path: path.to_string(),
        });
    }

    let joined = workspace.join(path);

    let normalized: PathBuf = joined.components().fold(PathBuf::new(), |mut acc, c| {
        match c {
            Component::ParentDir => {
                acc.pop();
            }
            Component::CurDir => {}
            other => acc.push(other.as_os_str()),
        }
        acc
    });

    if !normalized.starts_with(workspace) {
        return Err(RuntimeError::PathTraversal {
            path: path.to_string(),
        });
    }

    Ok(normalized)
}

/// task-544: the file-worker identifies itself through its argv, not through an
/// environment marker. The marker had to be injected into the MXC policy, which
/// was what made every file operation carry the Runtime's environment.
fn running_as_file_worker() -> bool {
    std::env::args().any(|argument| argument == "--file-worker")
}

/// Stage 2: Filesystem validation — canonicalize resolves symlinks,
/// then check the real path still lies within the workspace root.
fn resolve_canonical(path: &Path, workspace: &Path) -> Result<PathBuf> {
    if running_as_file_worker() {
        // The outer Runtime has already performed path preflight and assembled
        // the MXC filesystem policy. The data-plane worker must not resolve
        // host ancestors or discover paths outside its authorized root.
        return Ok(path.to_path_buf());
    }
    let canonical = match path.canonicalize() {
        Ok(canonical) => canonical,
        // PLAN-0427 T1.1: ENOENT is absence, not a traversal. Classifying the
        // missing file (or missing parent) as FileNotFound lets REST answer
        // `200 {found:false}` and keeps ELOOP/EACCES/other canonicalize
        // failures as PathTraversal (403). Security boundaries (lexical,
        // in-bounds, openat2) are unchanged.
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            return Err(RuntimeError::FileNotFound(
                path.to_string_lossy().to_string(),
            ));
        }
        Err(_) => {
            return Err(RuntimeError::PathTraversal {
                path: path.to_string_lossy().to_string(),
            });
        }
    };

    let ws_canonical = match workspace.canonicalize() {
        Ok(canonical) => canonical,
        Err(_) => {
            return Err(RuntimeError::WorkspaceNotFound(
                workspace.to_string_lossy().to_string(),
            ));
        }
    };

    if !windows_path_within(&canonical, &ws_canonical) {
        return Err(RuntimeError::SymlinkEscape {
            path: path.to_string_lossy().to_string(),
            resolved: canonical.to_string_lossy().to_string(),
        });
    }

    Ok(canonical)
}

fn windows_path_within(path: &Path, root: &Path) -> bool {
    #[cfg(windows)]
    {
        let normalize = |value: &Path| {
            value
                .to_string_lossy()
                .replace('\\', "/")
                .trim_start_matches("//?/")
                .trim_end_matches('/')
                .to_ascii_lowercase()
        };
        let path = normalize(path);
        let root = normalize(root);
        path == root || path.starts_with(&(root + "/"))
    }
    #[cfg(not(windows))]
    {
        path.starts_with(root)
    }
}

/// PLAN-0639 D39-5 (先定根、再解析): the declared root selected for one path
/// operation. `host_path` is the declared root's host path and becomes the
/// resolution boundary for both validation stages.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RootBoundary {
    /// Selected declared root id. Root routing is always explicit.
    pub root_id: String,
    /// Host path of the selected root — pass this as the `workspace` argument
    /// of `resolve_read_path_for_root` / `resolve_write_path_for_root`.
    pub host_path: PathBuf,
}

/// PLAN-0639 D39-5 先定根: select the declared root boundary for a path op.
///
/// * `roots` — the declared `(root_id, host_path)` set. Order is not authority.
/// * `root_id` — the declared root with that id; its hostPath becomes the
///   boundary. Unknown ids, blank ids, and empty/relative hostPaths all fail
///   closed (`InvalidPath`).
///
/// D39-5: a relative path declared in root A must never resolve into root B —
/// the returned boundary is the single source of truth handed to the
/// two-stage resolution.
pub fn select_root_boundary(roots: &[(String, String)], root_id: &str) -> Result<RootBoundary> {
    if root_id.trim().is_empty() {
        return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
    }
    if root_id != root_id.trim()
        || root_id.contains('/')
        || root_id.contains('\\')
        || root_id.contains("..")
    {
        return Err(RuntimeError::InvalidPath(
            "rootId must be an opaque root identifier".into(),
        ));
    }
    let (_, host_path) = roots
        .iter()
        .find(|(id, _)| id == root_id)
        .ok_or_else(|| RuntimeError::InvalidPath(format!("unknown rootId {root_id:?}")))?;
    if host_path.trim().is_empty() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} has an empty hostPath"
        )));
    }
    let raw = Path::new(host_path.trim());
    let text = raw.to_string_lossy().replace('\\', "/");
    if text.starts_with("//") || text.split('/').any(|part| part == "..") {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} hostPath is ambiguous: {host_path:?}"
        )));
    }
    let path = PathBuf::from(host_path.trim());
    if !path.is_absolute() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} hostPath is not absolute: {host_path:?}"
        )));
    }
    let canonical = path.canonicalize().map_err(|_| {
        RuntimeError::WorkspaceNotFound(format!(
            "declared root {root_id:?} is unavailable: {host_path:?}"
        ))
    })?;
    if !canonical.is_dir() {
        return Err(RuntimeError::InvalidPath(format!(
            "declared root {root_id:?} is not a directory: {host_path:?}"
        )));
    }
    Ok(RootBoundary {
        root_id: root_id.to_string(),
        host_path: canonical,
    })
}

/// PLAN-0639 D39-5: reject malformed root ids before resolution (fail closed).
fn reject_malformed_root_id(root_id: &str) -> Result<()> {
    if root_id.trim().is_empty() {
        return Err(RuntimeError::InvalidPath("ROOT_ID_REQUIRED".into()));
    }
    if root_id != root_id.trim()
        || root_id.contains('/')
        || root_id.contains('\\')
        || root_id.contains("..")
    {
        return Err(RuntimeError::InvalidPath(
            "rootId must be an opaque root identifier".into(),
        ));
    }
    Ok(())
}

/// Resolve a path for read operations.
/// Two-stage check: lexical ⇒ filesystem (canonicalize).
pub fn resolve_read_path(path: &str, workspace: &str) -> Result<PathBuf> {
    let ws = Path::new(workspace);
    let normalized = lexically_safe(path, ws)?;
    resolve_canonical(&normalized, ws)
}

/// PLAN-0639 D39-5 (先定根、再解析): resolve a read path against the DECLARED
/// ROOT boundary. `workspace` must be the declared root's host path (see
/// [`select_root_boundary`]). The two-stage validation is unchanged; the
/// boundary root is always the explicitly selected declaration. `root_id` is
/// validated (blank ids fail closed) and carried as the attribution.
pub fn resolve_read_path_for_root(path: &str, workspace: &str, root_id: &str) -> Result<PathBuf> {
    reject_malformed_root_id(root_id)?;
    let ws = Path::new(workspace);
    let normalized = lexically_safe(path, ws)?;
    resolve_canonical(&normalized, ws)
}

/// Resolve a path for write operations.
/// Since the target file may not exist yet, we canonicalize the first existing
/// ancestor directory instead, then re-check the ancestor lies within workspace.
pub fn resolve_write_path(path: &str, workspace: &str) -> Result<PathBuf> {
    let ws = Path::new(workspace);
    let target = lexically_safe(path, ws)?;
    let mut ancestor = target
        .parent()
        .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    while !ancestor.exists() {
        ancestor = ancestor
            .parent()
            .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    }
    resolve_canonical(ancestor, ws)?;
    Ok(target)
}

/// PLAN-0639 D39-5 (先定根、再解析): write-side variant of
/// [`resolve_read_path_for_root`] — same declared-root boundary semantics.
pub fn resolve_write_path_for_root(path: &str, workspace: &str, root_id: &str) -> Result<PathBuf> {
    reject_malformed_root_id(root_id)?;
    let ws = Path::new(workspace);
    let target = lexically_safe(path, ws)?;

    let mut ancestor = target
        .parent()
        .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    while !ancestor.exists() {
        ancestor = ancestor
            .parent()
            .ok_or_else(|| RuntimeError::InvalidPath("no parent".into()))?;
    }

    resolve_canonical(ancestor, ws)?;
    Ok(target)
}

#[cfg(target_os = "linux")]
#[allow(dead_code)]
fn secure_beneath_check(path: &str, workspace: &str) -> Result<()> {
    use std::os::unix::io::AsFd;
    // Lexical already done by caller; now use openat2 to verify no symlink escape
    let ws_file = std::fs::File::open(workspace).map_err(|e| RuntimeError::Io(e))?;
    let ws_fd = ws_file.as_fd();
    // Relative path inside workspace (strip leading / if any, lexical already ensures no absolute)
    let rel = Path::new(path);
    // Try to open with RESOLVE_BENEATH | RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS | RESOLVE_NO_XDEV
    let flags = rustix_fs::OFlags::empty();
    let mode = rustix_fs::Mode::empty();
    let resolve = rustix_fs::ResolveFlags::BENEATH
        | rustix_fs::ResolveFlags::NO_SYMLINKS
        | rustix_fs::ResolveFlags::NO_MAGICLINKS;
    match rustix_fs::openat2(ws_fd, rel, flags, mode, resolve) {
        Ok(_) => Ok(()),
        Err(e) => {
            if e == rustix::io::Errno::NOSYS || e == rustix::io::Errno::INVAL {
                return Err(RuntimeError::InvalidPath(format!(
                    "openat2 not supported: {e} – blocked"
                )));
            }
            // If file doesn't exist, we check parent instead
            if e == rustix::io::Errno::NOENT {
                if let Some(parent) = rel.parent() {
                    if parent.as_os_str().is_empty() {
                        return Ok(());
                    }
                    return secure_beneath_check(parent.to_str().unwrap_or("."), workspace);
                }
                return Ok(());
            }
            // Symlink escape or outside -> map to SymlinkEscape
            Err(RuntimeError::SymlinkEscape {
                path: path.to_string(),
                resolved: format!("openat2 blocked: {e}"),
            })
        }
    }
}

#[cfg(target_os = "linux")]
#[allow(dead_code)]
fn secure_write_beneath(path: &str, workspace: &str) -> Result<PathBuf> {
    let target = lexically_safe(path, Path::new(workspace))?;
    // Verify parent/target stays beneath via openat2
    secure_beneath_check(path, workspace)?;
    // Also verify existing target if exists is not symlink outside
    if target.exists() {
        // Check via openat2 again with NO_SYMLINKS should fail if symlink
        secure_beneath_check(path, workspace)?;
    }
    Ok(target)
}

#[cfg(not(target_os = "linux"))]
#[allow(dead_code)]
fn secure_write_beneath(path: &str, workspace: &str) -> Result<PathBuf> {
    // Fallback to lexical + canonical ancestor check on non-linux (should not happen in container)
    resolve_write_path(path, workspace)
}

pub fn strip_workspace<'a>(full_path: &'a Path, workspace: &str) -> &'a Path {
    if let Ok(relative) = full_path.strip_prefix(workspace) {
        return relative;
    }

    // Windows canonicalize() uses the extended \\?\ prefix. Compare against
    // a canonical workspace as well so callers still receive relative paths.
    #[cfg(windows)]
    if let Ok(canonical_workspace) = Path::new(workspace).canonicalize()
        && let Ok(relative) = full_path.strip_prefix(canonical_workspace)
    {
        return relative;
    }

    full_path
}

fn to_rfc3339(time: std::time::SystemTime) -> String {
    let dt: DateTime<Utc> = time.into();
    dt.to_rfc3339()
}

/// Check if the container file service socket exists for this workspace.
fn file_socket_path(workspace: &str) -> PathBuf {
    Path::new(workspace).join(".xihe-file.sock")
}

/// Send a line-based request to the container file service via Unix socket.
/// Protocol: first line = action, second line = path, optional third line = content.
/// Response: first line = "ok" or "error", remaining lines = payload.
#[cfg(unix)]
async fn call_file_service(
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
async fn call_file_service(
    _socket_path: &Path,
    _action: &str,
    _path: &str,
    _content: Option<&str>,
) -> Result<Vec<String>> {
    Err(RuntimeError::InvalidPath(
        "file service Unix socket is unavailable on this platform".into(),
    ))
}

mod ops;
mod search;

/// notify 9 changed `Config` from "all events" to an explicit `EventKindMask`.
/// Pin the mask to exactly what notify v8 reported: create / remove / all modify
/// plus open and close-after-write access events. Without this, a future default
/// change could silently drop create/remove events (task-1294).
pub fn watch_event_config() -> notify::Config {
    notify::Config::default().with_event_kinds(
        notify::EventKindMask::CORE
            | notify::EventKindMask::ACCESS_OPEN
            | notify::EventKindMask::ACCESS_CLOSE,
    )
}

// task-1269: implementation moved into the submodules above (pure split, verbatim move).
// Re-export the same names so every `crate::fs::*` call site stays untouched.
pub use ops::{
    EditFileRequest, EditFileResult, ReadFileRangeRequest, ReadFileRangeResult, copy_file,
    delete_directory, delete_file, edit_file, extract_pdf_text, mkdir, move_file, read_file,
    read_file_range, write_file, write_file_binary,
};
pub use search::{
    get_file_info, glob_files, grep_files, list_directory, search_files, watch_directory,
};

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    include!("fs/tests_paths.rs");
    include!("fs/tests_search.rs");
    include!("fs/tests_ops.rs");
    include!("fs/tests_io.rs");

    #[test]
    fn watch_event_config_matches_notify_v8_event_set() {
        let expected = notify::EventKindMask::CORE
            | notify::EventKindMask::ACCESS_OPEN
            | notify::EventKindMask::ACCESS_CLOSE;
        assert_eq!(
            watch_event_config().event_kinds(),
            expected,
            "watch_event_config must keep the v8 event set (create/remove/modify + open/close-write)"
        );
    }

    #[test]
    fn watch_directory_reports_create_modify_remove_event_kinds() {
        let dir = tempfile::tempdir().expect("temp dir");
        let root = dir.path().to_path_buf();
        let writer_root = root.clone();
        let writer = std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(400));
            let probe = writer_root.join("kinds-probe.txt");
            std::fs::write(&probe, b"one").expect("create probe");
            std::thread::sleep(std::time::Duration::from_millis(250));
            std::fs::OpenOptions::new()
                .append(true)
                .open(&probe)
                .and_then(|mut file| std::io::Write::write_all(&mut file, b"two"))
                .expect("modify probe");
            std::thread::sleep(std::time::Duration::from_millis(250));
            std::fs::remove_file(&probe).expect("remove probe");
        });
        let events =
            watch_directory(".", root.to_str().expect("utf8 root")).expect("watch directory");
        writer.join().expect("writer thread");

        let kinds: Vec<&str> = events.iter().map(|event| event.kind.as_str()).collect();
        eprintln!("watch_directory event kinds: {kinds:?}");
        assert!(
            kinds.iter().any(|kind| kind.starts_with("Create")),
            "no create event in {kinds:?}"
        );
        assert!(
            kinds.iter().any(|kind| kind.starts_with("Modify")),
            "no modify event in {kinds:?}"
        );
        assert!(
            kinds.iter().any(|kind| kind.starts_with("Remove")),
            "no remove event in {kinds:?}"
        );
    }
}
