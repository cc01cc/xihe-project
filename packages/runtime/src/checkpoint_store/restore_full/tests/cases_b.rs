use super::*;

#[test]
#[ignore = "symlink probe: store restore is intentionally fail-closed"]
pub(crate) fn v3_symlink_probe() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path().join("symlink-root");
    fs::create_dir_all(&root).expect("root");
    git(&root, &["init", "-q"]);
    git(&root, &["config", "user.email", "v3@example.invalid"]);
    git(&root, &["config", "user.name", "v3"]);
    git(&root, &["config", "core.autocrlf", "false"]);
    git(&root, &["config", "core.symlinks", "true"]);
    write(&root.join("target.txt"), "target");
    let link = root.join("link.txt");
    #[cfg(windows)]
    std::os::windows::fs::symlink_file(root.join("target.txt"), &link).expect("create symlink");
    #[cfg(unix)]
    std::os::unix::fs::symlink("target.txt", &link).expect("create symlink");
    let commit = commit_all(&root, "symlink slice");
    let store = Store::init(temp.path().join("symlink-store")).expect("store");
    let capture = capture_root(&store, &root, "ws-1", None, None).expect("capture");
    let store_target = temp.path().join("symlink-store-target");
    fs::create_dir_all(&store_target).expect("store target");
    let store_error = restore_full(
        &store,
        "ws-1",
        &capture.slice_id,
        &store_target,
        &FullRestoreOptions::default(),
    )
    .expect_err("store symlink restore must fail closed");
    let git_target = temp.path().join("symlink-git-target");
    git(
        &root,
        &[
            "worktree",
            "add",
            "--detach",
            git_target.to_str().expect("git target"),
            &commit,
        ],
    );
    let git_symlink = fs::symlink_metadata(git_target.join("link.txt")).expect("git symlink");
    let report = serde_json::json!({
        "case": "symlink_restore",
        "store_supported": false,
        "store_error": store_error.to_string(),
        "git_worktree_created_symlink": git_symlink.file_type().is_symlink(),
        "status": "blocked_by_t21_fail_closed",
    });
    if let Ok(path) = std::env::var("SYMLINK_REPORT_PATH") {
        fs::write(path, serde_json::to_vec_pretty(&report).expect("report"))
            .expect("write symlink report");
    }
    eprintln!(
        "SYMLINK_REPORT {}",
        serde_json::to_string(&report).expect("report")
    );
    assert!(matches!(
        store_error,
        FullRestoreError::SymlinkUnsupported(_) | FullRestoreError::UnsafePath(_)
    ));
    assert!(git_symlink.file_type().is_symlink());
}

#[test]
#[ignore = "manual git-checkout parity matrix (3 tiers x 3 slices + negative expectations); needs git + writable store, run --ignored --test-threads=1"]
pub(crate) fn v3_git_checkout_parity() {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut tiers = Vec::new();
    for tier in ["small", "medium", "large"] {
        tiers.push(run_v3_tier(temp.path(), tier));
    }
    let negatives = run_v3_negatives(temp.path());
    let report = serde_json::json!({
        "v": 1,
        "tiers": tiers,
        "negatives": negatives,
        "expected_exceptions": {
            "nested_gitlink": "git tree gitlinks are not materialized; store Opaque excludes nested contents; only regular-file paths are compared",
            "empty_dirs": "directories are not compared as entries; the full restore only prunes empty parents left by its own deletions",
            "line_endings": "fixture forces core.autocrlf=false and core.eol=lf",
            "modified_deletion": "negative case is intentionally preserved by store restore and would be covered by git checkout; recorded in negatives.expectations"
        },
        "gate": {
            "tiers": 3,
            "slices_per_tier": 3,
            "positive_findings": 0,
            "negative_cases": 3
        }
    });
    eprintln!(
        "RESTORE_REPORT {}",
        serde_json::to_string_pretty(&report).expect("report json")
    );
    if let Ok(path) = std::env::var("RESTORE_REPORT_PATH") {
        fs::write(
            path,
            serde_json::to_vec_pretty(&report).expect("report json bytes"),
        )
        .expect("write restore report");
    }
    assert!(
        tiers
            .iter()
            .all(|tier| tier["findings"].as_array().is_some_and(Vec::is_empty)),
        "positive parity findings: {report}"
    );
    assert!(
        negatives.iter().all(|item| item["status"] == "pass"),
        "negative expectations failed: {report}"
    );
}

pub(crate) fn run_v3_tier(base: &Path, tier: &str) -> Value {
    let root = base.join(format!("v3-{tier}"));
    let store_dir = base.join(format!("v3-{tier}-store"));
    let target_base = base.join(format!("v3-{tier}-targets"));
    fs::create_dir_all(&root).expect("root");
    fs::create_dir_all(&target_base).expect("targets");
    git(&root, &["init", "-q"]);
    git(&root, &["config", "user.email", "v3@example.invalid"]);
    git(&root, &["config", "user.name", "v3"]);
    git(&root, &["config", "core.autocrlf", "false"]);
    git(&root, &["config", "core.eol", "lf"]);
    seed_v3_files(&root, tier);
    write(&root.join(".gitignore"), "ignored.txt\n");
    if tier == "large" {
        seed_nested_repo(&root);
    }
    let files = files_under(&root);
    let first = files.keys().next().expect("file").clone();
    let second = files.keys().nth(1).expect("second").clone();
    let store = Store::init(&store_dir).expect("store");
    let mut commits = Vec::new();
    let mut slices = Vec::new();
    commits.push(commit_all(&root, "S1"));
    slices.push(
        capture_root_with_options(
            &store,
            &root,
            "ws-1",
            None,
            None,
            &CaptureOptions {
                declared_roots: Vec::new(),
                exclude_opaque_nested: true,
                ..CaptureOptions::default()
            },
        )
        .expect("capture S1")
        .slice_id,
    );
    fs::write(root.join(&first), b"v3-modified").expect("modify");
    fs::remove_file(root.join(&second)).expect("delete");
    commits.push(commit_all(&root, "S2"));
    slices.push(
        capture_root_with_options(
            &store,
            &root,
            "ws-1",
            None,
            None,
            &CaptureOptions {
                declared_roots: Vec::new(),
                exclude_opaque_nested: true,
                ..CaptureOptions::default()
            },
        )
        .expect("capture S2")
        .slice_id,
    );
    write(&root.join("added/new-file.txt"), "added");
    commits.push(commit_all(&root, "S3"));
    slices.push(
        capture_root_with_options(
            &store,
            &root,
            "ws-1",
            None,
            None,
            &CaptureOptions {
                declared_roots: Vec::new(),
                exclude_opaque_nested: true,
                ..CaptureOptions::default()
            },
        )
        .expect("capture S3")
        .slice_id,
    );
    let mut findings = Vec::new();
    let mut comparisons = Vec::new();
    for (commit, slice_id) in commits.iter().zip(&slices) {
        let store_target = target_base.join(format!("{slice_id}-store"));
        let git_target = target_base.join(format!("{slice_id}-git"));
        fs::create_dir_all(&store_target).expect("store target");
        restore_full(
            &store,
            "ws-1",
            slice_id,
            &store_target,
            &FullRestoreOptions::default(),
        )
        .expect("store restore");
        git(
            &root,
            &[
                "worktree",
                "add",
                "--detach",
                git_target.to_str().expect("target path"),
                commit,
            ],
        );
        let target_findings =
            compare_v3_targets(&root, &store, slice_id, &store_target, &git_target, commit);
        findings.extend(target_findings);
        comparisons.push(serde_json::json!({
            "slice": slice_id,
            "commit": commit,
            "status": if findings.is_empty() { "pass" } else { "fail" },
        }));
        git(
            &root,
            &[
                "worktree",
                "remove",
                "--force",
                git_target.to_str().expect("target path"),
            ],
        );
    }
    serde_json::json!({
        "tier": tier,
        "slices": slices,
        "comparisons": comparisons,
        "findings": findings,
    })
}

pub(crate) fn run_v3_negatives(base: &Path) -> Vec<Value> {
    let root = base.join("v3-negative");
    let store_dir = base.join("v3-negative-store");
    fs::create_dir_all(&root).expect("root");
    git(&root, &["init", "-q"]);
    git(&root, &["config", "user.email", "v3@example.invalid"]);
    git(&root, &["config", "user.name", "v3"]);
    git(&root, &["config", "core.autocrlf", "false"]);
    git(&root, &["config", "core.eol", "lf"]);
    write(&root.join("a.txt"), "a");
    write(&root.join(".gitignore"), "ignored.txt\n");
    commit_all(&root, "S1");
    let store = Store::init(&store_dir).expect("store");
    let first = capture_root(&store, &root, "ws-1", None, None).expect("capture S1");
    write(&root.join("doomed.txt"), "original");
    commit_all(&root, "S2");
    capture_root(&store, &root, "ws-1", None, None).expect("capture S2");
    write(&root.join("doomed.txt"), "modified-after-capture");
    write(&root.join("new.txt"), "new");
    write(&root.join("ignored.txt"), "ignored");
    let target = base.join("v3-negative-target");
    copy_tree(&root, &target);
    restore_full(
        &store,
        "ws-1",
        &first.slice_id,
        &target,
        &FullRestoreOptions::default(),
    )
    .expect("negative restore");
    let cases = [
        (
            "modified_deletion",
            fs::read_to_string(target.join("doomed.txt"))
                .ok()
                .as_deref()
                == Some("modified-after-capture"),
            fs::read_to_string(target.join("doomed.txt")).ok(),
        ),
        (
            "new_file",
            target.join("new.txt").is_file(),
            fs::read_to_string(target.join("new.txt")).ok(),
        ),
        (
            "ignored_file",
            target.join("ignored.txt").is_file(),
            fs::read_to_string(target.join("ignored.txt")).ok(),
        ),
    ];
    cases
        .into_iter()
        .map(|(case, passed, actual)| {
            serde_json::json!({
                "case": case,
                "status": if passed { "pass" } else { "fail" },
                "expected": match case {
                    "modified_deletion" => "preserved (store intentionally differs from git restore)",
                    "new_file" => "preserved",
                    _ => "preserved",
                },
                "actual": actual,
            })
        })
        .collect()
}

pub(crate) fn seed_v3_files(root: &Path, tier: &str) {
    match tier {
        "small" => {
            for index in 0..10 {
                write(
                    &root.join(format!("files/file-{index:02}.txt")),
                    &format!("small-{index}"),
                );
            }
        }
        "medium" => {
            for index in 0..1000 {
                write(
                    &root.join(format!("dir/{:02}/file-{index:04}.txt", index / 50)),
                    &format!("medium-{index}"),
                );
            }
        }
        _ => {
            for index in 0..40 {
                write(
                    &root.join(format!("files/file-{index:02}.txt")),
                    &format!("large-{index}"),
                );
            }
            let long_segment = "a".repeat(100);
            write(
                &root.join(format!("long/{long_segment}/file.txt")),
                "long-path",
            );
            fs::create_dir_all(root.join("binary")).expect("binary dir");
            fs::write(
                root.join("binary/blob.bin"),
                (0u8..=255).collect::<Vec<_>>(),
            )
            .expect("binary");
        }
    }
}

pub(crate) fn seed_nested_repo(root: &Path) {
    let nested = root.join("nested");
    fs::create_dir_all(&nested).expect("nested");
    git(&nested, &["init", "-q"]);
    git(&nested, &["config", "user.email", "v3@example.invalid"]);
    git(&nested, &["config", "user.name", "v3"]);
    write(&nested.join("inner.txt"), "inner");
    commit_all(&nested, "nested base");
}

pub(crate) fn commit_all(root: &Path, message: &str) -> String {
    git(root, &["add", "-A"]);
    git(root, &["commit", "-qm", message]);
    git(root, &["rev-parse", "HEAD"])
}

pub(crate) fn git(root: &Path, args: &[&str]) -> String {
    let output = Command::new("git")
        .arg("-C")
        .arg(root)
        .args(args)
        .output()
        .unwrap_or_else(|error| panic!("git {args:?} spawn failed: {error}"));
    assert!(
        output.status.success(),
        "git -C {} {args:?} failed: {}",
        root.display(),
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8_lossy(&output.stdout).trim().to_owned()
}

pub(crate) fn files_under(root: &Path) -> BTreeMap<String, PathBuf> {
    fn walk(root: &Path, current: &Path, out: &mut BTreeMap<String, PathBuf>) {
        let Ok(entries) = fs::read_dir(current) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            let name = entry.file_name();
            if name == ".git" {
                continue;
            }
            let Ok(metadata) = fs::symlink_metadata(&path) else {
                continue;
            };
            if metadata.is_dir() {
                walk(root, &path, out);
            } else if metadata.is_file() {
                let relative = path
                    .strip_prefix(root)
                    .expect("relative")
                    .to_string_lossy()
                    .replace('\\', "/");
                out.insert(relative, path);
            }
        }
    }
    let mut out = BTreeMap::new();
    walk(root, root, &mut out);
    out
}

pub(crate) fn copy_tree(from: &Path, to: &Path) {
    for (relative, source) in files_under(from) {
        let destination = to.join(relative.replace('/', std::path::MAIN_SEPARATOR_STR));
        if let Some(parent) = destination.parent() {
            fs::create_dir_all(parent).expect("copy parent");
        }
        fs::copy(source, destination).expect("copy file");
    }
}

pub(crate) fn git_tree_entries(root: &Path, commit: &str) -> BTreeMap<String, (String, u64)> {
    let output = Command::new("git")
        .arg("-C")
        .arg(root)
        .args(["ls-tree", "-r", "-l", "-z", commit])
        .output()
        .expect("ls-tree");
    assert!(output.status.success(), "ls-tree failed");
    let mut out = BTreeMap::new();
    for record in output.stdout.split(|byte| *byte == 0) {
        let Some(tab) = record.iter().position(|byte| *byte == b'\t') else {
            continue;
        };
        let header = String::from_utf8_lossy(&record[..tab]);
        let path = String::from_utf8_lossy(&record[tab + 1..]).replace('\\', "/");
        let mut fields = header.split_whitespace();
        let mode = fields.next().unwrap_or_default();
        let kind = fields.next().unwrap_or_default();
        let _oid = fields.next().unwrap_or_default();
        let size = fields.next().unwrap_or_default();
        if kind != "blob" {
            continue;
        }
        out.insert(path, (mode.to_owned(), size.parse().unwrap_or(0)));
    }
    out
}

pub(crate) fn compare_v3_targets(
    root: &Path,
    store: &Store,
    slice_id: &str,
    store_target: &Path,
    git_target: &Path,
    commit: &str,
) -> Vec<Value> {
    let mut findings = Vec::new();
    let store_files = files_under(store_target);
    let git_files = files_under(git_target);
    for path in store_files.keys().chain(git_files.keys()) {
        match (store_files.get(path), git_files.get(path)) {
            (Some(_), None) => findings.push(serde_json::json!({
                "kind": "path_set", "path": path.as_str(),
                "expected": "present-in-git", "actual": "absent-in-git"
            })),
            (None, Some(_)) => findings.push(serde_json::json!({
                "kind": "path_set", "path": path.as_str(),
                "expected": "absent-in-store", "actual": "present-in-git"
            })),
            _ => {}
        }
    }
    let git_tree = git_tree_entries(root, commit);
    let slice_path = store.slice_dir("ws-1").join(format!("{slice_id}.json"));
    let slice: Value =
        serde_json::from_slice(&fs::read(slice_path).expect("slice")).expect("slice json");
    let manifest_id = slice["manifest"].as_str().expect("manifest id");
    let manifest = Manifest::parse_verified(
        &fs::read(store.manifest_path(manifest_id)).expect("manifest"),
        manifest_id,
    )
    .expect("manifest");
    let manifest_by_path: BTreeMap<String, &ManifestEntry> = manifest
        .entries
        .iter()
        .map(|entry| (entry.path.clone(), entry))
        .collect();
    for path in git_tree.keys().chain(manifest_by_path.keys()) {
        match (git_tree.get(path), manifest_by_path.get(path)) {
            (Some((git_mode, git_size)), Some(entry)) => {
                if *git_mode != entry.mode.as_str() {
                    findings.push(serde_json::json!({
                        "kind": "mode", "path": path.as_str(),
                        "expected": git_mode, "actual": entry.mode.as_str()
                    }));
                }
                if *git_size != entry.size {
                    findings.push(serde_json::json!({
                        "kind": "size", "path": path.as_str(),
                        "expected": git_size, "actual": entry.size
                    }));
                }
            }
            (None, Some(entry)) => findings.push(serde_json::json!({
                "kind": "path_set", "path": path.as_str(),
                "expected": "absent-in-git", "actual": entry.path
            })),
            (Some((_, _)), None) => findings.push(serde_json::json!({
                "kind": "path_set", "path": path.as_str(),
                "expected": "present-in-git", "actual": "absent-in-manifest"
            })),
            (None, None) => {}
        }
    }
    for (path, store_file) in &store_files {
        let Some(git_file) = git_files.get(path) else {
            continue;
        };
        let store_bytes = fs::read(store_file).expect("store file");
        let git_bytes = fs::read(git_file).expect("git file");
        if blob_hash(&store_bytes) != blob_hash(&git_bytes) {
            findings.push(serde_json::json!({
                "kind": "content", "path": path.as_str(),
                "expected": blob_hash(&git_bytes), "actual": blob_hash(&store_bytes)
            }));
        }
    }
    findings
}

#[test]
#[ignore = "manual heavy restore (1000 files, zero-diff assertion); minutes-scale disk I/O, run --ignored --nocapture"]
pub(crate) fn v5_1000_file_restore_zero_diff() {
    let workspace = workspace();
    let root = workspace.path().join("v5-ws");
    fs::create_dir_all(&root).expect("root");
    let mut expected = std::collections::BTreeMap::new();
    for index in 0..1000usize {
        let relative = format!("dir{:02}/file{index:04}.bin", index % 10);
        let parent = root.join(&relative);
        if let Some(parent) = parent.parent() {
            fs::create_dir_all(parent).expect("parent");
        }
        let size = (index * 37 % 4096) + 1;
        let content = (0..size)
            .map(|offset| (index + offset) as u8)
            .collect::<Vec<_>>();
        fs::write(&parent, &content).expect("file");
        expected.insert(relative, content);
    }
    let store = Store::init(workspace.path().join("v5-store")).expect("store");
    let capture = capture_root(&store, &root, "v5", None, None).expect("capture");
    for (index, relative) in expected.keys().enumerate() {
        let path = root.join(relative);
        if index % 7 == 3 {
            fs::remove_file(&path).expect("remove for restore");
        } else {
            fs::write(&path, format!("mutated-{index}")).expect("mutate");
        }
    }
    let started = std::time::Instant::now();
    let stats = restore_full(
        &store,
        "v5",
        &capture.slice_id,
        &root,
        &FullRestoreOptions::default(),
    )
    .expect("v5 restore");
    let elapsed_ms = started.elapsed().as_millis();
    assert_eq!(stats.restored, 1000);
    let mut mismatches = 0usize;
    for (relative, content) in &expected {
        let actual = fs::read(root.join(relative)).expect("restored file");
        if &actual != content {
            mismatches += 1;
        }
    }
    assert_eq!(mismatches, 0, "zero-diff violated");
    eprintln!(
        "RESTORE_1000 restored={} mismatches={mismatches} elapsed_ms={elapsed_ms} bytes={}",
        stats.restored, stats.bytes
    );
}
