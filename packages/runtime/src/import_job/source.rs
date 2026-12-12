use super::*;

/// 只读判断 `<entry>/.git` 的形态：目录 ⇒ repo，文件 ⇒ worktree，缺失/不可读 ⇒ null。
///
/// 失败（权限不足、符号链接目标不可解析等）一律降级为「不是 git 仓」并记 debug 日志，
/// 绝不让整次目录列举失败；也不执行任何 git 命令，只读文件系统元数据。
pub(crate) fn detect_source_git_kind(entry_path: &Path) -> (bool, Option<SourceGitKind>) {
    let git_marker = entry_path.join(".git");
    let metadata = match fs::symlink_metadata(&git_marker) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return (false, None),
        Err(error) => {
            tracing::debug!(
                path = %entry_path.display(),
                %error,
                "source directory git probe failed; reporting null"
            );
            return (false, None);
        }
    };
    let file_type = metadata.file_type();
    if file_type.is_dir() {
        return (true, Some(SourceGitKind::Repo));
    }
    if file_type.is_file() {
        return (true, Some(SourceGitKind::Worktree));
    }
    if file_type.is_symlink() {
        // 符号链接不跟随失败不影响列举；只有能跟到实体且是目录/文件时才算 git 标记。
        return match fs::metadata(&git_marker) {
            Ok(target) if target.is_dir() => (true, Some(SourceGitKind::Repo)),
            Ok(target) if target.is_file() => (true, Some(SourceGitKind::Worktree)),
            Ok(_) => (false, None),
            Err(error) => {
                tracing::debug!(
                    path = %entry_path.display(),
                    %error,
                    "source directory git symlink probe failed; reporting null"
                );
                (false, None)
            }
        };
    }
    (false, None)
}

pub fn list_source_directory(path: &str) -> Result<Vec<SourceDirectoryEntry>, String> {
    let directory = canonical_source(path)?;
    if !directory.is_dir() {
        return Err("source path is not a directory".to_string());
    }
    let mut entries = Vec::new();
    for entry in fs::read_dir(&directory)
        .map_err(|error| format!("source directory cannot be listed: {error}"))?
    {
        let entry = entry.map_err(|error| error.to_string())?;
        let metadata = entry.metadata().map_err(|error| error.to_string())?;
        let file_type = if metadata.is_dir() {
            "directory"
        } else if metadata.is_file() {
            "file"
        } else {
            "other"
        };
        let (git_repo, git_kind) = if metadata.is_dir() {
            detect_source_git_kind(entry.path().as_path())
        } else {
            (false, None)
        };
        entries.push(SourceDirectoryEntry {
            name: entry.file_name().to_string_lossy().into_owned(),
            kind: file_type.to_string(),
            readable: metadata.permissions().readonly() || fs::File::open(entry.path()).is_ok(),
            size: metadata.len(),
            git_repo,
            git_kind,
        });
    }
    entries.sort_by(|left, right| left.kind.cmp(&right.kind).then(left.name.cmp(&right.name)));
    Ok(entries)
}

pub(crate) fn canonical_source(path: &str) -> Result<PathBuf, String> {
    if path.contains('\0') || path.starts_with(r"\\.\") || path.starts_with("//./") {
        return Err("source path uses an unsupported device namespace".to_string());
    }
    let metadata = fs::symlink_metadata(path)
        .map_err(|error| format!("source path is not readable: {error}"))?;
    if metadata.file_type().is_symlink() {
        return Err("source path must not be a symlink or reparse link".to_string());
    }
    fs::canonicalize(path).map_err(|error| format!("source path is not readable: {error}"))
}

pub(crate) fn is_runtime_managed_entry(name: &str) -> bool {
    matches!(
        name,
        ".xihe-sentinel"
            | ".xihe-container-runtime.log"
            | ".xihe-container-runtime.pid"
            | "logs"
            | "AGENTS.md"
    )
}
