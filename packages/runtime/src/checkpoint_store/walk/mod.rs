//! Workspace walker for checkpoint capture (`FORMAT.md` §2/§4).
//!
//! The walker is intentionally separate from the shadow-git capture:
//! capture consumes `WalkEntry` values and later hashes them into store blobs.
//! It reproduces the frozen exclusion semantics (`STATIC_EXCLUDE_PATTERNS` plus
//! in-tree `.gitignore`, including negation), never descends into `.git` or a
//! directory reparse point/junction, and reports per-path failures instead of
//! silently returning a partial list.

pub(crate) use std::ffi::OsStr;
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::sync::{Arc, Mutex};

pub(crate) use ignore::WalkBuilder;
pub(crate) use ignore::gitignore::{Gitignore, GitignoreBuilder};
pub(crate) use serde::Serialize;

pub(crate) use super::blob::MAX_BLOB_RAW_BYTES;
pub(crate) use super::manifest::FileMode;
mod helpers;
mod types;
mod walk_impl;
pub use helpers::*;
pub use types::*;
pub(crate) use walk_impl::*;

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    fn write_file(root: &Path, relative: &str, content: &[u8]) {
        let path = root.join(relative);
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).expect("fixture parent");
        }
        let mut file = fs::File::create(path).expect("fixture file");
        file.write_all(content).expect("fixture content");
    }

    #[test]
    fn walker_uses_the_frozen_static_excludes() {
        let expected: &[&str] = &[
            "*.pem",
            "*.key",
            "*.p12",
            ".npmrc",
            ".netrc",
            "id_rsa*",
            ".env",
            ".xihe-sentinel",
            ".xihe-probe-writable",
            ".xihe-container-runtime.log",
            ".xihe-container-runtime.pid",
            ".xihe-bridge-*.pid",
            ".xihe-shadow/",
            ".xihe-store/",
            ".xhs-restore-inprogress",
            ".xhs-restore-trash/",
        ];
        // Every root uses the same safety table; build output belongs to that
        // root's .gitignore instead of a hidden primary-root noise profile.
        let mut expected = expected.to_vec();
        expected.sort_unstable();
        let mut actual: Vec<&str> = crate::checkpoint::ExcludeProfile::AllRoots
            .patterns()
            .collect();
        actual.sort_unstable();
        assert_eq!(actual, expected);
    }

    #[test]
    fn walk_applies_gitignore_negation_and_static_patterns() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        write_file(root, ".gitignore", b"*.log\n!keep.log\nnode_modules/\n");
        write_file(root, "keep.log", b"keep");
        write_file(root, "drop.log", b"drop");
        write_file(root, "src/main.rs", b"fn main() {}");
        write_file(root, ".env", b"SECRET=1");
        write_file(root, "secret.pem", b"pem");
        write_file(root, "node_modules/pkg/index.js", b"x");
        write_file(root, ".xihe-shadow/x", b"x");

        let outcome = walk_workspace(root).expect("walk");
        let paths: Vec<_> = outcome
            .entries
            .iter()
            .map(|entry| entry.path.as_str())
            .collect();
        assert_eq!(paths, vec![".gitignore", "keep.log", "src/main.rs"]);
        assert!(outcome.issues.is_empty(), "{:?}", outcome.issues);
    }

    #[test]
    fn walk_skips_git_and_reports_oversized_file() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        write_file(root, "normal.txt", b"ok");
        write_file(root, ".git/HEAD", b"ref");
        let sparse = root.join("huge.bin");
        let file = fs::File::create(&sparse).expect("sparse file");
        file.set_len(MAX_BLOB_RAW_BYTES + 1).expect("set_len");

        let outcome = walk_workspace(root).expect("walk");
        assert!(
            outcome
                .entries
                .iter()
                .all(|entry| entry.path != "huge.bin" && !entry.path.starts_with(".git/"))
        );
        assert!(outcome.issues.iter().any(|issue| {
            issue.kind == WalkIssueKind::TooLarge && issue.path.as_deref() == Some("huge.bin")
        }));
    }

    #[cfg(windows)]
    fn extended(path: &Path) -> PathBuf {
        let text = path.to_string_lossy();
        if text.starts_with(r"\\?\") {
            path.to_path_buf()
        } else {
            PathBuf::from(format!(r"\\?\{text}"))
        }
    }

    #[cfg(windows)]
    #[test]
    fn walk_handles_long_paths_and_trailing_dot_space_names() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = extended(dir.path());
        let mut deep = root.clone();
        for index in 0..8 {
            deep.push(format!("segment-{index:02}-{}", "x".repeat(20)));
        }
        fs::create_dir_all(&deep).expect("long dirs");
        fs::write(deep.join("deep.txt"), b"deep").expect("deep file");
        assert!(deep.as_os_str().len() > 260);

        let dotted = root.join("foo.");
        let spaced = root.join("bar ");
        fs::create_dir_all(&dotted).expect("dot dir");
        fs::create_dir_all(&spaced).expect("space dir");
        fs::write(dotted.join("a.txt"), b"a").expect("dot file");
        fs::write(spaced.join("b.txt"), b"b").expect("space file");

        let outcome = walk_workspace(&root).expect("walk");
        let paths: Vec<_> = outcome
            .entries
            .iter()
            .map(|entry| entry.path.as_str())
            .collect();
        assert!(
            paths
                .iter()
                .any(|path| path.ends_with("/deep.txt") && path.len() > 260),
            "long path missing: {paths:?}"
        );
        assert!(
            paths.contains(&"foo./a.txt"),
            "trailing-dot dir missing: {paths:?}"
        );
        assert!(
            paths.contains(&"bar /b.txt"),
            "trailing-space dir missing: {paths:?}"
        );
    }

    #[cfg(windows)]
    #[test]
    fn walk_records_junction_without_following_it() {
        use std::process::Command;

        let dir = tempfile::tempdir().expect("tempdir");
        let root = extended(dir.path());
        let real = root.join("real");
        fs::create_dir_all(&real).expect("real dir");
        fs::write(real.join("file.txt"), b"x").expect("real file");
        let junction = root.join("link");
        let status = Command::new("cmd")
            .args(["/C", "mklink", "/J"])
            .arg(&junction)
            .arg(&real)
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();
        if status.map(|status| !status.success()).unwrap_or(true) {
            eprintln!("SKIP: cannot create junction (no privilege or cmd unavailable)");
            return;
        }
        let loop_link = root.join("loop");
        let _ = Command::new("cmd")
            .args(["/C", "mklink", "/J"])
            .arg(&loop_link)
            .arg(&root)
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();

        let outcome = walk_workspace(&root).expect("walk");
        let junction_entry = outcome
            .entries
            .iter()
            .find(|entry| entry.path == "link")
            .expect("junction entry recorded");
        assert_eq!(junction_entry.kind, WalkEntryKind::Symlink);
        assert_eq!(junction_entry.mode, FileMode::Symlink);
        assert!(junction_entry.symlink_target.is_some());
        assert!(
            outcome
                .entries
                .iter()
                .any(|entry| entry.path == "real/file.txt")
        );
        assert!(
            outcome
                .entries
                .iter()
                .all(|entry| !entry.path.starts_with("link/")),
            "junction must not be followed"
        );
        if outcome.entries.iter().any(|entry| entry.path == "loop") {
            assert!(
                outcome
                    .entries
                    .iter()
                    .all(|entry| !entry.path.starts_with("loop/")),
                "junction to root must not recurse"
            );
        }
    }

    #[cfg(unix)]
    #[test]
    fn walk_reports_permission_denied_directory() {
        use std::os::unix::fs::PermissionsExt;

        struct Restore(PathBuf);
        impl Drop for Restore {
            fn drop(&mut self) {
                let _ = fs::set_permissions(&self.0, fs::Permissions::from_mode(0o755));
            }
        }

        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let denied = root.join("denied");
        fs::create_dir_all(&denied).expect("denied dir");
        fs::write(denied.join("hidden.txt"), b"x").expect("hidden file");
        fs::set_permissions(&denied, fs::Permissions::from_mode(0o000)).expect("chmod");
        let _restore = Restore(denied.clone());

        let outcome = walk_workspace(root).expect("walk");
        assert!(outcome.issues.iter().any(|issue| {
            issue.kind == WalkIssueKind::PermissionDenied
                && issue
                    .path
                    .as_deref()
                    .is_some_and(|path| path.contains("denied"))
        }));
    }

    #[test]
    fn io_error_classification_is_identifiable() {
        let permission = std::io::Error::from(std::io::ErrorKind::PermissionDenied);
        let issue = issue_for_io(Some(Path::new("secret")), &permission);
        assert_eq!(issue.kind, WalkIssueKind::PermissionDenied);

        let vanished = std::io::Error::from(std::io::ErrorKind::NotFound);
        let issue = issue_for_io(Some(Path::new("gone")), &vanished);
        assert_eq!(issue.kind, WalkIssueKind::Vanished);
        assert_eq!(issue.path.as_deref(), Some("gone"));
    }

    #[test]
    fn walker_classifies_a_vanished_entry_from_the_walk_error() {
        let error = ignore::Error::WithPath {
            path: PathBuf::from("gone.txt"),
            err: Box::new(ignore::Error::Io(std::io::Error::from(
                std::io::ErrorKind::NotFound,
            ))),
        };
        let issue = ignore_error_issue(&error, Path::new(""));
        assert_eq!(issue.kind, WalkIssueKind::Vanished);
        assert_eq!(issue.path.as_deref(), Some("gone.txt"));
    }

    #[test]
    fn walk_reports_vanished_entry_when_file_disappears_mid_walk() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        write_file(root, "000-marker.txt", b"marker");
        write_file(root, "zzz-victim.txt", b"victim");
        let victim = root.join("zzz-victim.txt");

        let outcome = walk_workspace_with_hook(root, move |path| {
            if path.file_name() == Some(OsStr::new("000-marker.txt")) {
                let _ = fs::remove_file(&victim);
            }
        })
        .expect("walk");

        assert!(
            outcome.issues.iter().any(|issue| {
                issue.kind == WalkIssueKind::Vanished
                    && issue.path.as_deref() == Some("zzz-victim.txt")
            }),
            "expected a Vanished issue, got {:?}",
            outcome.issues
        );
    }
}
