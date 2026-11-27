    #[test]
    fn background_wrapper_keeps_user_values_out_of_shell_script() {
        let command = r#"printf '%s' "$1""#;
        let argument = "value; touch injected-file".to_string();
        let wrapper_args = background_wrapper_args(
            Path::new("/tmp/job with spaces"),
            command,
            std::slice::from_ref(&argument),
        );

        assert_eq!(wrapper_args[2], OsString::from(BACKGROUND_JOB_WRAPPER));
        assert_eq!(wrapper_args[5], OsString::from(command));
        assert_eq!(wrapper_args[6], OsString::from(argument));
        assert!(!wrapper_args[2].to_string_lossy().contains("injected-file"));
    }

    #[test]
    fn apply_patch_rolls_back_previous_files_when_later_write_fails() {
        let tmp = TempDir::new().expect("temporary workspace");
        let workspace = tmp.path().join("workspace");
        std::fs::create_dir_all(&workspace).unwrap();
        std::fs::write(workspace.join("first.txt"), "before").unwrap();
        std::fs::write(workspace.join("blocked"), "not a directory").unwrap();

        let patches = vec![
            serde_json::json!({
                "path": "first.txt",
                "expectedHash": sha256_hex(b"before"),
                "hunks": [{"before": "before", "after": "after"}]
            }),
            serde_json::json!({
                "path": "blocked/second.txt",
                "expectedHash": "",
                "hunks": [{"before": "", "after": "new file"}]
            }),
        ];

        assert!(apply_patch_at(&workspace, &patches).is_err());
        assert_eq!(
            std::fs::read_to_string(workspace.join("first.txt")).unwrap(),
            "before"
        );
        assert!(!workspace.join("blocked/second.txt").exists());
    }

    #[test]
    fn apply_patch_bounds_unified_diff_output() {
        let tmp = TempDir::new().expect("temporary workspace");
        let workspace = tmp.path().join("workspace");
        let original = "before";
        let replacement = "x\n".repeat(PATCH_DIFF_MAX_BYTES / 2);
        std::fs::create_dir_all(&workspace).unwrap();
        std::fs::write(workspace.join("large.txt"), original).unwrap();

        let patches = vec![serde_json::json!({
            "path": "large.txt",
            "expectedHash": sha256_hex(original.as_bytes()),
            "hunks": [{"before": original, "after": replacement}]
        })];
        let result = apply_patch_at(&workspace, &patches).expect("large patch should apply");

        assert!(result.diff.len() <= PATCH_DIFF_MAX_BYTES);
        assert!(result.diff.contains("diff truncated"));
    }

