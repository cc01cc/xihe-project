    #[test]
    fn sync_bundle_is_reclaimed_by_ttl_cleanup() {
        // 判别物保证：meta=succeeded（非 running）→ 不进运行保护，按 TTL 回收。
        let tmp = TempDir::new().unwrap();
        let id = write_sync_artifact(tmp.path(), "ws-1", b"out", b"err").unwrap();
        let dir = tmp.path().join(&id);
        let fresh_cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| {
            panic!("bundle must never probe process liveness")
        })
        .unwrap();
        assert_eq!(
            fresh_cleaned, 0,
            "fresh bundle must survive a 900s TTL sweep"
        );
        assert!(dir.exists(), "fresh bundle must survive a 900s TTL sweep");

        // 伪造成过期（写伪 mtime）：复用 write_fake_job 的老化语义。
        // 注意：老化后不得再写该目录内任何文件——TTL 按目录内最新文件 mtime 计。
        let aged = write_fake_job(tmp.path(), "bundle-aged", "succeeded", None, 86400);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| false).unwrap();
        assert_eq!(
            cleaned, 1,
            "aged bundle must be reclaimed with its job dirs"
        );
        assert!(!aged.exists());
        assert!(
            tmp.path().join(&id).exists(),
            "fresh bundle must not be swept with the aged one"
        );
    }

    #[test]
    fn concurrent_read_during_rewrite_and_cleanup_never_yields_partial_page() {
        // The read side sees only three states: complete old page, complete new page,
        // or explicit unavailable. A race never yields a silent half page.
        use std::sync::atomic::{AtomicBool, Ordering};
        use std::sync::{Arc, Mutex, mpsc};

        let tmp = TempDir::new().unwrap();
        let root = tmp.path().to_path_buf();
        let page_a: Vec<u8> = [b"PAGE-A:".to_vec(), vec![b'a'; 3000]].concat();
        let page_b: Vec<u8> = [b"PAGE-B:".to_vec(), vec![b'b'; 5000]].concat();
        let id = write_sync_artifact(&root, "ws-1", &page_a, b"err").unwrap();

        let stop = Arc::new(AtomicBool::new(false));
        let observations: Arc<Mutex<Vec<serde_json::Value>>> = Arc::new(Mutex::new(Vec::new()));
        let (ready_tx, ready_rx) = mpsc::channel::<()>();

        let reader_stop = Arc::clone(&stop);
        let reader_obs = Arc::clone(&observations);
        let reader_root = root.clone();
        let reader_id = id.clone();
        let reader = std::thread::spawn(move || {
            let mut notified = false;
            loop {
                // 有效 id：读取永不 Err——目录/文件缺失走结构化 available:false。
                let page = read_job_output_json_at(&reader_root, &reader_id, "stdout", None, None)
                    .expect("valid artifact id must never error the read path");
                let mut guard = reader_obs.lock().unwrap();
                let first = guard.len();
                guard.push(page);
                drop(guard);
                if !notified && first == 0 {
                    notified = true;
                    let _ = ready_tx.send(());
                }
                if reader_stop.load(Ordering::Relaxed) {
                    break;
                }
            }
        });

        // 显式同步（无固定 sleep）：确认读线程已产生首个观测后再进入竞态窗口。
        ready_rx
            .recv_timeout(std::time::Duration::from_secs(10))
            .expect("reader must produce an observation within the timeout");

        // 竞态窗口 1：原子换名重写（模拟 head -c 封顶的 tmp+mv 模式）。
        for i in 0..50 {
            let bytes = if i % 2 == 0 { &page_b } else { &page_a };
            let tmp_file = root.join(&id).join("stdout.tmp");
            std::fs::write(&tmp_file, bytes).unwrap();
            std::fs::rename(&tmp_file, root.join(&id).join("stdout")).unwrap();
        }

        // 竞态窗口 2：老化全部文件后跑 TTL 清理（读线程仍在循环读）。
        for entry in std::fs::read_dir(root.join(&id)).unwrap() {
            let path = entry.unwrap().path();
            if path.is_file() {
                let file = std::fs::File::options().write(true).open(&path).unwrap();
                file.set_modified(
                    std::time::SystemTime::now() - std::time::Duration::from_secs(86400),
                )
                .unwrap();
            }
        }
        let removed = cleanup_expired_jobs_with(&root, 900, |_pid| false).unwrap();

        // Stop the reader thread before asserting so a failed assertion cannot
        // leave a spinning thread behind.
        stop.store(true, Ordering::Relaxed);
        reader.join().unwrap();

        assert_eq!(removed, 1, "aged bundle must be reclaimed");

        // 确定性收尾断言：清理后的读 = 显式 unavailable，不是空成功。
        let after = read_job_output_json_at(&root, &id, "stdout", None, None).unwrap();
        assert_eq!(after["available"], false);
        assert_eq!(after["reason"], "job_missing");

        let seen = observations.lock().unwrap();
        assert!(!seen.is_empty(), "concurrent observations must exist");
        for page in seen.iter() {
            if page["available"] == true {
                let data = page["data"].as_str().unwrap();
                let full_a = String::from_utf8_lossy(&page_a);
                let full_b = String::from_utf8_lossy(&page_b);
                assert!(
                    data == full_a.as_ref() || data == full_b.as_ref(),
                    "partial page observed: {} bytes (expected {} or {})",
                    data.len(),
                    full_a.len(),
                    full_b.len()
                );
                assert_eq!(page["sizeBytes"].as_u64().unwrap() as usize, data.len());
                assert_eq!(page["offset"].as_u64().unwrap(), 0);
                assert_eq!(page["nextOffset"].as_u64().unwrap() as usize, data.len());
            } else {
                let reason = page["reason"].as_str().unwrap();
                assert!(
                    reason == "job_missing" || reason == "output_missing",
                    "unavailable must be explicit, got {reason}"
                );
            }
        }
    }

    #[test]
    fn cleanup_keeps_running_job_even_when_expired() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-running", "running", Some("4321"), 86400);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| true).unwrap();
        assert_eq!(cleaned, 0);
        assert!(job.join("meta").exists());
    }

    #[test]
    fn cleanup_keeps_running_job_without_readable_pid() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-unknown", "running", None, 86400);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| false).unwrap();
        assert_eq!(cleaned, 0);
        assert!(job.exists());
    }

    #[test]
    fn cleanup_reclaims_expired_finished_job() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-done", "succeeded", None, 86400);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| false).unwrap();
        assert_eq!(cleaned, 1);
        assert!(!job.exists());
    }

    #[test]
    fn cleanup_keeps_recent_finished_job() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-recent", "succeeded", None, 3);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| false).unwrap();
        assert_eq!(cleaned, 0);
        assert!(job.exists());
    }

    #[test]
    fn cleanup_treats_dead_pid_as_finished() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-dead", "running", Some("99999999"), 86400);
        let cleaned = cleanup_expired_jobs_with(tmp.path(), 900, |_pid| false).unwrap();
        assert_eq!(cleaned, 1);
        assert!(!job.exists());
    }

    // ── Abort signal: must latch, and stay safe with no process group ────────

    #[test]
    fn oneshot_abort_signal_is_latched_and_safe_without_pgid() {
        register_oneshot_pgid(None);
        assert!(!abort_requested(), "abort must start unset in this binary");
        mark_oneshot_aborted("test frame");
        assert!(abort_requested());
        // Second abort is a no-op and must not panic when no group is registered.
        mark_oneshot_aborted("duplicate frame");
        assert!(abort_requested());
    }

    // ── Background-job run limit ─────────────────────────────────────────────

    #[test]
    fn job_timeout_defaults_to_sixty_minutes_and_zero_opts_out() {
        assert_eq!(resolve_job_timeout(None), 60 * 60);
        assert_eq!(resolve_job_timeout(Some(0)), 0, "explicit 0 = no limit");
        assert_eq!(resolve_job_timeout(Some(120)), 120);
    }

    #[test]
    fn enforce_job_timeouts_kills_only_overdue_running_jobs() {
        let tmp = TempDir::new().unwrap();
        let now = chrono::Utc::now();

        let overdue = write_fake_job(tmp.path(), "job-overdue", "running", Some("4321"), 0);
        std::fs::write(overdue.join("timeout_secs"), "2").unwrap();
        std::fs::write(
            overdue.join("started_at"),
            (now - chrono::Duration::seconds(30)).to_rfc3339(),
        )
        .unwrap();

        let fresh = write_fake_job(tmp.path(), "job-fresh", "running", Some("4321"), 0);
        std::fs::write(fresh.join("timeout_secs"), "600").unwrap();
        std::fs::write(fresh.join("started_at"), now.to_rfc3339()).unwrap();

        let unlimited = write_fake_job(tmp.path(), "job-unlimited", "running", Some("4321"), 0);
        std::fs::write(
            unlimited.join("started_at"),
            (now - chrono::Duration::seconds(3600)).to_rfc3339(),
        )
        .unwrap();

        let finished = write_fake_job(tmp.path(), "job-done", "succeeded", None, 0);
        std::fs::write(finished.join("timeout_secs"), "2").unwrap();
        std::fs::write(
            finished.join("started_at"),
            (now - chrono::Duration::seconds(60)).to_rfc3339(),
        )
        .unwrap();

        let killed: std::sync::Mutex<Vec<i32>> = std::sync::Mutex::new(Vec::new());
        let enforced = enforce_job_timeouts_with(
            tmp.path(),
            now,
            |_pid| true,
            |pid| killed.lock().unwrap().push(pid),
        )
        .unwrap();

        assert_eq!(enforced, vec!["job-overdue".to_string()]);
        assert_eq!(*killed.lock().unwrap(), vec![4321]);
        assert_eq!(
            std::fs::read_to_string(overdue.join("meta"))
                .unwrap()
                .trim(),
            "timeout"
        );
        assert_eq!(
            std::fs::read_to_string(fresh.join("meta")).unwrap().trim(),
            "running",
            "a job inside its limit must not be terminated"
        );
        assert_eq!(
            std::fs::read_to_string(unlimited.join("meta"))
                .unwrap()
                .trim(),
            "running",
            "a job without a limit (or timeout 0) must not be terminated"
        );
        assert_eq!(
            std::fs::read_to_string(finished.join("meta"))
                .unwrap()
                .trim(),
            "succeeded",
            "finished jobs are not touched"
        );
    }

    // ── Paused time does not count toward the run limit ──────────────────────

    #[test]
    fn paused_seconds_are_subtracted_from_runtime_budget() {
        let tmp = TempDir::new().unwrap();
        let now = chrono::Utc::now();

        let job = write_fake_job(tmp.path(), "job-paused", "running", Some("4321"), 0);
        std::fs::write(job.join("timeout_secs"), "60").unwrap();
        std::fs::write(
            job.join("started_at"),
            (now - chrono::Duration::seconds(100)).to_rfc3339(),
        )
        .unwrap();
        std::fs::write(job.join("paused_total_secs"), "50").unwrap();

        let killed: std::sync::Mutex<Vec<i32>> = std::sync::Mutex::new(Vec::new());
        let enforced = enforce_job_timeouts_with(
            tmp.path(),
            now,
            |_pid| true,
            |pid| killed.lock().unwrap().push(pid),
        )
        .unwrap();

        assert!(
            enforced.is_empty(),
            "50s of 100s was paused; still inside 60s budget"
        );
        assert_eq!(
            std::fs::read_to_string(job.join("meta")).unwrap().trim(),
            "running"
        );

        // 清零暂停抵扣后立即到点
        std::fs::write(job.join("paused_total_secs"), "0").unwrap();
        let enforced = enforce_job_timeouts_with(
            tmp.path(),
            now,
            |_pid| true,
            |pid| killed.lock().unwrap().push(pid),
        )
        .unwrap();
        assert_eq!(enforced, vec!["job-paused".to_string()]);
    }

    #[test]
    fn pause_mark_and_resume_accumulate_total_paused_seconds() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-1", "running", Some("4321"), 0);
        let t0 = chrono::Utc::now();

        let marked = mark_jobs_paused_at(tmp.path(), t0, |_pid| true).unwrap();
        assert_eq!(marked, 1);
        assert!(job.join("paused_at").exists());
        // 重复标记不叠加
        assert_eq!(mark_jobs_paused_at(tmp.path(), t0, |_pid| true).unwrap(), 0);

        let t1 = t0 + chrono::Duration::seconds(30);
        assert_eq!(resume_jobs_paused_at(tmp.path(), t1).unwrap(), 1);
        assert!(!job.join("paused_at").exists());
        assert_eq!(
            std::fs::read_to_string(job.join("paused_total_secs"))
                .unwrap()
                .trim(),
            "30"
        );

        // 再暂停 10s 累计到 40
        let t2 = t1 + chrono::Duration::seconds(5);
        mark_jobs_paused_at(tmp.path(), t2, |_pid| true).unwrap();
        resume_jobs_paused_at(tmp.path(), t2 + chrono::Duration::seconds(10)).unwrap();
        assert_eq!(
            std::fs::read_to_string(job.join("paused_total_secs"))
                .unwrap()
                .trim(),
            "40"
        );
    }
