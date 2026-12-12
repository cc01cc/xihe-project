//! Conservative store GC.
//!
//! Only unreferenced blobs older than the grace window are candidates. Referenced
//! means: any slice manifest, `index/refs`, `index/dual/pending|done`, or an
//! active capture/restore lease (the store lock). Slices/manifests are never
//! deleted. Deletion is dry-run by default and journaled before any unlink.

pub(crate) use std::collections::{BTreeMap, BTreeSet};
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) use serde::{Deserialize, Serialize};

pub(crate) use super::audit;
pub(crate) use super::manifest::Manifest;
pub(crate) use super::store::{Store, StoreError};
mod run;
mod types;
pub use run::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::checkpoint_store::blob::{blob_path, write_blob};
    use crate::checkpoint_store::capture::capture_root;
    use crate::checkpoint_store::manifest::{FileMode, ManifestEntry};

    fn fixture() -> (tempfile::TempDir, Store, PathBuf) {
        let temp = tempfile::tempdir().expect("tempdir");
        let root = temp.path().join("ws");
        fs::create_dir_all(&root).expect("root");
        fs::write(root.join("a.txt"), "referenced").expect("a");
        let store = Store::init(temp.path().join("store")).expect("store");
        capture_root(&store, &root, "ws-1", None, None).expect("capture");
        (temp, store, root)
    }

    fn orphan(store: &Store, content: &[u8]) -> (String, PathBuf) {
        let outcome = write_blob(store.root(), content).expect("orphan blob");
        let path = blob_path(store.root(), &outcome.hash);
        (outcome.hash, path)
    }

    fn pending_manifest_reference(store: &Store, blob_hash: &str) -> String {
        let manifest = Manifest::from_entries(vec![
            ManifestEntry::new(
                "referenced-by-pending".to_string(),
                FileMode::Regular,
                b"pending-referenced".len() as u64,
                blob_hash.to_owned(),
            )
            .expect("entry"),
        ])
        .expect("manifest");
        let bytes = manifest.canonical_bytes().expect("manifest bytes");
        let manifest_id = manifest.manifest_id().expect("manifest id");
        store
            .write_atomic(&store.manifest_path(&manifest_id), &bytes)
            .expect("write manifest");
        let record = audit::DualPendingRecord {
            v: 1,
            root_id: "ws-1".into(),
            run_id: "pending-run".into(),
            git_ref: Some("refs/xihe/slices/pending".into()),
            git_tree: "0".repeat(40),
            store_slice_id: "001-pending".into(),
            store_manifest_id: manifest_id.clone(),
            created_at_ms: 0,
        };
        audit::write_pending(store, &record).expect("pending record");
        manifest_id
    }

    #[test]
    fn dry_run_reports_only_unreferenced_and_pending_refs_are_kept() {
        let (_temp, store, _root) = fixture();
        let referenced = write_blob(store.root(), b"referenced").expect("blob");
        let (pending_blob, pending_path) = orphan(&store, b"pending-referenced");
        pending_manifest_reference(&store, &pending_blob);
        let (_orphan_hash, _orphan_path) = orphan(&store, b"true-orphan");
        let report = gc(
            &store,
            &GcOptions {
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("dry run");
        assert!(report.dry_run);
        assert!(report.candidate_bytes > 0);
        assert!(report.candidates >= 1, "{report:?}");
        assert!(pending_path.exists(), "pending reference must protect blob");
        assert!(blob_path(store.root(), &referenced.hash).exists());
    }

    #[test]
    fn grace_window_keeps_fresh_orphans() {
        let (_temp, store, _root) = fixture();
        let (_hash, path) = orphan(&store, b"fresh-orphan");
        let report = gc(
            &store,
            &GcOptions {
                grace_seconds: 3_600,
                ..GcOptions::default()
            },
        )
        .expect("grace dry run");
        assert!(path.exists());
        assert_eq!(report.candidates, 0, "{report:?}");
        assert!(report.skipped_grace >= 1);
    }

    #[test]
    fn repair_deletes_orphans_and_keeps_referenced_objects() {
        let (_temp, store, _root) = fixture();
        let (orphan_hash, orphan_path) = orphan(&store, b"delete-me");
        let referenced_count = gc(
            &store,
            &GcOptions {
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("dry")
        .referenced_blobs;
        let report = gc(
            &store,
            &GcOptions {
                repair: true,
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("repair");
        assert!(!orphan_path.exists());
        assert!(report.deleted >= 1);
        assert!(report.bytes_freed > 0);
        assert_eq!(report.referenced_blobs, referenced_count);
        assert!(report.journal_path.is_some());
        assert!(!blob_path(store.root(), &orphan_hash).exists());
    }

    #[test]
    fn default_grace_is_24_hours() {
        assert_eq!(GcOptions::default().grace_seconds, 24 * 60 * 60);
    }

    #[test]
    fn gc_refuses_when_global_gc_lock_is_held() {
        let (_temp, store, _root) = fixture();
        let _lease = store.lock_gc().expect("gc lease");
        let error = gc(&store, &GcOptions::default()).expect_err("busy");
        assert!(matches!(error, GcError::Busy), "{error:?}");
    }

    #[test]
    fn gc_refuses_when_store_lease_is_held() {
        let (_temp, store, _root) = fixture();
        let _lease = store.lock_root("ws-1").expect("root lease");
        let error = gc(&store, &GcOptions::default()).expect_err("busy");
        assert!(matches!(error, GcError::Busy), "{error:?}");
    }

    #[test]
    fn crash_after_deletes_is_replayed_and_completes() {
        let (_temp, store, _root) = fixture();
        let (_hash_a, path_a) = orphan(&store, b"crash-delete-a");
        let (_hash_b, path_b) = orphan(&store, b"crash-delete-b");
        let crash = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            gc(
                &store,
                &GcOptions {
                    repair: true,
                    grace_seconds: 0,
                    crash_after_deletes: Some(1),
                    ..GcOptions::default()
                },
            )
            .expect("injected panic must not return")
        }));
        assert!(crash.is_err(), "GC crash hook must panic");
        let journal_dir = store.root().join("gc");
        assert_eq!(fs::read_dir(&journal_dir).expect("journal dir").count(), 1);
        let recovered = gc(
            &store,
            &GcOptions {
                repair: true,
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("recover");
        assert!(recovered.deleted >= 1);
        assert!(!path_a.exists() || !path_b.exists());
        let fsck = crate::checkpoint_store::fsck::fsck_store(&store, false).expect("fsck");
        assert!(fsck.is_clean(), "{fsck:?}");
    }

    #[test]
    fn crashed_planned_journal_is_recovered_and_continued() {
        let (_temp, store, _root) = fixture();
        let (hash, path) = orphan(&store, b"crash-orphan");
        let error = gc(
            &store,
            &GcOptions {
                repair: true,
                grace_seconds: 0,
                crash_after_plan: true,
                crash_after_deletes: None,
            },
        )
        .expect_err("injected crash");
        assert!(matches!(error, GcError::InjectedCrash));
        assert!(path.exists());
        let journal_dir = store.root().join("gc");
        assert_eq!(fs::read_dir(&journal_dir).expect("journal dir").count(), 1);

        let recovered = gc(
            &store,
            &GcOptions {
                repair: false,
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("recover dry");
        assert!(recovered.recovered_journals >= 1);
        assert!(recovered.candidates >= 1);
        let report = gc(
            &store,
            &GcOptions {
                repair: true,
                grace_seconds: 0,
                ..GcOptions::default()
            },
        )
        .expect("recover repair");
        assert!(report.deleted >= 1);
        assert!(!blob_path(store.root(), &hash).exists());
    }
}
