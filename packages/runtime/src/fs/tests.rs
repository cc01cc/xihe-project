//! Split out of `fs.rs` to keep the file-size gate green.

use super::*;
use std::fs;

include!("tests_paths.rs");
include!("tests_search.rs");
include!("tests_ops.rs");
include!("tests_io.rs");

#[test]
pub(crate) fn watch_event_config_matches_notify_v8_event_set() {
    let expected = notify::EventKindMask::CORE
        | notify::EventKindMask::ACCESS_OPEN
        | notify::EventKindMask::ACCESS_CLOSE;
    assert_eq!(
        watch_event_config().event_kinds(),
        expected,
        "watch_event_config must keep the v8 event set (create/remove/modify + open/close-write)"
    );
}

#[test]
pub(crate) fn watch_directory_reports_create_modify_remove_event_kinds() {
    let dir = tempfile::tempdir().expect("temp dir");
    let root = dir.path().to_path_buf();
    let writer_root = root.clone();
    let writer = std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(400));
        let probe = writer_root.join("kinds-probe.txt");
        std::fs::write(&probe, b"one").expect("create probe");
        std::thread::sleep(std::time::Duration::from_millis(250));
        std::fs::OpenOptions::new()
            .append(true)
            .open(&probe)
            .and_then(|mut file| std::io::Write::write_all(&mut file, b"two"))
            .expect("modify probe");
        std::thread::sleep(std::time::Duration::from_millis(250));
        std::fs::remove_file(&probe).expect("remove probe");
    });
    let events = watch_directory(".", root.to_str().expect("utf8 root")).expect("watch directory");
    writer.join().expect("writer thread");

    let kinds: Vec<&str> = events.iter().map(|event| event.kind.as_str()).collect();
    eprintln!("watch_directory event kinds: {kinds:?}");
    assert!(
        kinds.iter().any(|kind| kind.starts_with("Create")),
        "no create event in {kinds:?}"
    );
    assert!(
        kinds.iter().any(|kind| kind.starts_with("Modify")),
        "no modify event in {kinds:?}"
    );
    assert!(
        kinds.iter().any(|kind| kind.starts_with("Remove")),
        "no remove event in {kinds:?}"
    );
}
