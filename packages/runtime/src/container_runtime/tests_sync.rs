    #[test]
    fn retain_sync_output_keeps_small_output_untouched() {
        let tmp = TempDir::new().unwrap();
        let (stdout, stderr, artifact, stdout_cut, stderr_cut) =
            retain_sync_output(tmp.path(), "ws-1", b"ok\n", b"", 4096);
        assert_eq!(stdout, "ok\n");
        assert_eq!(stderr, "");
        assert!(artifact.is_none(), "in-threshold output needs no bundle");
        assert!(!stdout_cut && !stderr_cut);
        assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
    }

    #[test]
    fn retain_sync_output_writes_full_bundle_and_cuts_wire_on_overflow() {
        let tmp = TempDir::new().unwrap();
        let big = vec![b'x'; 4096 + 2048];
        let (stdout, stderr, artifact, stdout_cut, stderr_cut) =
            retain_sync_output(tmp.path(), "ws-1", &big, b"tail-err", 4096);
        let artifact = artifact.expect("over-limit output must produce a ref (B3 regression)");
        assert!(stdout_cut && !stderr_cut);
        assert!(stdout.starts_with(&"x".repeat(4096)));
        assert!(stdout.ends_with("[truncated to 4096 bytes]"));
        assert_eq!(stderr, "tail-err");

        let dir = tmp.path().join(&artifact);
        assert_eq!(
            std::fs::read(dir.join("stdout")).unwrap(),
            big,
            "bundle must retain the full captured bytes, not the wire preview"
        );
        assert_eq!(std::fs::read(dir.join("stderr")).unwrap(), b"tail-err");
        assert_eq!(
            std::fs::read_to_string(dir.join("meta")).unwrap(),
            "succeeded"
        );
        assert_eq!(
            std::fs::read_to_string(dir.join("workspace_id")).unwrap(),
            "ws-1"
        );
        assert!(
            !dir.join("command").exists(),
            "bundle 判别物缺失 command——不得被 list_background_processes 当成 job"
        );
    }

    #[test]
    fn retain_sync_output_aligns_stderr_to_the_same_threshold() {
        // stderr is truncated at the same threshold as stdout and flagged explicitly.
        let tmp = TempDir::new().unwrap();
        let big_err = vec![b'e'; 4096 + 10];
        let (stdout, stderr, artifact, stdout_cut, stderr_cut) =
            retain_sync_output(tmp.path(), "ws-1", b"fine", &big_err, 4096);
        assert!(
            !stdout_cut && stderr_cut,
            "stderr truncation must be explicit"
        );
        assert!(stderr.starts_with(&"e".repeat(4096)));
        assert!(stderr.ends_with("[truncated to 4096 bytes]"));
        assert_eq!(stdout, "fine");
        assert!(artifact.is_some());
    }

    #[test]
    fn retain_wire_preview_never_splits_multibyte_chars() {
        let tmp = TempDir::new().unwrap();
        let text = "汉".repeat(3000); // 9000 bytes > 4096
        let (stdout, _, _, stdout_cut, _) =
            retain_sync_output(tmp.path(), "ws-1", text.as_bytes(), b"", 4096);
        assert!(stdout_cut);
        assert!(
            !stdout.contains('\u{fffd}'),
            "wire preview must stay on a UTF-8 boundary: {stdout:?}"
        );
        // limit=4096 落在第二个「汉」(3B) 中间 → 回退到 4095 字节边界。
        assert!(stdout.ends_with("[truncated to 4095 bytes]"));
    }

    #[test]
    fn write_sync_artifact_fails_when_bundle_slots_are_exhausted() {
        let tmp = TempDir::new().unwrap();
        for i in 0..JOB_DIR_SLOTS {
            std::fs::create_dir_all(tmp.path().join(format!("bundle-{i}"))).unwrap();
        }
        let (stdout, _, artifact, stdout_cut, _) =
            retain_sync_output(tmp.path(), "ws-1", &vec![b'x'; 5000], b"", 4096);
        assert!(stdout_cut, "truncation stays explicit even without a ref");
        assert!(
            artifact.is_none(),
            "exhausted bundle slots must fail open (flags, no ref), never a half bundle"
        );
        assert!(stdout.ends_with("[truncated to 4096 bytes]"));
    }

    #[test]
    fn retain_sync_output_reports_failure_when_bundle_root_unusable() {
        let tmp = TempDir::new().unwrap();
        let root_file = tmp.path().join("root-is-a-file");
        std::fs::write(&root_file, b"not a dir").unwrap();
        let (stdout, _, artifact, stdout_cut, _) =
            retain_sync_output(&root_file, "ws-1", &vec![b'x'; 5000], b"", 4096);
        assert!(
            stdout_cut && artifact.is_none(),
            "IO failure → 显式无引用截断"
        );
        assert!(stdout.ends_with("[truncated to 4096 bytes]"));
    }

    #[test]
    fn list_jobs_and_budget_ignore_sync_bundle_dirs() {
        let tmp = TempDir::new().unwrap();
        let bundle =
            write_sync_artifact(tmp.path(), "ws-1", b"out", b"err").expect("bundle should write");
        let job = tmp.path().join("job-1");
        std::fs::create_dir_all(&job).unwrap();
        std::fs::write(job.join("command"), "sleep 1").unwrap();
        std::fs::write(job.join("meta"), "succeeded").unwrap();

        let jobs = list_jobs_at(tmp.path()).unwrap();
        assert_eq!(jobs.len(), 1, "bundle must not appear as a background job");
        assert_eq!(jobs[0].job_id, "job-1");
        assert_eq!(
            count_background_jobs(tmp.path()),
            1,
            "bundles must not consume background job slots"
        );
        assert!(
            is_safe_job_id(&bundle),
            "bundle id must be an opaque safe ref"
        );
    }

    #[test]
    fn read_command_output_page_scopes_to_own_workspace() {
        let tmp = TempDir::new().unwrap();
        let id = write_sync_artifact(tmp.path(), "ws-1", b"hello", b"err-out").unwrap();

        let page = read_command_output_page(tmp.path(), &id, "stderr", None, None, "ws-1").unwrap();
        assert_eq!(page["available"], true);
        assert_eq!(page["stream"], "stderr");
        assert_eq!(page["data"], "err-out");
        assert_eq!(page["sizeBytes"], 7);

        let err = read_command_output_page(tmp.path(), &id, "stdout", None, None, "ws-2")
            .expect_err("cross-workspace read must be rejected");
        assert!(
            err.to_string().contains("not readable from this workspace"),
            "{err}"
        );
    }

    #[test]
    fn read_command_output_page_rejects_workspace_id_missing_bundle() {
        // A bundle directory missing workspace_id fails closed.
        let tmp = TempDir::new().unwrap();
        let dir = tmp.path().join("orphan-1");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("stdout"), b"data").unwrap();
        let err = read_command_output_page(tmp.path(), "orphan-1", "stdout", None, None, "ws-1")
            .expect_err("missing owner must fail closed");
        assert!(
            err.to_string().contains("not readable from this workspace"),
            "{err}"
        );
    }

    #[test]
    fn read_command_output_page_reports_missing_bundle_as_explicit_unavailable() {
        let tmp = TempDir::new().unwrap();
        let page =
            read_command_output_page(tmp.path(), "gone-1", "stdout", None, None, "ws-1").unwrap();
        assert_eq!(page["available"], false);
        assert_eq!(page["reason"], "job_missing");
    }

    #[test]
    fn read_command_output_page_rejects_unknown_stream_and_bad_id() {
        let tmp = TempDir::new().unwrap();
        let id = write_sync_artifact(tmp.path(), "ws-1", b"out", b"err").unwrap();
        let err = read_command_output_page(tmp.path(), &id, "stdin", None, None, "ws-1")
            .expect_err("unknown stream must be rejected");
        assert!(err.to_string().contains("invalid stream"), "{err}");
        let err = read_command_output_page(tmp.path(), "../escape", "stdout", None, None, "ws-1")
            .expect_err("path traversal id must be rejected");
        assert!(err.to_string().contains("invalid artifact id"), "{err}");
    }

    #[test]
    fn read_command_output_page_paginates_with_byte_offset() {
        let tmp = TempDir::new().unwrap();
        let id = write_sync_artifact(tmp.path(), "ws-1", b"hello", b"").unwrap();
        let page =
            read_command_output_page(tmp.path(), &id, "stdout", Some(1), Some(3), "ws-1").unwrap();
        assert_eq!(page["data"], "ell");
        assert_eq!(page["offset"], 1);
        assert_eq!(page["nextOffset"], 4);
        assert_eq!(page["sizeBytes"], 5);
        assert_eq!(page["truncated"], false);
    }

    #[test]
    fn read_command_output_page_flags_capped_bundle_as_truncated() {
        let tmp = TempDir::new().unwrap();
        let id = write_sync_artifact(tmp.path(), "ws-1", &vec![b'z'; JOB_CAP], b"").unwrap();
        let page = read_command_output_page(tmp.path(), &id, "stdout", None, None, "ws-1").unwrap();
        assert_eq!(page["sizeBytes"], JOB_CAP as u64);
        assert_eq!(
            page["truncated"], true,
            "JOB_CAP-capped retained output must report truncated"
        );
    }
