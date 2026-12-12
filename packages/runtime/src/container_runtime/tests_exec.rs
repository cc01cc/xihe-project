    #[cfg(unix)]
    #[tokio::test]
    async fn background_job_detaches_and_completes_metadata_asynchronously() {
        let tmp = TempDir::new().expect("temporary job directory");
        let started = Instant::now();
        let job_id = start_background_job_at(tmp.path(), "sleep 2", Vec::new(), 0)
            .await
            .expect("background job should spawn");
        let job_path = tmp.path().join(&job_id);

        assert!(
            started.elapsed() < Duration::from_secs(1),
            "detached start waited for the child: {:?}",
            started.elapsed()
        );
        assert_eq!(
            std::fs::read_to_string(job_path.join("meta"))
                .unwrap()
                .trim(),
            "running"
        );
        let pid = std::fs::read_to_string(job_path.join("pid")).unwrap();
        assert!(!pid.trim().is_empty());
        assert!(
            std::process::Command::new("kill")
                .args(["-0", pid.trim()])
                .status()
                .unwrap()
                .success(),
            "detached process should still be alive"
        );
        assert!(!job_path.join("exit").exists());

        for _ in 0..30 {
            if job_path.join("exit").exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }

        assert_eq!(
            std::fs::read_to_string(job_path.join("exit"))
                .unwrap()
                .trim(),
            "0"
        );
        assert_eq!(
            std::fs::read_to_string(job_path.join("meta"))
                .unwrap()
                .trim(),
            "succeeded"
        );
        assert!(job_path.join("stdout").exists());
        assert!(job_path.join("stderr").exists());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn background_job_passes_arguments_without_shell_injection() {
        let tmp = TempDir::new().expect("temporary job directory");
        let marker = tmp.path().join("injected");
        let argument = format!("safe; touch {}", marker.display());
        let job_id =
            start_background_job_at(tmp.path(), r#"printf '%s' "$1""#, vec![argument.clone()], 0)
                .await
                .expect("background job should spawn");
        let job_path = tmp.path().join(&job_id);

        for _ in 0..20 {
            if job_path.join("exit").exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }

        assert_eq!(
            std::fs::read_to_string(job_path.join("stdout")).unwrap(),
            argument
        );
        assert!(
            !marker.exists(),
            "argument text was interpreted as shell syntax"
        );
        assert_eq!(
            std::fs::read_to_string(job_path.join("exit"))
                .unwrap()
                .trim(),
            "0"
        );
    }

    // ── Zombies must not count as alive (root cause of real cancels failing) ─

    #[cfg(unix)]
    #[test]
    fn process_group_alive_ignores_zombies() {
        use std::os::unix::process::CommandExt;

        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .process_group(0)
            .spawn()
            .expect("spawn sleep in its own process group");
        let pid = child.id() as i32;
        assert!(
            process_group_alive(pid),
            "live process group must read alive"
        );

        let _ = std::process::Command::new("sh")
            .arg("-c")
            .arg(format!("/bin/kill -9 -- -{pid} 2>/dev/null"))
            .status();
        std::thread::sleep(Duration::from_millis(200));
        // 未 wait() 的子进程此刻是僵尸：`kill -0` 会成功，但必须判为已终止。
        assert!(
            !process_group_alive(pid),
            "zombie process group must not read alive"
        );
        let _ = child.wait();
    }

    // ── Byte-limit truncation must stay UTF-8 safe ───────────────────────────

    #[test]
    fn truncate_keeps_short_output_verbatim() {
        let (text, truncated) = truncate_utf8_safe("hello", 4096);
        assert_eq!(text, "hello");
        assert!(!truncated);
    }

    #[test]
    fn truncate_marks_byte_limit() {
        let input = "a".repeat(100);
        let (text, truncated) = truncate_utf8_safe(&input, 10);
        assert!(truncated);
        assert_eq!(text, format!("{}\n[truncated to 10 bytes]", "a".repeat(10)));
    }

    #[test]
    fn truncate_never_splits_multibyte_chars() {
        // 每个汉字 3 字节：limit=4 落在第二个字中间，必须回退到 3 字节边界。
        let input = "汉字内容";
        let (text, truncated) = truncate_utf8_safe(input, 4);
        assert!(truncated);
        assert!(text.starts_with("汉"), "got {text:?}");
        assert!(
            !text.contains('\u{fffd}'),
            "must not split a char: {text:?}"
        );
        assert!(text.ends_with("[truncated to 3 bytes]"), "got {text:?}");
    }

    // ── Cleanup must not touch running jobs and must not use directory mtime ─

    fn write_fake_job(
        dir: &Path,
        job_id: &str,
        meta: &str,
        pid: Option<&str>,
        age_secs: u64,
    ) -> PathBuf {
        let job = dir.join(job_id);
        std::fs::create_dir_all(&job).unwrap();
        std::fs::write(job.join("meta"), format!("{meta}\n")).unwrap();
        if let Some(pid) = pid {
            std::fs::write(job.join("pid"), format!("{pid}\n")).unwrap();
        }
        std::fs::write(job.join("stdout"), b"out").unwrap();
        let stamp = std::time::SystemTime::now() - std::time::Duration::from_secs(age_secs);
        for f in ["meta", "pid", "stdout"] {
            let p = job.join(f);
            if p.exists() {
                std::fs::File::options()
                    .write(true)
                    .open(&p)
                    .unwrap()
                    .set_modified(stamp)
                    .unwrap();
            }
        }
        job
    }

    // ── Continue cursor and UTF-8 boundaries ─────────────────────────────────

    #[test]
    fn utf8_safe_chunk_rolls_back_to_rune_boundary() {
        let bytes = "你好abc".as_bytes(); // 3 + 3 + 1 + 1 + 1 = 9 bytes
        assert_eq!(utf8_safe_chunk(bytes, None, Some(4)), (0, 3));
        assert_eq!(utf8_safe_chunk(bytes, Some(3), Some(4)), (3, 7));
        // 畸形 offset（落在 rune 中部）向前对齐到最近边界
        assert_eq!(utf8_safe_chunk(bytes, Some(4), Some(2)), (6, 8));
        // 越过 EOF
        assert_eq!(utf8_safe_chunk(bytes, Some(99), None), (9, 9));
    }

    #[test]
    fn utf8_safe_chunk_handles_empty_input() {
        assert_eq!(utf8_safe_chunk(b"", None, None), (0, 0));
    }

    #[test]
    fn read_job_output_json_at_pages_without_splitting_runes() {
        let tmp = TempDir::new().unwrap();
        let job = write_fake_job(tmp.path(), "job-out", "running", Some("1234"), 0);
        std::fs::write(job.join("stdout"), "你好世界").unwrap();
        std::fs::write(job.join("stderr"), "错误").unwrap();

        let first =
            read_job_output_json_at(tmp.path(), "job-out", "stdout", None, Some(4)).unwrap();
        assert_eq!(first["available"], true);
        assert_eq!(first["data"], "你");
        assert_eq!(first["offset"], 0);
        assert_eq!(first["nextOffset"], 3);
        assert_eq!(first["sizeBytes"], 12);
        assert_eq!(first["jobStatus"], "running");

        let second = read_job_output_json_at(
            tmp.path(),
            "job-out",
            "stdout",
            first["nextOffset"].as_u64().map(|value| value as usize),
            Some(4),
        )
        .unwrap();
        assert_eq!(second["data"], "好");
        assert_eq!(second["nextOffset"], 6);

        let stderr = read_job_output_json_at(tmp.path(), "job-out", "stderr", None, None).unwrap();
        assert_eq!(stderr["data"], "错误");
    }

    #[test]
    fn job_info_serializes_to_background_process_contract() {
        let info = JobInfo {
            job_id: "job-1".to_string(),
            workspace_id: "ws-1".to_string(),
            command: "sleep 1".to_string(),
            status: "running".to_string(),
            pid: Some("42".to_string()),
            exit_code: None,
            created_at: "2026-09-18T00:00:00Z".to_string(),
            updated_at: None,
            stdout_preview: Some("out".to_string()),
            stderr_preview: Some("err".to_string()),
            timeout_secs: Some(600),
        };
        let value = serde_json::to_value(&info).unwrap();
        assert_eq!(value["workspaceId"], "ws-1");
        assert_eq!(value["timeoutSecs"], 600);
        let parsed: xihe_runtime::sandbox::BackgroundProcess =
            serde_json::from_value(value).expect("MCP BackgroundProcess contract must parse");
        assert_eq!(parsed.job_id, "job-1");
        assert_eq!(parsed.workspace_id, "ws-1");
        assert_eq!(parsed.stdout_preview.as_deref(), Some("out"));
    }

    #[test]
    fn read_job_output_json_at_reports_missing_job_without_error() {
        let tmp = TempDir::new().unwrap();
        let missing =
            read_job_output_json_at(tmp.path(), "job-missing", "stdout", None, None).unwrap();
        assert_eq!(missing["available"], false);
        assert_eq!(missing["reason"], "job_missing");
    }

    // ── Sync output: retained bundle and paged reads ─────────────────────────
