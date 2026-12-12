//! Crash/consistency suite (test-only fault hooks).
//!
//! Hooks live behind `cfg(test)` and deliberately panic at the phase boundaries
//! where a crash hurts: mid-capture, before slice commit, mid-restore, and
//! mid-GC.

pub(crate) use std::fs;
pub(crate) use std::path::{Path, PathBuf};

pub(crate) use serde_json::{Value, json};

pub(crate) use super::blob::{blob_path, write_blob};
pub(crate) use super::capture::{
    CaptureOptions, CaptureResult, capture_root, capture_root_with_options,
};
pub(crate) use super::fsck::{FsckFindingKind, fsck_store};
pub(crate) use super::gc::{GcOptions, gc};
pub(crate) use super::manifest::Manifest;
pub(crate) use super::restore_full::{
    FullRestoreOptions, RESTORE_MARKER, restore_full, restore_status,
};
pub(crate) use super::store::Store;
mod suite;

fn write_file(root: &Path, relative: &str, content: &[u8]) {
    let path = root.join(relative);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).expect("parent");
    }
    fs::write(path, content).expect("write fixture");
}

fn slice_count(store: &Store) -> usize {
    fs::read_dir(store.slice_dir("ws"))
        .map(|entries| {
            entries
                .filter_map(Result::ok)
                .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "json"))
                .count()
        })
        .unwrap_or(0)
}

fn manifest_count(store: &Store) -> usize {
    fn walk(dir: &Path, count: &mut usize) {
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                walk(&path, count);
            } else if path.extension().is_some_and(|ext| ext == "json") {
                *count += 1;
            }
        }
    }
    let mut count = 0;
    walk(&store.root().join("manifests"), &mut count);
    count
}

fn has_planned_journal(store: &Store) -> bool {
    let Ok(entries) = fs::read_dir(store.root().join("gc")) else {
        return false;
    };
    entries.flatten().any(|entry| {
        fs::read(entry.path())
            .ok()
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
            .and_then(|value| {
                value
                    .get("phase")
                    .and_then(Value::as_str)
                    .map(str::to_owned)
            })
            .is_some_and(|phase| phase == "planned")
    })
}

fn no_corrupt_refs(store: &Store) -> bool {
    fsck_store(store, false)
        .map(|report| {
            report
                .findings
                .iter()
                .all(|finding| finding.kind == FsckFindingKind::OrphanBlob)
        })
        .unwrap_or(false)
}

fn capture(store: &Store, root: &Path, run: &str) -> CaptureResult {
    capture_root(store, root, "ws", Some(run), Some("v8")).expect("capture")
}

fn restore(store: &Store, root: &Path, slice: &str) -> Result<(), String> {
    fs::create_dir_all(root).expect("restore root");
    restore_full(store, "ws", slice, root, &FullRestoreOptions::default())
        .map(|_| ())
        .map_err(|error| error.to_string())
}

fn checked(checks: &mut Vec<Value>, name: &str, ok: bool, detail: impl Into<String>) {
    checks.push(json!({"name": name, "ok": ok, "detail": detail.into()}));
}

fn fixture() -> (tempfile::TempDir, Store, PathBuf, CaptureResult) {
    let temp = tempfile::tempdir().expect("temp");
    let root = temp.path().join("ws");
    fs::create_dir_all(&root).expect("root");
    write_file(&root, "a.txt", b"alpha");
    write_file(&root, "b.txt", b"beta");
    write_file(&root, "c.txt", b"gamma");
    fs::create_dir_all(root.join("sub/.git")).expect("nested git marker");
    write_file(&root, "sub/inner.txt", b"inner");
    let store = Store::init(temp.path().join("store")).expect("store");
    let baseline = capture(&store, &root, "baseline");
    (temp, store, root, baseline)
}
