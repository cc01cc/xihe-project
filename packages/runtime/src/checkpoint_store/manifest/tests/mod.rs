pub(crate) use std::collections::HashSet;
pub(crate) use std::fs;
pub(crate) use std::path::Path;
pub(crate) use std::process::Command;

pub(crate) use super::*;
pub(crate) use crate::checkpoint_store::blob::blob_hash;

#[derive(serde::Deserialize)]
pub(crate) struct MerkleFixture {
    pub(crate) vectors: Vec<MerkleVector>,
}

#[derive(serde::Deserialize)]
pub(crate) struct MerkleVector {
    pub(crate) name: String,
    pub(crate) entries: Vec<MerkleEntry>,
    pub(crate) merkle_root: String,
}

#[derive(serde::Deserialize)]
pub(crate) struct MerkleEntry {
    pub(crate) path: String,
    pub(crate) mode: String,
    pub(crate) size: u64,
    pub(crate) blob_hash: String,
}

pub(crate) fn hash(marker: u8) -> String {
    format!("{marker:064x}")
}

pub(crate) fn entry(path: &str, size: u64, marker: u8) -> ManifestEntry {
    ManifestEntry::new(path, FileMode::Regular, size, hash(marker)).expect("valid test entry")
}

pub(crate) fn manifest(entries: Vec<ManifestEntry>) -> Manifest {
    Manifest::from_entries(entries).expect("valid test manifest")
}

pub(crate) fn canonical(entries: Vec<ManifestEntry>) -> Vec<u8> {
    manifest(entries)
        .canonical_bytes()
        .expect("canonical bytes")
}

pub(crate) fn raw_bytes(
    entries: Vec<(String, String, u64, String)>,
    merkle_root: String,
    total_bytes: u64,
) -> Vec<u8> {
    serde_json::to_vec(&RawManifest {
        v: MANIFEST_VERSION,
        entries,
        merkle_root,
        total_bytes,
    })
    .expect("raw json")
}

#[test]
pub(crate) fn canonical_bytes_are_stable_across_input_order() {
    let left = canonical(vec![entry("b.txt", 2, 2), entry("a.txt", 1, 1)]);
    let right = canonical(vec![entry("a.txt", 1, 1), entry("b.txt", 2, 2)]);
    assert_eq!(left, right);

    let left_manifest = manifest(vec![entry("b.txt", 2, 2), entry("a.txt", 1, 1)]);
    let right_manifest = manifest(vec![entry("a.txt", 1, 1), entry("b.txt", 2, 2)]);
    assert_eq!(
        left_manifest.manifest_id().expect("id"),
        right_manifest.manifest_id().expect("id")
    );
    assert_eq!(left_manifest.entries[0].path, "a.txt");
}

#[test]
pub(crate) fn canonical_json_shape_is_frozen() {
    let bytes = canonical(vec![entry("src/main.rs", 1234, 0xab)]);
    let text = String::from_utf8(bytes).expect("utf8");
    assert!(text.starts_with("{\"v\":1,\"entries\":[[\"src/main.rs\",\"100644\",1234,\""));
    assert!(text.contains("\"merkle_root\":\""));
    assert!(text.contains("\"total_bytes\":1234}"));
    assert!(!text.contains('\n'));
    assert!(!text.contains(' '));
}

#[test]
pub(crate) fn parse_accepts_own_canonical_bytes() {
    let original = manifest(vec![entry("a.txt", 1, 1), entry("b.txt", 2, 2)]);
    let bytes = original.canonical_bytes().expect("canonical");
    let parsed = Manifest::parse(&bytes).expect("parse");
    assert_eq!(parsed, original);
    assert_eq!(
        parsed.manifest_id().expect("id"),
        original.manifest_id().expect("id")
    );
}

#[test]
pub(crate) fn parse_rejects_unsorted_entries() {
    let sorted = manifest(vec![entry("a.txt", 1, 1), entry("b.txt", 2, 2)]);
    let raw = raw_bytes(
        vec![
            ("b.txt".into(), "100644".into(), 2, hash(2)),
            ("a.txt".into(), "100644".into(), 1, hash(1)),
        ],
        sorted.merkle_root.clone(),
        sorted.total_bytes,
    );
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::UnsortedEntries)
    ));
}

#[test]
pub(crate) fn parse_rejects_duplicate_entries() {
    let raw = raw_bytes(
        vec![
            ("a.txt".into(), "100644".into(), 1, hash(1)),
            ("a.txt".into(), "100644".into(), 1, hash(1)),
        ],
        empty_merkle_root(),
        2,
    );
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::DuplicatePath { .. })
    ));
}

#[test]
pub(crate) fn parse_rejects_bad_paths() {
    for path in [
        "../escape.txt",
        "a\\b.txt",
        "/absolute.txt",
        "a//b.txt",
        "a/./b.txt",
    ] {
        let raw = raw_bytes(
            vec![(path.into(), "100644".into(), 1, hash(1))],
            empty_merkle_root(),
            1,
        );
        assert!(
            matches!(
                Manifest::parse(&raw),
                Err(ManifestError::InvalidPath { .. })
            ),
            "path {path:?} must be rejected"
        );
    }
}

#[test]
pub(crate) fn parse_rejects_bad_mode_and_hash() {
    let raw = raw_bytes(
        vec![("a.txt".into(), "100600".into(), 1, hash(1))],
        empty_merkle_root(),
        1,
    );
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::InvalidMode { .. })
    ));

    let raw = raw_bytes(
        vec![("a.txt".into(), "100644".into(), 1, "not-a-hash".into())],
        empty_merkle_root(),
        1,
    );
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::InvalidBlobHash { .. })
    ));
}

#[test]
pub(crate) fn parse_rejects_total_and_merkle_mismatch() {
    let source = manifest(vec![entry("a.txt", 1, 1)]);
    let entries = vec![("a.txt".into(), "100644".into(), 1, hash(1))];

    let raw = raw_bytes(entries.clone(), source.merkle_root.clone(), 2);
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::TotalBytesMismatch {
            declared: 2,
            actual: 1
        })
    ));

    let raw = raw_bytes(entries, empty_merkle_root(), 1);
    assert!(matches!(
        Manifest::parse(&raw),
        Err(ManifestError::MerkleMismatch { .. })
    ));
}

#[test]
pub(crate) fn parse_rejects_non_canonical_and_bad_json() {
    let bytes = canonical(vec![entry("a.txt", 1, 1)]);
    let mut with_space = bytes.clone();
    with_space.insert(1, b' ');
    assert!(matches!(
        Manifest::parse(&with_space),
        Err(ManifestError::NonCanonical)
    ));

    assert!(matches!(
        Manifest::parse(b"not json"),
        Err(ManifestError::Json { .. })
    ));
}

#[test]
pub(crate) fn parse_verified_rejects_wrong_id() {
    let bytes = canonical(vec![entry("a.txt", 1, 1)]);
    let error =
        Manifest::parse_verified(&bytes, &empty_merkle_root()).expect_err("wrong id must fail");
    assert!(matches!(error, ManifestError::ManifestIdMismatch { .. }));
}

#[test]
pub(crate) fn empty_manifest_root_is_64_zeros() {
    assert_eq!(merkle_root(&[]), empty_merkle_root());
    assert_eq!(empty_merkle_root().len(), 64);
    assert!(empty_merkle_root().bytes().all(|byte| byte == b'0'));
}

#[test]
pub(crate) fn changing_one_file_changes_merkle_root_and_id() {
    let before = manifest(vec![entry("a.txt", 1, 1), entry("b.txt", 2, 2)]);
    let after = manifest(vec![entry("a.txt", 1, 1), entry("b.txt", 3, 2)]);
    assert_ne!(before.merkle_root, after.merkle_root);
    assert_ne!(
        before.manifest_id().expect("id"),
        after.manifest_id().expect("id")
    );
}

#[test]
pub(crate) fn diff_reports_add_remove_and_modify() {
    let left = manifest(vec![
        entry("keep.txt", 1, 1),
        entry("modify.txt", 2, 2),
        entry("remove.txt", 3, 3),
    ]);
    let right = manifest(vec![
        entry("add.txt", 4, 4),
        entry("keep.txt", 1, 1),
        entry("modify.txt", 2, 9),
    ]);
    let diff = left.diff(&right);
    assert_eq!(diff.added, vec!["add.txt"]);
    assert_eq!(diff.removed, vec!["remove.txt"]);
    assert_eq!(diff.modified, vec!["modify.txt"]);
    assert!(!diff.is_empty());
}

#[test]
pub(crate) fn diff_of_equal_manifests_is_empty() {
    let left = manifest(vec![entry("a.txt", 1, 1)]);
    let right = manifest(vec![entry("a.txt", 1, 1)]);
    assert!(left.diff(&right).is_empty());
    assert_eq!(left.merkle_root, right.merkle_root);
}

pub(crate) fn write_fixture_file(root: &Path, rel: &str, content: &[u8]) {
    let path = root.join(rel);
    fs::create_dir_all(path.parent().expect("fixture parent")).expect("fixture dir");
    fs::write(path, content).expect("fixture file");
}

pub(crate) fn manifest_from_files(root: &Path, names: &[&str]) -> Manifest {
    let entries = names
        .iter()
        .map(|name| {
            let bytes = fs::read(root.join(name)).expect("fixture file bytes");
            ManifestEntry::new(
                *name,
                FileMode::Regular,
                bytes.len() as u64,
                blob_hash(&bytes),
            )
            .expect("fixture entry")
        })
        .collect();
    Manifest::from_entries(entries).expect("fixture manifest")
}

pub(crate) fn sorted(mut paths: Vec<String>) -> Vec<String> {
    paths.sort_by(|left, right| left.as_bytes().cmp(right.as_bytes()));
    paths
}

pub(crate) fn git_name_status(root: &Path) -> Option<Vec<(String, String)>> {
    let output = Command::new("git")
        .current_dir(root)
        .args([
            "diff",
            "--no-index",
            "--no-renames",
            "--name-status",
            "--",
            "left",
            "right",
        ])
        .output()
        .ok()?;
    if !output.status.success() && output.status.code() != Some(1) {
        panic!(
            "git diff --no-index failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }
    let stdout = String::from_utf8_lossy(&output.stdout);
    let mut statuses = Vec::new();
    for line in stdout.lines() {
        let mut parts = line.split('\t');
        let status = parts.next().expect("git status");
        let path = parts.next().expect("git path");
        let relative = path
            .strip_prefix("left/")
            .or_else(|| path.strip_prefix("right/"))
            .unwrap_or(path);
        statuses.push((status.to_owned(), relative.to_owned()));
    }
    Some(statuses)
}

#[test]
pub(crate) fn merkle_fixture_vectors_match() {
    let fixture: MerkleFixture = serde_json::from_str(include_str!(
        "../../../../tests/fixtures/checkpoint-store/merkle-vectors.json"
    ))
    .expect("merkle fixture json");
    for vector in fixture.vectors {
        let entries = vector
            .entries
            .into_iter()
            .map(|raw| {
                let mode = FileMode::parse(&raw.mode, &raw.path).expect("fixture vector mode");
                ManifestEntry::new(raw.path, mode, raw.size, raw.blob_hash)
                    .expect("fixture vector entry")
            })
            .collect::<Vec<_>>();
        assert_eq!(
            merkle_root(&entries),
            vector.merkle_root,
            "vector {}",
            vector.name
        );
    }
}

/// Environment-dependent parity check: requires a `git` executable.
/// Skips (does not fail) when git is unavailable, e.g. a minimal CI image.
#[test]
pub(crate) fn diff_matches_git_no_index_fixture_without_renames() {
    let dir = tempfile::tempdir().expect("tempdir");
    let left = dir.path().join("left");
    let right = dir.path().join("right");
    write_fixture_file(&left, "keep.txt", b"keep");
    write_fixture_file(&left, "modify.txt", b"v1");
    write_fixture_file(&left, "remove.txt", b"gone");
    write_fixture_file(&left, "old.txt", b"rename-me");
    write_fixture_file(&right, "keep.txt", b"keep");
    write_fixture_file(&right, "modify.txt", b"v2");
    write_fixture_file(&right, "add.txt", b"new");
    write_fixture_file(&right, "new.txt", b"rename-me");

    let Some(statuses) = git_name_status(dir.path()) else {
        eprintln!("SKIP: git not available; cannot compare ManifestDiff with git");
        return;
    };

    let mut git_added = HashSet::new();
    let mut git_removed = HashSet::new();
    let mut git_modified = HashSet::new();
    for (status, path) in statuses {
        match status.as_str() {
            "A" => {
                git_added.insert(path);
            }
            "D" => {
                git_removed.insert(path);
            }
            "M" => {
                git_modified.insert(path);
            }
            other => panic!("unexpected git status {other:?} for {path:?}"),
        }
    }

    let left_manifest =
        manifest_from_files(&left, &["keep.txt", "modify.txt", "remove.txt", "old.txt"]);
    let right_manifest =
        manifest_from_files(&right, &["keep.txt", "modify.txt", "add.txt", "new.txt"]);
    let diff = left_manifest.diff(&right_manifest);

    assert_eq!(
        sorted(diff.added.clone()),
        sorted(git_added.into_iter().collect())
    );
    assert_eq!(
        sorted(diff.removed.clone()),
        sorted(git_removed.into_iter().collect())
    );
    assert_eq!(
        sorted(diff.modified.clone()),
        sorted(git_modified.into_iter().collect())
    );
    // v1 deliberately has no rename detection: old.txt -> new.txt is D + A.
    assert!(diff.removed.contains(&"old.txt".to_owned()));
    assert!(diff.added.contains(&"new.txt".to_owned()));
}

#[test]
pub(crate) fn symlink_entry_size_is_target_length_and_roundtrips() {
    let target = "dir/target.txt";
    let target_bytes = target.as_bytes();
    let entry = ManifestEntry::new(
        "link",
        FileMode::Symlink,
        target_bytes.len() as u64,
        blob_hash(target_bytes),
    )
    .expect("symlink entry");
    let manifest = Manifest::from_entries(vec![entry]).expect("manifest");
    let canonical = manifest.canonical_bytes().expect("canonical");
    let text = String::from_utf8(canonical.clone()).expect("utf8");
    assert!(text.contains("\"120000\""));
    let parsed = Manifest::parse(&canonical).expect("parse");
    assert_eq!(parsed.entries[0].mode, FileMode::Symlink);
    assert_eq!(parsed.entries[0].size, target_bytes.len() as u64);
    assert_eq!(parsed.entries[0].blob_hash, blob_hash(target_bytes));
    // Deliberately no OS symlink creation: Windows dev-mode/privilege-free.
}
