//! Self-mode preflight (dry-run; no mode switch).
//!
//! Validates the store, backfills `index/refs` from audited mirror records, and
//! reports blockers (unmapped refs/slices, symlink manifests, corrupt objects).

pub(crate) use std::collections::{BTreeMap, BTreeSet, HashMap};
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::process::Command;

pub(crate) use serde::Serialize;

pub(crate) use super::audit::{self, DualPendingRecord};
pub(crate) use super::fsck::{FsckAction, fsck_store};
pub(crate) use super::manifest::{FileMode, Manifest};
pub(crate) use super::refs::{self, RefRecord};
pub(crate) use super::store::Store;
mod run;
mod types;
pub use run::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::checkpoint_store::blob::write_blob;
    use crate::checkpoint_store::capture::capture_root;
    use crate::checkpoint_store::manifest::ManifestEntry;

    fn workspace() -> tempfile::TempDir {
        tempfile::tempdir().expect("tempdir")
    }

    fn write_done(
        store: &Store,
        root_id: &str,
        run_id: &str,
        git_ref: &str,
        slice_id: &str,
        manifest_id: &str,
        git_tree: &str,
    ) {
        let record = DualPendingRecord {
            v: 1,
            root_id: root_id.into(),
            run_id: run_id.into(),
            git_ref: Some(git_ref.into()),
            git_tree: git_tree.into(),
            store_slice_id: slice_id.into(),
            store_manifest_id: manifest_id.into(),
            created_at_ms: 0,
        };
        let path = audit::done_path(store, root_id, run_id).expect("done path");
        fs::create_dir_all(path.parent().expect("parent")).expect("done dir");
        fs::write(path, serde_json::to_vec(&record).expect("record")).expect("done record");
    }

    #[test]
    fn backfills_done_refs_and_leaves_no_unmapped_slices() {
        let temp = workspace();
        let root = temp.path().join("ws");
        fs::create_dir_all(&root).expect("root");
        fs::write(root.join("a.txt"), "a").expect("a");
        let store = Store::init(temp.path().join("store")).expect("store");
        let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
        fs::write(root.join("b.txt"), "b").expect("b");
        let second = capture_root(&store, &root, "ws-1", None, None).expect("second");
        write_done(
            &store,
            "ws-1",
            "run-1",
            "refs/xihe/slices/1",
            &first.slice_id,
            &first.manifest_id,
            "1111111111111111111111111111111111111111",
        );
        write_done(
            &store,
            "ws-1",
            "run-2",
            "refs/xihe/slices/2",
            &second.slice_id,
            &second.manifest_id,
            "2222222222222222222222222222222222222222",
        );
        let report = run_preflight(
            &store,
            &PreflightOptions {
                roots: vec!["ws-1".into()],
                ..PreflightOptions::default()
            },
        )
        .expect("preflight");
        assert!(report.ok, "{report:?}");
        assert_eq!(report.roots[0].backfilled_refs, 2);
        assert_eq!(report.roots[0].mapped_refs, 2);
        assert!(report.roots[0].unmapped_slices.is_empty());
        assert!(
            refs::read_ref(&store, "ws-1", "refs/xihe/slices/1")
                .expect("ref")
                .is_some()
        );
    }

    #[test]
    fn missing_done_mapping_is_explicit_blocker() {
        let temp = workspace();
        let root = temp.path().join("ws");
        fs::create_dir_all(&root).expect("root");
        fs::write(root.join("a.txt"), "a").expect("a");
        let store = Store::init(temp.path().join("store")).expect("store");
        let first = capture_root(&store, &root, "ws-1", None, None).expect("first");
        fs::write(root.join("b.txt"), "b").expect("b");
        let second = capture_root(&store, &root, "ws-1", None, None).expect("second");
        write_done(
            &store,
            "ws-1",
            "run-1",
            "refs/xihe/slices/1",
            &first.slice_id,
            &first.manifest_id,
            "1111111111111111111111111111111111111111",
        );
        let report = run_preflight(
            &store,
            &PreflightOptions {
                roots: vec!["ws-1".into()],
                ..PreflightOptions::default()
            },
        )
        .expect("preflight");
        assert!(!report.ok);
        assert!(
            report.blockers.iter().any(|blocker| {
                blocker.code == "STORE_SLICE_UNMAPPED" && blocker.paths.contains(&second.slice_id)
            }),
            "{report:?}"
        );
    }

    #[test]
    fn symlink_manifest_blocks_or_restricts_with_override() {
        let temp = workspace();
        let store = Store::init(temp.path().join("store")).expect("store");
        let blob = write_blob(store.root(), b"../outside").expect("blob");
        let manifest = Manifest::from_entries(vec![
            ManifestEntry::new("link".to_string(), FileMode::Symlink, 10, blob.hash)
                .expect("entry"),
        ])
        .expect("manifest");
        let manifest_bytes = manifest.canonical_bytes().expect("manifest bytes");
        let manifest_id = manifest.manifest_id().expect("manifest id");
        store
            .write_atomic(&store.manifest_path(&manifest_id), &manifest_bytes)
            .expect("manifest write");
        let slice_id = "0000000000001-symlink";
        let slice = serde_json::json!({
            "v": 1,
            "id": slice_id,
            "manifest": manifest_id,
            "merkle_root": manifest.merkle_root,
            "entry_count": manifest.entries.len(),
            "total_bytes": manifest.total_bytes,
            "state": "captured"
        });
        store
            .write_atomic(
                &store.slice_dir("ws-1").join(format!("{slice_id}.json")),
                &serde_json::to_vec(&slice).expect("slice"),
            )
            .expect("slice write");
        write_done(
            &store,
            "ws-1",
            "run-symlink",
            "refs/xihe/slices/symlink",
            slice_id,
            &manifest_id,
            "3333333333333333333333333333333333333333",
        );

        let blocked = run_preflight(
            &store,
            &PreflightOptions {
                roots: vec!["ws-1".into()],
                ..PreflightOptions::default()
            },
        )
        .expect("preflight");
        assert!(!blocked.ok);
        assert!(
            blocked
                .blockers
                .iter()
                .any(|blocker| blocker.code == "SELF_SYMLINK_BLOCKED")
        );
        assert_eq!(blocked.roots[0].symlink_blockers.len(), 1);
        assert!(blocked.roots[0].symlink_blockers[0].contains("link"));

        let overridden = run_preflight(
            &store,
            &PreflightOptions {
                roots: vec!["ws-1".into()],
                allow_symlink_override: true,
                ..PreflightOptions::default()
            },
        )
        .expect("preflight");
        assert!(overridden.ok, "{overridden:?}");
        assert!(overridden.roots[0].restricted);
    }

    #[test]
    fn enforce_read_paths_passes_after_p22_adapters() {
        let temp = workspace();
        let root = temp.path().join("ws");
        fs::create_dir_all(&root).expect("root");
        fs::write(root.join("a.txt"), "a").expect("a");
        let store = Store::init(temp.path().join("store")).expect("store");
        let first = capture_root(&store, &root, "ws-1", None, None).expect("capture");
        write_done(
            &store,
            "ws-1",
            "run-enforce",
            "refs/xihe/slices/enforce",
            &first.slice_id,
            &first.manifest_id,
            "4444444444444444444444444444444444444444",
        );
        let report = run_preflight(
            &store,
            &PreflightOptions {
                roots: vec!["ws-1".into()],
                enforce_read_paths: true,
                ..PreflightOptions::default()
            },
        )
        .expect("preflight");
        assert!(report.ok, "{report:?}");
        assert!(
            !report
                .blockers
                .iter()
                .any(|blocker| blocker.code == "SELF_READ_PATH_INCOMPLETE")
        );
    }
}
