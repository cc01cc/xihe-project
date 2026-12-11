    #[test]
    fn test_resolve_path_accepts_subdir() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::create_dir(dir.path().join("sub")).unwrap();
        fs::write(dir.path().join("sub/file.md"), "data").unwrap();
        let result = resolve_read_path("sub/file.md", ws).unwrap();
        assert_eq!(
            result,
            fs::canonicalize(dir.path().join("sub/file.md")).unwrap()
        );
    }

    #[test]
    fn test_resolve_write_path_new_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let result = resolve_write_path("new_file.txt", ws).unwrap();
        assert_eq!(result, dir.path().join("new_file.txt"));
    }

    #[test]
    fn test_resolve_write_path_nested_new_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        fs::create_dir(dir.path().join("existing")).unwrap();

        let result = resolve_write_path("existing/new_file.txt", ws).unwrap();
        assert_eq!(result, dir.path().join("existing/new_file.txt"));
    }

    #[test]
    fn test_resolve_write_path_traversal_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let err = resolve_write_path("../outside", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));

        let err = resolve_write_path("foo/../../../outside", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[cfg(unix)]
    #[test]
    fn test_symlink_escape_rejected() {
        let dir = tempfile::tempdir().unwrap();
        std::os::unix::fs::symlink("/etc", dir.path().join("link-to-etc")).unwrap();

        let ws = dir.path().to_str().unwrap();
        let err = resolve_read_path("link-to-etc/shadow", ws).unwrap_err();
        assert!(
            matches!(err, RuntimeError::SymlinkEscape { .. }),
            "expected SymlinkEscape, got {err}"
        );
    }

    #[cfg(unix)]
    #[test]
    fn test_symlink_to_other_workspace_rejected() {
        let ws1 = tempfile::tempdir().unwrap();
        let ws2 = tempfile::tempdir().unwrap();
        fs::write(ws2.path().join("secret.txt"), "data").unwrap();

        std::os::unix::fs::symlink(ws2.path(), ws1.path().join("link-to-ws2")).unwrap();

        let ws = ws1.path().to_str().unwrap();
        let err = resolve_read_path("link-to-ws2/secret.txt", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::SymlinkEscape { .. }));
    }

    #[cfg(unix)]
    #[test]
    fn test_symlink_chain_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        fs::write(outside.path().join("secret"), "data").unwrap();

        std::os::unix::fs::symlink(outside.path(), dir.path().join("a")).unwrap();
        std::os::unix::fs::symlink(dir.path().join("a"), dir.path().join("b")).unwrap();

        let ws = dir.path().to_str().unwrap();
        let err = resolve_read_path("b/secret", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::SymlinkEscape { .. }));
    }

    #[cfg(unix)]
    #[test]
    fn test_write_path_parent_symlink_escape_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        std::os::unix::fs::symlink(outside.path(), dir.path().join("escape")).unwrap();

        let ws = dir.path().to_str().unwrap();
        let err = resolve_write_path("escape/newfile.txt", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::SymlinkEscape { .. }));
    }

    #[test]
    fn test_write_path_ancestor_outside_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let err = resolve_write_path("../outside/file.txt", ws).unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_read_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::write(dir.path().join("hello.txt"), "Hello, World!").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let content = rt.block_on(read_file("hello.txt", ws)).unwrap();
        assert_eq!(content, "Hello, World!");
    }

    #[test]
    fn test_read_file_absolute_rejected() {
        let rt = tokio::runtime::Runtime::new().unwrap();
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let result = rt.block_on(read_file("/etc/passwd", ws));
        assert!(result.is_err());
    }

    #[test]
    fn test_write_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(write_file("newfile.txt", "test content", ws))
            .unwrap();
        assert!(result.contains("Written"));
        assert!(result.contains("newfile.txt"));

        let content = fs::read_to_string(dir.path().join("newfile.txt")).unwrap();
        assert_eq!(content, "test content");
    }

    #[test]
    fn test_write_file_creates_parent_dirs() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(write_file("sub/dir/file.txt", "nested content", ws))
            .unwrap();

        let content = fs::read_to_string(dir.path().join("sub/dir/file.txt")).unwrap();
        assert_eq!(content, "nested content");
    }

    #[test]
    fn test_write_file_traversal_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt.block_on(write_file("../outside.txt", "data", ws));
        assert!(result.is_err());
    }

    #[test]
    fn test_write_file_expected_sha256_matches_and_conflicts() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("guarded.txt"), "before").unwrap();
        let expected = crate::checkpoint_store::sha256_hex_bytes(b"before");
        let rt = tokio::runtime::Runtime::new().unwrap();

        rt.block_on(write_file_checked(
            "guarded.txt",
            "after",
            ws,
            Some(&expected),
        ))
        .unwrap();
        assert_eq!(
            std::fs::read_to_string(dir.path().join("guarded.txt")).unwrap(),
            "after"
        );

        let error = rt
            .block_on(write_file_checked(
                "guarded.txt",
                "lost",
                ws,
                Some(&expected),
            ))
            .unwrap_err();
        assert!(matches!(error, RuntimeError::FileConflict { .. }));
        assert_eq!(
            std::fs::read_to_string(dir.path().join("guarded.txt")).unwrap(),
            "after"
        );
    }

    #[test]
    fn test_write_file_expected_sha256_never_overwrites_a_missing_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let expected = crate::checkpoint_store::sha256_hex_bytes(b"old");
        let rt = tokio::runtime::Runtime::new().unwrap();
        let error = rt
            .block_on(write_file_checked(
                "missing.txt",
                "new",
                ws,
                Some(&expected),
            ))
            .unwrap_err();
        assert!(matches!(error, RuntimeError::FileConflict { .. }));
        assert!(!dir.path().join("missing.txt").exists());
    }

    #[test]
    fn test_write_file_expected_sha256_must_be_hex() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let rt = tokio::runtime::Runtime::new().unwrap();
        let error = rt
            .block_on(write_file_checked("new.txt", "x", ws, Some("not-a-hash")))
            .unwrap_err();
        assert!(matches!(error, RuntimeError::InvalidPath(_)));
        assert!(!dir.path().join("new.txt").exists());
    }

    #[test]
    fn test_list_directory() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("a.txt"), "aaa").unwrap();
        fs::write(dir.path().join("b.txt"), "bbb").unwrap();
        fs::create_dir(dir.path().join("sub")).unwrap();

        let ws = dir.path().to_str().unwrap();
        let entries = list_directory(".", ws).unwrap();

        let names: Vec<&str> = entries.iter().map(|e| e.name.as_str()).collect();
        assert!(names.contains(&"a.txt"));
        assert!(names.contains(&"b.txt"));
        assert!(names.contains(&"sub"));
        assert_eq!(entries.len(), 3);
    }

    #[test]
    fn test_list_directory_not_a_dir() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::write(dir.path().join("file.txt"), "x").unwrap();

        let result = list_directory("file.txt", ws);
        assert!(result.is_err());
    }

    #[test]
    fn test_glob_pattern() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("readme.md"), "").unwrap();
        fs::write(dir.path().join("main.rs"), "").unwrap();
        fs::write(dir.path().join("lib.rs"), "").unwrap();
        fs::write(dir.path().join("Cargo.toml"), "").unwrap();

        let ws = dir.path().to_str().unwrap();
        let matches = glob_files("*.rs", ".", ws).unwrap();

        assert!(matches.contains(&"main.rs".to_string()));
        assert!(matches.contains(&"lib.rs".to_string()));
        assert!(!matches.contains(&"readme.md".to_string()));
        assert!(!matches.contains(&"Cargo.toml".to_string()));
    }

    #[test]
    fn test_grep_content() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(
            dir.path().join("app.rs"),
            "fn main() {\n    println!(\"Hello\");\n}\n",
        )
        .unwrap();
        fs::write(
            dir.path().join("lib.rs"),
            "pub fn greet() {\n    // noop\n}\n",
        )
        .unwrap();

        let ws = dir.path().to_str().unwrap();
        let results = grep_files("fn ", ".", ws).unwrap();

        assert_eq!(results.len(), 2);
        assert!(results.iter().any(|r| r.file == "app.rs"));
        assert!(results.iter().any(|r| r.file == "lib.rs"));
        assert!(results.iter().all(|r| r.content.contains("fn")));
    }

    #[test]
    fn test_grep_match_line_numbers() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(
            dir.path().join("test.txt"),
            "first line\nsecond line\nthird line\n",
        )
        .unwrap();

        let ws = dir.path().to_str().unwrap();
        let results = grep_files("second", ".", ws).unwrap();

        assert_eq!(results.len(), 1);
        assert_eq!(results[0].line, 2);
        assert_eq!(results[0].content, "second line");
    }

    #[test]
    fn test_get_file_info() {
        let dir = tempfile::tempdir().unwrap();
        let file_path = dir.path().join("info.txt");
        fs::write(&file_path, "metadata test").unwrap();

        let ws = dir.path().to_str().unwrap();
        let info = get_file_info("info.txt", ws).unwrap();

        assert_eq!(info.name, "info.txt");
        assert!(!info.is_dir);
        assert!(!info.is_symlink);
        assert!(info.size > 0);
        assert!(!info.modified.is_empty());
    }

    #[test]
    fn test_get_file_info_not_found() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let result = get_file_info("nonexistent.txt", ws);
        assert!(result.is_err());
    }

    #[test]
    fn test_edit_file_single_replace() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("test.txt"), "hello world").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(edit_file("test.txt", "world", "rust", false, ws))
            .unwrap();
        assert!(result.success);
        assert_eq!(result.replacements, 1);

        let content = std::fs::read_to_string(dir.path().join("test.txt")).unwrap();
        assert_eq!(content, "hello rust");
    }

    #[test]
    fn test_edit_file_no_match_error() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("test.txt"), "hello world").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt
            .block_on(edit_file("test.txt", "zzz", "rust", false, ws))
            .unwrap_err();
        assert!(matches!(err, RuntimeError::FileNotFound(_)));
    }

    #[test]
    fn test_edit_file_multiple_requires_replace_all() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("test.txt"), "a a a").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt
            .block_on(edit_file("test.txt", "a", "b", false, ws))
            .unwrap_err();
        assert!(matches!(err, RuntimeError::InvalidPath(_)));
    }

    #[test]
    fn test_edit_file_replace_all() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("test.txt"), "a a a").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(edit_file("test.txt", "a", "b", true, ws))
            .unwrap();
        assert!(result.success);
        assert_eq!(result.replacements, 3);

        let content = std::fs::read_to_string(dir.path().join("test.txt")).unwrap();
        assert_eq!(content, "b b b");
    }

    #[test]
    fn test_edit_file_expected_sha256_matches_and_conflicts() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("test.txt"), "hello world").unwrap();
        let expected = crate::checkpoint_store::sha256_hex_bytes(b"hello world");
        let rt = tokio::runtime::Runtime::new().unwrap();

        rt.block_on(edit_file_checked(
            "test.txt",
            "world",
            "rust",
            false,
            ws,
            Some(&expected),
        ))
        .unwrap();
        assert_eq!(
            std::fs::read_to_string(dir.path().join("test.txt")).unwrap(),
            "hello rust"
        );

        let error = rt
            .block_on(edit_file_checked(
                "test.txt",
                "rust",
                "lost",
                false,
                ws,
                Some(&expected),
            ))
            .unwrap_err();
        assert!(matches!(error, RuntimeError::FileConflict { .. }));
        assert_eq!(
            std::fs::read_to_string(dir.path().join("test.txt")).unwrap(),
            "hello rust"
        );
    }

    #[test]
    fn test_delete_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("del.txt"), "data").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt.block_on(delete_file("del.txt", ws)).unwrap();
        assert!(result.contains("Deleted"));
        assert!(!dir.path().join("del.txt").exists());
    }

    #[test]
    fn test_delete_file_not_found() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt.block_on(delete_file("nonexistent.txt", ws)).unwrap_err();
        assert!(matches!(err, RuntimeError::FileNotFound(_)));
    }

    #[test]
    fn test_delete_file_traversal_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt.block_on(delete_file("../outside.txt", ws)).unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_delete_directory_empty() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::create_dir(dir.path().join("emptydir")).unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(delete_directory("emptydir", false, ws))
            .unwrap();
        assert!(result.contains("Deleted"));
    }

    #[test]
    fn test_delete_directory_recursive() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::create_dir_all(dir.path().join("parent/sub")).unwrap();
        std::fs::write(dir.path().join("parent/sub/file.txt"), "data").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(delete_directory("parent/sub", true, ws))
            .unwrap();
        assert!(result.contains("Deleted"));
    }

    #[test]
    fn test_delete_directory_nonrecursive_rejects_nonempty() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::create_dir(dir.path().join("mydir")).unwrap();
        std::fs::write(dir.path().join("mydir/file.txt"), "data").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt
            .block_on(delete_directory("mydir", false, ws))
            .unwrap_err();
        assert!(matches!(err, RuntimeError::Io(_)));
    }

    #[test]
    fn test_move_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("src.txt"), "move me").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt.block_on(move_file("src.txt", "dst.txt", ws)).unwrap();
        assert!(result.contains("Moved"));
        assert!(!dir.path().join("src.txt").exists());
        assert!(dir.path().join("dst.txt").exists());
    }

    #[test]
    fn test_copy_file() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("original.txt"), "copy me").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(copy_file("original.txt", "copy.txt", ws))
            .unwrap();
        assert!(result.contains("Copied"));
        assert!(dir.path().join("original.txt").exists());
        assert!(dir.path().join("copy.txt").exists());
    }

    #[test]
    fn test_mkdir() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt.block_on(mkdir("newdir", ws)).unwrap();
        assert!(result.contains("Created"));
        assert!(dir.path().join("newdir").is_dir());
    }

    #[test]
    fn test_mkdir_recursive() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt.block_on(mkdir("a/b/c", ws)).unwrap();
        assert!(result.contains("Created"));
        assert!(dir.path().join("a/b/c").is_dir());
    }

    #[test]
    fn test_mkdir_traversal_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt.block_on(mkdir("../outside", ws)).unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

