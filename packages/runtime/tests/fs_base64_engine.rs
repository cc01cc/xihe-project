//! Tests moved out of `src/fs.rs` by task-1112 (file-size ratchet).
//! Assertions are unchanged; only the mount point moved from `mod tests` to `tests/`.

use base64::Engine;
use xihe_runtime::{BASE64_STANDARD_ENGINE, fs::watch_directory};

#[test]
fn simd_base64_engine_matches_scalar_standard_engine() {
    let scalar = &base64::engine::general_purpose::STANDARD;
    let simd = &BASE64_STANDARD_ENGINE;
    for payload in [
        Vec::new(),
        b"x".to_vec(),
        b"abc".to_vec(),
        (0u8..=255).collect::<Vec<u8>>(),
        vec![0xA5u8; 4096],
    ] {
        let expected = scalar.encode(&payload);
        let actual = simd.encode(&payload);
        assert_eq!(actual, expected, "len={}", payload.len());
        assert_eq!(simd.decode(&actual).unwrap(), payload);
    }
}

/// Real filesystem event captured by `watch_directory` (notify 8.2.1,
/// unchanged today by design: 9.0.0 is still inside its 7-day cooldown).
#[test]
fn watch_directory_captures_a_real_file_creation_event() {
    let dir = tempfile::tempdir().expect("temp dir");
    let root = dir.path().to_path_buf();
    let writer_root = root.clone();
    let writer = std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(400));
        std::fs::write(writer_root.join("probe.txt"), b"hello").expect("write probe");
    });
    let events = watch_directory(".", root.to_str().expect("utf8 root")).expect("watch directory");
    writer.join().expect("writer thread");
    assert!(
        events.iter().any(|event| event.path.ends_with("probe.txt")),
        "expected a probe.txt event, got {events:?}"
    );
}
