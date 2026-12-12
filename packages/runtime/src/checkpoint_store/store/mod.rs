//! Store layout, VERSION validation, and cross-process locking
//! (`FORMAT.md` §2 and §7).
//!
//! v1 serializes the whole store with one OS-level exclusive lock. The lock is
//! advisory to other processes and is released by the OS when the holder exits
//! or crashes, so a leftover `lock` file never means "still busy". The file
//! content is diagnostic: it records `(pid, created_at_ms, process_start_token)`
//! so a stale owner can be identified without trusting a recycled PID alone.

pub(crate) use std::fs::{self, File, OpenOptions};
pub(crate) use std::io::{Seek, SeekFrom, Write};
pub(crate) use std::path::{Path, PathBuf};
pub(crate) use std::time::{SystemTime, UNIX_EPOCH};

pub(crate) use fs2::FileExt;
pub(crate) use serde::{Deserialize, Serialize};
mod helpers;
mod impls;
mod types;
pub use helpers::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    use super::*;

    fn test_store() -> (tempfile::TempDir, Store) {
        let dir = tempfile::tempdir().expect("tempdir");
        let store = Store::init(dir.path()).expect("init store");
        (dir, store)
    }

    #[test]
    fn init_creates_layout_and_open_validates_version() {
        let (dir, store) = test_store();
        assert_eq!(
            fs::read_to_string(store.root().join(VERSION_FILE)).expect("version"),
            format!("{STORE_VERSION}\n")
        );
        for relative in ["objects", "manifests", "slices", "index/stat", "gc", "tmp"] {
            assert!(store.root().join(relative).is_dir(), "{relative} missing");
        }
        let reopened = Store::open(dir.path()).expect("reopen");
        assert_eq!(reopened.root(), store.root());

        fs::write(store.root().join(VERSION_FILE), "xh-checkpoint-store/999\n")
            .expect("corrupt version");
        assert!(matches!(
            Store::open(dir.path()),
            Err(StoreError::VersionMismatch { .. })
        ));
    }

    #[test]
    fn open_rejects_missing_version() {
        let dir = tempfile::tempdir().expect("tempdir");
        assert!(matches!(
            Store::open(dir.path()),
            Err(StoreError::VersionMissing { .. })
        ));
    }

    #[test]
    fn root_id_dir_escapes_unsafe_values() {
        assert_eq!(root_id_dir("workspace-1.local"), "workspace-1.local");
        assert_eq!(root_id_dir(".."), {
            let digest = crate::checkpoint_store::sha256_hex_bytes(b"..");
            format!("h-{}", &digest[..16])
        });
        assert_eq!(root_id_dir("."), {
            let digest = crate::checkpoint_store::sha256_hex_bytes(b".");
            format!("h-{}", &digest[..16])
        });
        let long = "a".repeat(65);
        let expected = {
            let digest = crate::checkpoint_store::sha256_hex_bytes(long.as_bytes());
            format!("h-{}", &digest[..16])
        };
        assert_eq!(root_id_dir(&long), expected);
        assert!(root_id_dir("root id with spaces").starts_with("h-"));
    }

    #[test]
    fn sharded_paths_match_layout() {
        let (_dir, store) = test_store();
        let hash = format!("{:064x}", 0xabu8);
        let blob = store.blob_path(&hash);
        assert!(
            blob.ends_with(
                Path::new("objects")
                    .join(&hash[0..2])
                    .join(&hash[2..4])
                    .join(&hash)
            )
        );
        let manifest = store.manifest_path(&hash);
        assert!(
            manifest.ends_with(
                Path::new("manifests")
                    .join(&hash[0..2])
                    .join(&hash[2..4])
                    .join(format!("{hash}.json"))
            )
        );
        assert!(
            store
                .slice_dir("ws-1")
                .ends_with(Path::new("slices").join("ws-1"))
        );
        assert!(
            store
                .stat_cache_path("ws-1")
                .ends_with(Path::new("index").join("stat").join("ws-1.json"))
        );
    }

    #[test]
    fn second_lock_in_same_process_is_busy() {
        let (_dir, store) = test_store();
        let first = store.lock().expect("first lock");
        assert!(matches!(
            StoreLock::acquire(&store),
            Err(StoreError::Busy { .. })
        ));
        drop(first);
        assert!(StoreLock::acquire(&store).is_ok());
    }

    #[test]
    fn root_leases_are_independent_and_global_gc_lock_is_separate() {
        let (_dir, store) = test_store();
        let a = store.lock_root("root-a").expect("root a");
        let b = store.lock_root("root-b").expect("root b");
        let gc = store.lock_gc().expect("global gc");
        assert!(store.lock_gc().is_err(), "second GC lock must be busy");
        assert!(
            store.lock_root("root-a").is_err(),
            "same root lease must be busy"
        );
        drop(a);
        assert!(store.lock_root("root-a").is_ok());
        drop(b);
        drop(gc);
        assert!(store.lock_gc().is_ok());
    }

    #[test]
    fn lock_owner_staleness_handles_pid_reuse() {
        let owner = LockOwner {
            pid: std::process::id(),
            created_at_ms: 100,
            process_start_token: Some(111),
        };
        assert!(!owner.looks_stale(Some(111)), "same process is live");
        assert!(owner.looks_stale(Some(222)), "PID reused by newer process");
        assert!(owner.looks_stale(None), "process vanished");
        let unknown = LockOwner {
            pid: 1,
            created_at_ms: 100,
            process_start_token: None,
        };
        assert!(unknown.looks_stale(Some(111)));
    }

    #[test]
    fn stale_lock_file_is_reported_and_reacquired() {
        let (_dir, store) = test_store();
        let stale = LockOwner {
            // A PID that is not this test process. The OS lock is free because
            // no process holds it, which is exactly the crash-recovery shape.
            pid: u32::MAX,
            created_at_ms: 1,
            process_start_token: Some(0xdead_beef),
        };
        fs::write(
            store.lock_path(),
            serde_json::to_vec(&stale).expect("encode stale owner"),
        )
        .expect("write stale lock");

        let owner = store.lock_owner().expect("read owner").expect("owner");
        assert!(owner.looks_stale(process_start_token(owner.pid)));
        assert!(StoreLock::acquire(&store).is_ok());
        let refreshed = store.lock_owner().expect("read owner").expect("owner");
        assert_eq!(refreshed.pid, std::process::id());
    }

    /// Child process entry used by the crash-release test below. It is
    /// `#[ignore]` so the normal suite never runs it; the parent invokes this
    /// exact test in a child process with `--ignored`.
    #[test]
    #[ignore = "helper for lock_is_released_when_holder_process_dies"]
    fn lock_holder_helper() {
        let store_root = std::env::var("XIHE_CHECKPOINT_LOCK_STORE").expect("store env");
        let ready = std::env::var("XIHE_CHECKPOINT_LOCK_READY").expect("ready env");
        let store = Store::open(store_root).expect("open store");
        let _lock = store.lock().expect("acquire lock");
        fs::write(ready, b"ready").expect("ready file");
        std::thread::sleep(Duration::from_secs(60));
    }

    #[test]
    fn lock_is_released_when_holder_process_dies() {
        let (dir, store) = test_store();
        let ready = dir.path().join("lock-holder-ready");
        let exe = std::env::current_exe().expect("current exe");
        let mut child = Command::new(exe)
            .args([
                "--exact",
                "checkpoint_store::store::tests::lock_holder_helper",
                "--ignored",
                "--nocapture",
            ])
            .env("XIHE_CHECKPOINT_LOCK_STORE", store.root())
            .env("XIHE_CHECKPOINT_LOCK_READY", &ready)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn lock holder");

        let ready_deadline = Instant::now() + Duration::from_secs(10);
        while !ready.exists() && Instant::now() < ready_deadline {
            if let Some(status) = child.try_wait().expect("try_wait holder") {
                panic!("lock holder exited before ready: {status}");
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(ready.exists(), "lock holder did not signal ready");

        let busy = StoreLock::acquire(&store).expect_err("second process must be busy");
        assert!(matches!(busy, StoreError::Busy { .. }));

        child.kill().expect("kill lock holder");
        child.wait().expect("wait for killed holder");

        // OS releases the lock on process death. Retry briefly for Windows
        // teardown; the leftover `lock` file itself must not block.
        let release_deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match StoreLock::acquire(&store) {
                Ok(lock) => {
                    drop(lock);
                    break;
                }
                Err(StoreError::Busy { .. }) if Instant::now() < release_deadline => {
                    std::thread::sleep(Duration::from_millis(20));
                }
                Err(other) => panic!("lock was not released after crash: {other}"),
            }
        }
        let owner = store.lock_owner().expect("read owner").expect("owner");
        assert_eq!(owner.pid, std::process::id());
    }
}
