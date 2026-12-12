pub(crate) use super::*;
pub(crate) use crate::checkpoint_store::blob::write_blob;
pub(crate) use crate::checkpoint_store::capture::{
    CaptureOptions, capture_root, capture_root_with_options,
};
pub(crate) use crate::checkpoint_store::manifest::ManifestEntry;
pub(crate) use std::collections::BTreeMap;
pub(crate) use std::process::Command;

mod cases_a;
mod cases_b;

pub(crate) fn write(path: &Path, content: &str) {
    fs::create_dir_all(path.parent().expect("parent")).expect("parent");
    fs::write(path, content).expect("write");
}

pub(crate) fn workspace() -> tempfile::TempDir {
    tempfile::tempdir().expect("tempdir")
}

pub(crate) fn symlink_slice(store: &Store, root_id: &str, slice_id: &str) -> String {
    let outcome = write_blob(store.root(), b"../outside").expect("symlink blob");
    let manifest = Manifest::from_entries(vec![
        ManifestEntry::new("link".to_string(), FileMode::Symlink, 10, outcome.hash).expect("entry"),
    ])
    .expect("manifest");
    let manifest_bytes = manifest.canonical_bytes().expect("manifest bytes");
    let manifest_id = manifest.manifest_id().expect("manifest id");
    store
        .write_atomic(&store.manifest_path(&manifest_id), &manifest_bytes)
        .expect("write manifest");
    let slice = serde_json::json!({
        "v": 1,
        "id": slice_id,
        "manifest": manifest_id,
    });
    store
        .write_atomic(
            &store.slice_dir(root_id).join(format!("{slice_id}.json")),
            &serde_json::to_vec(&slice).expect("slice json"),
        )
        .expect("write slice");
    slice_id.to_string()
}
