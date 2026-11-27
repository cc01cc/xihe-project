    #[test]
    fn test_file_lifecycle() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();

        // Write
        rt.block_on(write_file("life.txt", "hello world", ws))
            .unwrap();
        assert!(dir.path().join("life.txt").exists());

        // Edit
        let result = rt
            .block_on(edit_file("life.txt", "world", "rust", false, ws))
            .unwrap();
        assert_eq!(result.replacements, 1);
        assert_eq!(
            std::fs::read_to_string(dir.path().join("life.txt")).unwrap(),
            "hello rust"
        );

        // Copy
        rt.block_on(copy_file("life.txt", "life_copy.txt", ws))
            .unwrap();
        assert!(dir.path().join("life_copy.txt").exists());

        // Move
        rt.block_on(move_file("life_copy.txt", "life_moved.txt", ws))
            .unwrap();
        assert!(!dir.path().join("life_copy.txt").exists());
        assert!(dir.path().join("life_moved.txt").exists());

        // Delete
        rt.block_on(delete_file("life.txt", ws)).unwrap();
        assert!(!dir.path().join("life.txt").exists());
    }

    #[test]
    fn test_read_file_range() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let content = (1..=100)
            .map(|i| format!("line {i}"))
            .collect::<Vec<_>>()
            .join("\n");
        std::fs::write(dir.path().join("range.txt"), &content).unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(read_file_range("range.txt", Some(5), Some(3), ws))
            .unwrap();
        assert!(!result.is_binary);
        assert_eq!(result.total_lines, 100);
        assert_eq!(result.content, "5 | line 5\n6 | line 6\n7 | line 7");
    }

    #[test]
    fn test_read_file_range_defaults() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let content = "line a\nline b\nline c";
        std::fs::write(dir.path().join("defaults.txt"), content).unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(read_file_range("defaults.txt", None, None, ws))
            .unwrap();
        assert_eq!(result.total_lines, 3);
        assert!(result.content.contains("1 | line a"));
        assert!(result.content.contains("3 | line c"));
    }

    #[test]
    fn test_read_file_range_binary() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let bin: Vec<u8> = vec![0x00, 0x01, 0x02, 0xFF];
        std::fs::write(dir.path().join("binary.bin"), &bin).unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(read_file_range("binary.bin", None, None, ws))
            .unwrap();
        assert!(result.is_binary);
        assert!(result.content.len() > 4);
    }

    #[test]
    fn test_read_file_range_offset_overflow() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::fs::write(dir.path().join("short.txt"), "only one line").unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let result = rt
            .block_on(read_file_range("short.txt", Some(999), Some(10), ws))
            .unwrap();
        assert_eq!(result.content, ""); // offset past end → empty
        assert_eq!(result.total_lines, 1);
    }

    #[test]
    fn test_read_file_range_traversal_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();

        let rt = tokio::runtime::Runtime::new().unwrap();
        let err = rt
            .block_on(read_file_range("../outside.txt", None, None, ws))
            .unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_strip_workspace() {
        let stripped = strip_workspace(Path::new("/ws/foo/bar"), "/ws");
        assert_eq!(stripped, Path::new("foo/bar"));
    }

    #[test]
    fn test_strip_workspace_outside() {
        let stripped = strip_workspace(Path::new("/other/file"), "/ws");
        assert_eq!(stripped, Path::new("/other/file"));
    }
