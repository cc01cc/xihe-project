//! Store fsck (`FORMAT.md` §4–§8).
//!
//! Read-only by default. `repair` only removes objects that are provably not
//! referenced (orphan blobs) or rebuilds the disposable stat cache; it writes a
//! planned journal before any unlink. Missing/truncated referenced blobs and
//! broken slice chains are reported as unrepairable and are never deleted.

pub(crate) use std::collections::{HashMap, HashSet};
pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) use serde::Serialize;
pub(crate) use serde_json::Value;

pub(crate) use super::blob::{blob_path, read_blob};
pub(crate) use super::manifest::Manifest;
pub(crate) use super::store::{Store, StoreError};
mod api;
mod helpers;
mod scans;
mod types;
pub use api::*;
pub(crate) use helpers::*;
pub(crate) use scans::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;
    use crate::checkpoint_store::blob::{blob_path, write_blob};
    use crate::checkpoint_store::capture::{CaptureResult, capture_root};
    use crate::checkpoint_store::manifest::Manifest;

    struct Fixture {
        workspace: tempfile::TempDir,
        _store_dir: tempfile::TempDir,
        store: Store,
        result: CaptureResult,
    }

    fn write_file(root: &Path, relative: &str, content: &[u8]) {
        let path = root.join(relative);
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).expect("parent");
        }
        let mut file = fs::File::create(path).expect("file");
        file.write_all(content).expect("content");
    }

    fn fixture() -> Fixture {
        let workspace = tempfile::tempdir().expect("workspace");
        write_file(workspace.path(), "a.txt", b"alpha");
        write_file(workspace.path(), "dir/b.txt", b"beta");
        let store_dir = tempfile::tempdir().expect("store");
        let store = Store::init(store_dir.path()).expect("init store");
        let result = capture_root(&store, workspace.path(), "ws-1", None, None).expect("capture");
        Fixture {
            workspace,
            _store_dir: store_dir,
            store,
            result,
        }
    }

    fn referenced_manifest(store: &Store, result: &CaptureResult) -> Manifest {
        let bytes = fs::read(store.manifest_path(&result.manifest_id)).expect("manifest bytes");
        Manifest::parse(&bytes).expect("parse manifest")
    }

    #[test]
    fn clean_store_reports_nothing() {
        let fixture = fixture();
        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert!(report.is_clean(), "{:?}", report.findings);
        let report = fsck_store(&fixture.store, true).expect("fsck repair");
        assert!(report.is_clean());
        assert!(report.journal.is_none());
    }

    #[test]
    fn orphan_blob_is_read_only_by_default_and_repaired_with_flag() {
        let fixture = fixture();
        let orphan = write_blob(fixture.store.root(), b"orphan-payload").expect("orphan blob");
        let orphan_path = blob_path(fixture.store.root(), &orphan.hash);

        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert_eq!(report.count(FsckFindingKind::OrphanBlob), 1);
        assert!(orphan_path.is_file(), "default fsck must not delete");
        assert!(!report.repaired);

        let repaired = fsck_store(&fixture.store, true).expect("repair");
        assert!(repaired.repaired);
        assert!(repaired.journal.is_some());
        assert!(!orphan_path.exists(), "repair must delete the orphan blob");
        let finding = repaired
            .findings
            .iter()
            .find(|finding| finding.kind == FsckFindingKind::OrphanBlob)
            .expect("orphan finding");
        assert!(finding.repaired);
    }

    #[test]
    fn missing_blob_is_unrepairable_and_never_deleted() {
        let fixture = fixture();
        let manifest = referenced_manifest(&fixture.store, &fixture.result);
        let hash = manifest.entries[0].blob_hash.clone();
        let path = blob_path(fixture.store.root(), &hash);
        fs::remove_file(&path).expect("remove blob");

        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert_eq!(report.count(FsckFindingKind::MissingBlob), 1);
        let repaired = fsck_store(&fixture.store, true).expect("repair");
        let finding = repaired
            .findings
            .iter()
            .find(|finding| finding.kind == FsckFindingKind::MissingBlob)
            .expect("missing finding");
        assert_eq!(finding.action, FsckAction::Unrepairable);
        assert!(!finding.repaired);
        assert!(!path.exists());
    }

    #[test]
    fn truncated_blob_is_unrepairable_when_referenced() {
        let fixture = fixture();
        let manifest = referenced_manifest(&fixture.store, &fixture.result);
        let hash = manifest.entries[0].blob_hash.clone();
        let path = blob_path(fixture.store.root(), &hash);
        fs::write(&path, b"broken").expect("truncate blob");

        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert_eq!(report.count(FsckFindingKind::TruncatedBlob), 1);
        let repaired = fsck_store(&fixture.store, true).expect("repair");
        let finding = repaired
            .findings
            .iter()
            .find(|finding| finding.kind == FsckFindingKind::TruncatedBlob)
            .expect("truncated finding");
        assert_eq!(finding.action, FsckAction::Unrepairable);
        assert!(!finding.repaired);
        assert_eq!(fs::read(&path).expect("blob still exists"), b"broken");
    }

    #[test]
    fn orphan_slice_parent_chain_is_reported_and_not_deleted() {
        let fixture = fixture();
        write_file(fixture.workspace.path(), "a.txt", b"changed-content");
        let second = capture_root(&fixture.store, fixture.workspace.path(), "ws-1", None, None)
            .expect("second capture");
        let slices =
            collect_files(&fixture.store.slice_dir("ws-1"), Some("json")).expect("slice files");
        assert!(slices.len() >= 2);
        fs::remove_file(&slices[0]).expect("remove first slice");

        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert!(report.count(FsckFindingKind::OrphanSlice) >= 1);
        let repaired = fsck_store(&fixture.store, true).expect("repair");
        assert!(repaired.count(FsckFindingKind::OrphanSlice) >= 1);
        assert!(
            fixture
                .store
                .slice_dir("ws-1")
                .join(format!("{}.json", second.slice_id))
                .is_file(),
            "repair must not delete slices"
        );
    }

    #[test]
    fn stale_cache_entry_is_reported_and_repaired() {
        let fixture = fixture();
        let cache_path = fixture.store.stat_cache_path("ws-1");
        let mut cache: Value =
            serde_json::from_slice(&fs::read(&cache_path).expect("cache")).expect("cache json");
        cache["entries"]["stale.txt"] = serde_json::json!({
            "hash": "0".repeat(64),
            "size": 1,
            "mtime_ns": 1,
        });
        fs::write(
            &cache_path,
            serde_json::to_vec(&cache).expect("encode cache"),
        )
        .expect("write cache");

        let report = fsck_store(&fixture.store, false).expect("fsck");
        assert_eq!(report.count(FsckFindingKind::CacheStale), 1);
        let before: Value =
            serde_json::from_slice(&fs::read(&cache_path).expect("cache")).expect("json");
        assert!(
            before["entries"].get("stale.txt").is_some(),
            "default fsck must not edit cache"
        );

        let repaired = fsck_store(&fixture.store, true).expect("repair");
        assert_eq!(repaired.count(FsckFindingKind::CacheStale), 1);
        let after: Value =
            serde_json::from_slice(&fs::read(&cache_path).expect("cache")).expect("json");
        assert!(after["entries"].get("stale.txt").is_none());
        assert!(
            repaired
                .findings
                .iter()
                .filter(|finding| finding.kind == FsckFindingKind::CacheStale)
                .all(|finding| finding.repaired)
        );
    }

    #[test]
    fn referenced_blob_hash_is_still_intact_after_repair_run() {
        // Guard against fsck repair ever deleting referenced content.
        let fixture = fixture();
        let orphan = write_blob(fixture.store.root(), b"orphan-2").expect("orphan");
        let report = fsck_store(&fixture.store, true).expect("repair");
        assert!(report.repaired);
        assert!(!blob_path(fixture.store.root(), &orphan.hash).exists());
        let manifest = referenced_manifest(&fixture.store, &fixture.result);
        for entry in manifest.entries {
            assert!(
                blob_path(fixture.store.root(), &entry.blob_hash).is_file(),
                "referenced blob {} was deleted",
                entry.blob_hash
            );
        }
    }
}
