//! Split out of `mod.rs` to keep the file-size gate green.

use super::*;
use std::io::Cursor;

fn temp_root(label: &str) -> PathBuf {
    let root = std::env::temp_dir()
        .join("xihe-job-engine-tests")
        .join(format!("{label}-{}", uuid::Uuid::new_v4()));
    fs::create_dir_all(&root).expect("temp root");
    root
}

#[test]
fn sanitize_job_id_removes_path_separators() {
    assert_eq!(sanitize_job_id("a/b\\c:d"), "a_b_c_d");
    assert_eq!(sanitize_job_id(""), "job");
}

#[test]
fn path_is_within_requires_a_directory_boundary() {
    assert!(path_is_within("h:\\ws\\sub", "h:\\ws"));
    assert!(path_is_within("h:\\ws", "h:\\ws"));
    assert!(!path_is_within("h:\\wss", "h:\\ws"));
    assert!(!path_is_within("h:\\other", "h:\\ws"));
}

#[cfg(windows)]
#[test]
fn job_creation_flags_include_suspended_and_no_window() {
    // Without CREATE_NO_WINDOW every MXC job flashes a console
    // and steals focus; without CREATE_SUSPENDED the child can run before
    // it is inside the kill-on-close Job Object.
    assert_eq!(sys::CREATE_SUSPENDED_FLAG, 0x0000_0004);
    assert_eq!(sys::CREATE_NO_WINDOW_FLAG, 0x0800_0000);
    assert_eq!(
        sys::JOB_CREATION_FLAGS & sys::CREATE_NO_WINDOW_FLAG,
        sys::CREATE_NO_WINDOW_FLAG
    );
    assert_eq!(
        sys::JOB_CREATION_FLAGS & sys::CREATE_SUSPENDED_FLAG,
        sys::CREATE_SUSPENDED_FLAG
    );
}

#[test]
fn job_transient_spawn_retry_is_bounded() {
    assert_eq!(SPAWN_RETRY_DELAYS_MS, [100, 300]);
    assert!(is_transient_spawn_error(
        &std::io::Error::from_raw_os_error(8)
    ));
    assert!(is_transient_spawn_error(
        &std::io::Error::from_raw_os_error(232)
    ));
    assert!(is_transient_spawn_error(
        &std::io::Error::from_raw_os_error(1450)
    ));
    assert!(!is_transient_spawn_error(
        &std::io::Error::from_raw_os_error(2)
    ));

    let mut calls = 0;
    let result = spawn_with_retry(|| {
        calls += 1;
        Err(std::io::Error::from_raw_os_error(8))
    });
    let error = result.expect_err("transient failures must eventually surface");
    assert_eq!(calls, 3, "one initial attempt plus at most two retries");
    assert!(
        matches!(error, JobEngineError::Unavailable(ref message) if message.contains("after 3 attempt(s)")),
        "unexpected error: {error:?}"
    );
}

#[test]
fn job_process_creation_message_carries_readable_codes() {
    let memory = process_creation_message(&std::io::Error::from_raw_os_error(8), 3);
    assert!(memory.contains("after 3 attempt(s)"));
    assert!(memory.contains("os error 8"));
    assert!(memory.contains("0x80070008"));
    assert!(memory.contains("ERROR_NOT_ENOUGH_MEMORY"));

    let observed = process_creation_message(&std::io::Error::from_raw_os_error(232), 3);
    assert!(observed.contains("os error 232"));
    assert!(observed.contains("0x800700E8"));
}

#[test]
fn pump_stream_caps_output_and_drains_the_reader() {
    let root = temp_root("pump-cap");
    let path = root.join("stdout.log");
    let counters = OutputCounters::default();
    let payload = vec![b'a'; (STREAM_CAP_BYTES as usize) + 4096];
    pump_stream(Cursor::new(payload), &path, &counters);
    let stored = fs::metadata(&path).expect("file").len();
    assert_eq!(stored, STREAM_CAP_BYTES);
    assert_eq!(counters.bytes.load(Ordering::Relaxed), STREAM_CAP_BYTES);
    assert!(counters.truncated.load(Ordering::Relaxed));
}

#[test]
fn default_capture_cap_matches_the_stream_cap() {
    // Raising the cap must be opt-in; a default counter keeps the
    // 1 MiB budget so ordinary jobs are unchanged.
    assert_eq!(OutputCounters::default().cap_bytes, STREAM_CAP_BYTES);
}

#[test]
fn pump_stream_honours_a_custom_capture_cap() {
    // The cap is per job, and "over the cap" means bytes == cap
    // (everything past it is drained), which is what broke the file worker.
    let root = temp_root("pump-custom-cap");
    let path = root.join("stdout.log");
    let cap = 4096u64;
    let counters = OutputCounters::with_cap(cap);
    let payload = vec![b'a'; cap as usize + 1000];
    pump_stream(Cursor::new(payload), &path, &counters);
    let stored = fs::metadata(&path).expect("file").len();
    assert_eq!(stored, cap);
    assert_eq!(counters.bytes.load(Ordering::Relaxed), cap);
    assert!(counters.truncated.load(Ordering::Relaxed));
}
#[test]
fn pump_stream_keeps_short_output_verbatim() {
    let root = temp_root("pump-short");
    let path = root.join("stdout.log");
    let counters = OutputCounters::default();
    pump_stream(Cursor::new(b"hello".to_vec()), &path, &counters);
    assert_eq!(fs::read(&path).expect("file"), b"hello");
    assert!(!counters.truncated.load(Ordering::Relaxed));
}

#[test]
fn read_output_file_marks_truncated_at_the_boundary() {
    // fixture output-truncated-boundary: 2 MiB produced, 1 MiB read.
    let root = temp_root("read-boundary");
    let path = root.join("stdout.log");
    let file = File::create(&path).expect("file");
    file.set_len(2 * 1024 * 1024).expect("set len");
    let chunk =
        read_output_file(&path, OutputStream::Stdout, Some(0), Some(READ_MAX_LIMIT)).unwrap();
    assert!(chunk.truncated);
    assert_eq!(chunk.next_offset - chunk.offset, READ_MAX_LIMIT);
    assert_eq!(chunk.stream, "stdout");
}

#[test]
fn read_output_file_cursor_is_monotonic() {
    let root = temp_root("read-monotonic");
    let path = root.join("stdout.log");
    fs::write(&path, "abcdefghij").expect("write");
    let first = read_output_file(&path, OutputStream::Stdout, Some(0), Some(4)).unwrap();
    let second = read_output_file(
        &path,
        OutputStream::Stdout,
        Some(first.next_offset),
        Some(4),
    )
    .unwrap();
    assert!(second.next_offset >= first.next_offset);
    assert!(second.offset >= first.offset);
    assert_eq!(format!("{}{}", first.data, second.data), "abcdefgh");
}

#[test]
fn read_output_file_does_not_split_multibyte_runes() {
    let root = temp_root("read-runes");
    let path = root.join("stdout.log");
    // "中中" is 6 bytes; reading 4 bytes must stop at a rune boundary.
    fs::write(&path, "中中").expect("write");
    let chunk = read_output_file(&path, OutputStream::Stdout, Some(0), Some(4)).unwrap();
    assert_eq!(chunk.size_bytes, 3);
    assert_eq!(chunk.data, "中");
    assert_eq!(chunk.next_offset, 3);
}

#[test]
fn snapshot_serialization_has_no_transport_detail_keys() {
    let root = temp_root("keys");
    let engine = JobEngine::new("boot", root);
    let snapshot = JobSnapshot {
        status: JobStatus::Running,
        exit_code: None,
        started_at: None,
        finished_at: None,
        stdout_bytes: 0,
        stderr_bytes: 0,
        truncated: false,
        cleanup_status: CLEANUP_NOT_STARTED.to_string(),
    };
    let value = serde_json::to_value(&snapshot).expect("serialize");
    let object = value.as_object().expect("object");
    for forbidden in [
        "pid",
        "wrapperPid",
        "policyPath",
        "containerPath",
        "containerId",
        "networkMode",
        "sandboxUrl",
    ] {
        assert!(!object.contains_key(forbidden), "leaked key {forbidden}");
    }
    assert_eq!(engine.active_count(), 0);
}

#[cfg(windows)]
mod windows_processes;
