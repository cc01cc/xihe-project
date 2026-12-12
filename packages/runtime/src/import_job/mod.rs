pub(crate) use std::collections::HashMap;
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::sync::Arc;
pub(crate) use std::sync::atomic::{AtomicBool, Ordering};

pub(crate) use serde::{Deserialize, Serialize};
pub(crate) use tokio::sync::Mutex;
pub(crate) use uuid::Uuid;
pub(crate) use walkdir::WalkDir;
mod manager;
mod source;
mod types;
pub use manager::*;
pub use source::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;
    use tempfile::tempdir;

    #[tokio::test]
    async fn imports_files_and_applies_excludes() {
        let root = tempdir().unwrap();
        let source = root.path().join("source");
        let target_root = root.path().join("target-root");
        fs::create_dir_all(source.join("src")).unwrap();
        fs::create_dir_all(source.join("node_modules")).unwrap();
        fs::create_dir_all(source.join(".git")).unwrap();
        fs::write(source.join("src/main.ts"), "export const value = 1;\n").unwrap();
        fs::write(source.join("node_modules/ignored.js"), "ignored\n").unwrap();
        fs::write(
            source.join(".git/config"),
            "[core]\n\trepositoryformatversion = 0\n",
        )
        .unwrap();

        let manager = ImportManager::new();
        let started = manager
            .start(
                "ws-1".to_string(),
                target_root.clone(),
                ImportRequest {
                    import_id: None,
                    source_path: source.to_string_lossy().to_string(),
                    exclude_rules: vec!["node_modules".to_string()],
                },
            )
            .await
            .unwrap();
        assert_eq!(started.status, "running");

        let status = tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                let current = manager.get(&started.import_id).await.unwrap();
                if current.status != "running" {
                    break current;
                }
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();

        assert_eq!(status.status, "completed");
        assert!(target_root.join("ws-1/src/main.ts").exists());
        assert!(target_root.join("ws-1/.git/config").exists());
        assert!(!target_root.join("ws-1/node_modules/ignored.js").exists());
        // Three files are scanned; `node_modules` is the only excluded rule, so
        // it is skipped and the remaining two (including `.git/config`, which is
        // imported as-is so the workspace keeps its git history) are copied.
        assert_eq!(status.files_scanned, 3);
        assert_eq!(status.files_skipped, 1);
        assert_eq!(status.files_copied, 2);
        assert!(status.bytes_copied > 0);
        assert!(status.bytes_skipped > 0);
    }

    #[test]
    fn lists_source_directory_entries_without_following_workspace_semantics() {
        let root = tempdir().unwrap();
        fs::create_dir(root.path().join("dir")).unwrap();
        fs::write(root.path().join("file.txt"), "text").unwrap();
        let entries = list_source_directory(root.path().to_str().unwrap()).unwrap();
        assert_eq!(
            entries
                .iter()
                .map(|entry| entry.name.as_str())
                .collect::<Vec<_>>(),
            vec!["dir", "file.txt"]
        );
        assert_eq!(entries[0].kind, "directory");
        assert_eq!(entries[1].kind, "file");
    }

    #[test]
    fn lists_source_directory_marks_git_directory_as_repo() {
        let root = tempdir().unwrap();
        fs::create_dir_all(root.path().join("repo").join(".git")).unwrap();
        fs::create_dir(root.path().join("plain")).unwrap();
        let entries = list_source_directory(root.path().to_str().unwrap()).unwrap();
        let repo = entries
            .iter()
            .find(|entry| entry.name == "repo")
            .expect("repo entry");
        assert!(repo.git_repo, ".git directory must set gitRepo");
        assert_eq!(repo.git_kind, Some(SourceGitKind::Repo));

        let plain = entries
            .iter()
            .find(|entry| entry.name == "plain")
            .expect("plain entry");
        assert!(!plain.git_repo);
        assert_eq!(plain.git_kind, None);
        // Wire names must match the 957 UI contract exactly.
        let json = serde_json::to_value(repo).expect("serialize");
        assert_eq!(json["gitRepo"], serde_json::json!(true));
        assert_eq!(json["gitKind"], serde_json::json!("repo"));
        let plain_json = serde_json::to_value(plain).expect("serialize");
        assert!(plain_json.get("gitRepo").is_none());
        assert!(plain_json.get("gitKind").is_none());
    }

    #[test]
    fn lists_source_directory_marks_git_file_as_worktree() {
        let root = tempdir().unwrap();
        fs::create_dir_all(root.path().join("wt")).unwrap();
        fs::write(
            root.path().join("wt").join(".git"),
            "gitdir: /parent/.git/worktrees/wt\n",
        )
        .unwrap();
        let entries = list_source_directory(root.path().to_str().unwrap()).unwrap();
        let worktree = entries
            .iter()
            .find(|entry| entry.name == "wt")
            .expect("worktree entry");
        assert!(worktree.git_repo, ".git file must set gitRepo");
        assert_eq!(worktree.git_kind, Some(SourceGitKind::Worktree));
        let json = serde_json::to_value(worktree).expect("serialize");
        assert_eq!(json["gitKind"], serde_json::json!("worktree"));
    }

    /// 反证②的正面形态：`.git` 元数据不可解析时降级为 null，列举本身必须成功。
    #[test]
    fn lists_source_directory_survives_unresolvable_git_marker() {
        let root = tempdir().unwrap();
        let entry = root.path().join("weird");
        fs::create_dir_all(&entry).unwrap();
        let marker = entry.join(".git");
        #[cfg(unix)]
        std::os::unix::fs::symlink("/nonexistent/target", &marker).expect("dangling symlink");
        #[cfg(windows)]
        {
            if let Err(error) =
                std::os::windows::fs::symlink_file(entry.join("missing-target"), &marker)
            {
                eprintln!("symlink fixture unavailable on this host: {error}");
                return;
            }
        }
        let entries = list_source_directory(root.path().to_str().unwrap()).unwrap();
        let weird = entries
            .iter()
            .find(|listed| listed.name == "weird")
            .expect("weird entry survives listing");
        assert!(!weird.git_repo);
        assert_eq!(weird.git_kind, None);
    }

    /// 真实目录夹具：由 runner 通过 `XIHE_SOURCE_GIT_PROBE_DIR` 传入（只读），未设置则跳过。
    /// 不把机器路径写进测试，符合「路径相对 one 根书写」的约束。
    #[test]
    fn probes_real_git_directory_when_fixture_env_provided() {
        let Ok(directory) = std::env::var("XIHE_SOURCE_GIT_PROBE_DIR") else {
            return;
        };
        let entries = list_source_directory(&directory).expect("list real directory");
        let repo = entries
            .iter()
            .find(|entry| entry.git_repo)
            .expect("real fixture must contain at least one git-marked directory");
        eprintln!(
            "REAL_GIT_PROBE {}",
            serde_json::to_string(repo).expect("serialize probe")
        );
        assert!(repo.git_kind.is_some());
    }

    #[tokio::test]
    async fn cancelled_import_removes_partial_target() {
        let root = tempdir().unwrap();
        let source = root.path().join("source");
        let target_root = root.path().join("target-root");
        fs::create_dir_all(&source).unwrap();
        for index in 0..1000 {
            fs::write(source.join(format!("file-{index}.txt")), "data").unwrap();
        }
        let manager = ImportManager::new();
        let started = manager
            .start(
                "ws-cancel".to_string(),
                target_root.clone(),
                ImportRequest {
                    import_id: None,
                    source_path: source.to_string_lossy().to_string(),
                    exclude_rules: Vec::new(),
                },
            )
            .await
            .unwrap();
        manager.cancel(&started.import_id).await.unwrap();
        let status = tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                let current = manager.get(&started.import_id).await.unwrap();
                if current.status != "running" {
                    break current;
                }
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        assert_eq!(status.status, "cancelled");
        assert!(!target_root.join("ws-cancel").exists());
    }
}
