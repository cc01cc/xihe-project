    #[cfg(windows)]
    #[test]
    fn windows_path_comparison_normalizes_case_and_extended_prefix() {
        assert!(windows_path_within(
            Path::new(r"\\?\H:\Work\Workspace\file.txt"),
            Path::new(r"h:\work\workspace")
        ));
        assert!(!windows_path_within(
            Path::new(r"h:\work\workspace-other\file.txt"),
            Path::new(r"h:\work\workspace")
        ));
    }

    #[test]
    fn test_resolve_path_rejects_absolute() {
        let err = resolve_read_path("/etc/passwd", "/tmp/ws").unwrap_err();
        assert!(
            matches!(err, RuntimeError::PathTraversal { .. }),
            "expected PathTraversal, got {err}"
        );
    }

    #[test]
    fn test_resolve_path_rejects_absolute_double_slash() {
        let err = resolve_read_path("//etc/shadow", "/tmp/ws").unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_resolve_path_rejects_traversal_dot_dot() {
        let err = resolve_read_path("../../../etc", "/tmp/ws").unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_resolve_path_rejects_deep_traversal() {
        let err = resolve_read_path("foo/bar/../../../../etc", "/tmp/ws").unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_resolve_path_rejects_traversal_inside() {
        let err = resolve_read_path("foo/../../etc/passwd", "/tmp/ws").unwrap_err();
        assert!(matches!(err, RuntimeError::PathTraversal { .. }));
    }

    #[test]
    fn test_resolve_path_accepts_relative() {
        // resolve_read_path canonicalizes the path; a missing path returns
        // FileNotFound (PLAN-0427), while pure lexical checks use lexically_safe.
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::write(dir.path().join("bar.txt"), "data").unwrap();
        let result = resolve_read_path("bar.txt", ws).unwrap();
        assert_eq!(
            result,
            fs::canonicalize(dir.path().join("bar.txt")).unwrap()
        );
    }

    // PLAN-0427 T1.3: ENOENT classifies as FileNotFound (absence), not PathTraversal.
    #[test]
    fn test_resolve_read_missing_file_is_file_not_found() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let err = resolve_read_path("does_not_exist.txt", ws).unwrap_err();
        assert!(
            matches!(err, RuntimeError::FileNotFound(_)),
            "expected FileNotFound for missing file, got {err}"
        );
    }

    #[test]
    fn test_resolve_read_missing_parent_is_file_not_found() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let err = resolve_read_path("missing_dir/nested.txt", ws).unwrap_err();
        assert!(
            matches!(err, RuntimeError::FileNotFound(_)),
            "expected FileNotFound for missing parent dir, got {err}"
        );
    }

    // PLAN-0427 T1.3/B4: a symlink loop canonicalizes with ELOOP (not NotFound)
    // and must stay PathTraversal -> REST 403.
    #[cfg(unix)]
    #[test]
    fn test_resolve_read_symlink_loop_stays_path_traversal() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::os::unix::fs::symlink(dir.path().join("loop-b"), dir.path().join("loop-a")).unwrap();
        std::os::unix::fs::symlink(dir.path().join("loop-a"), dir.path().join("loop-b")).unwrap();
        let err = resolve_read_path("loop-a", ws).unwrap_err();
        assert!(
            matches!(err, RuntimeError::PathTraversal { .. }),
            "expected PathTraversal for symlink loop (ELOOP), got {err}"
        );
    }

    #[cfg(windows)]
    #[test]
    fn test_resolve_read_symlink_loop_stays_path_traversal_windows() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        std::os::windows::fs::symlink_file(dir.path().join("loop-b"), dir.path().join("loop-a"))
            .expect("create symlink loop a->b");
        std::os::windows::fs::symlink_file(dir.path().join("loop-a"), dir.path().join("loop-b"))
            .expect("create symlink loop b->a");
        let err = resolve_read_path("loop-a", ws).unwrap_err();
        assert!(
            matches!(err, RuntimeError::PathTraversal { .. }),
            "expected PathTraversal for symlink loop (ELOOP), got {err}"
        );
    }

    // ---- PLAN-0639 D39-5: per-root resolution (先定根、再解析) ----

    #[test]
    fn select_root_boundary_requires_an_explicit_root_id() {
        let primary = tempfile::tempdir().unwrap();
        let roots = vec![(
            "root-a".to_string(),
            primary.path().to_string_lossy().into_owned(),
        )];
        let err = select_root_boundary(&roots, " ").unwrap_err();
        assert!(err.to_string().contains("ROOT_ID_REQUIRED"), "got {err}");
    }

    #[test]
    fn select_root_boundary_picks_declared_root_not_primary() {
        let primary = tempfile::tempdir().unwrap();
        let declared = tempfile::tempdir().unwrap();
        let roots = vec![
            (
                "ws-1".to_string(),
                primary.path().to_string_lossy().into_owned(),
            ),
            (
                "root-b".to_string(),
                declared.path().to_string_lossy().into_owned(),
            ),
        ];
        let boundary = select_root_boundary(&roots, "root-b").unwrap();
        assert_eq!(boundary.root_id, "root-b".to_string());
        assert_eq!(boundary.host_path, declared.path().canonicalize().unwrap());
    }

    #[test]
    fn select_root_boundary_rejects_unknown_root_id() {
        let primary = tempfile::tempdir().unwrap();
        let roots = vec![(
            "ws-1".to_string(),
            primary.path().to_string_lossy().into_owned(),
        )];
        let err = select_root_boundary(&roots, "root-x").unwrap_err();
        assert!(
            err.to_string().contains("unknown rootId"),
            "unknown rootId must fail closed, got {err}"
        );
    }

    #[test]
    fn select_root_boundary_rejects_blank_and_malformed_declarations() {
        let err = select_root_boundary(&[], "   ").unwrap_err();
        assert!(err.to_string().contains("ROOT_ID_REQUIRED"), "got {err}");
        let roots = vec![("r".to_string(), String::new())];
        let err = select_root_boundary(&roots, "r").unwrap_err();
        assert!(err.to_string().contains("empty hostPath"), "got {err}");
        let roots = vec![("r".to_string(), "relative/path".to_string())];
        let err = select_root_boundary(&roots, "r").unwrap_err();
        assert!(err.to_string().contains("not absolute"), "got {err}");
    }

    #[test]
    fn resolve_read_path_for_root_matches_legacy_default() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::write(dir.path().join("bar.txt"), "data").unwrap();
        let legacy = resolve_read_path("bar.txt", ws).unwrap();
        let per_root = resolve_read_path_for_root("bar.txt", ws, "root-a").unwrap();
        assert_eq!(
            legacy, per_root,
            "an explicit root id must resolve the same path inside that root"
        );
    }

    #[test]
    fn resolve_read_path_for_root_resolves_inside_declared_root() {
        let primary = tempfile::tempdir().unwrap();
        let declared = tempfile::tempdir().unwrap();
        fs::write(declared.path().join("in-root.txt"), "data").unwrap();
        let boundary = select_root_boundary(
            &[
                (
                    "ws-1".to_string(),
                    primary.path().to_string_lossy().into_owned(),
                ),
                (
                    "root-b".to_string(),
                    declared.path().to_string_lossy().into_owned(),
                ),
            ],
            "root-b",
        )
        .unwrap();
        let resolved = resolve_read_path_for_root(
            "in-root.txt",
            boundary.host_path.to_str().unwrap(),
            "root-b",
        )
        .unwrap();
        assert!(
            windows_path_within(&resolved, &declared.path().canonicalize().unwrap()),
            "resolved path must stay inside the declared root, got {resolved:?}"
        );
    }

    #[test]
    fn resolve_read_path_for_root_rejects_lexical_escape_from_declared_root() {
        // base/outside.txt is a real file sitting NEXT TO the declared root.
        // Declared in root-b, the path "../outside.txt" must not reach it —
        // the lexical stage pins every resolution to its declared root (D39-5).
        let base = tempfile::tempdir().unwrap();
        let declared = base.path().join("declared");
        std::fs::create_dir_all(&declared).unwrap();
        fs::write(base.path().join("outside.txt"), "data").unwrap();
        let boundary = select_root_boundary(
            &[(
                "root-b".to_string(),
                declared.to_string_lossy().into_owned(),
            )],
            "root-b",
        )
        .unwrap();
        let err = resolve_read_path_for_root(
            "../outside.txt",
            boundary.host_path.to_str().unwrap(),
            "root-b",
        )
        .unwrap_err();
        assert!(
            matches!(err, RuntimeError::PathTraversal { .. }),
            "lexical escape out of the declared root must be PathTraversal, got {err}"
        );
    }

    #[test]
    fn resolve_read_path_for_root_rejects_blank_root_id() {
        let dir = tempfile::tempdir().unwrap();
        let err =
            resolve_read_path_for_root("x.txt", dir.path().to_str().unwrap(), "  ").unwrap_err();
        assert!(err.to_string().contains("ROOT_ID_REQUIRED"), "got {err}");
    }

    // D39-5 #2/#3: a symlink inside the declared root that points into another
    // root canonicalizes outside the declared root → SymlinkEscape, same code
    // and meaning as the legacy single-root symlink escape.
    #[test]
    fn resolve_read_path_for_root_rejects_cross_root_symlink() {
        let primary = tempfile::tempdir().unwrap();
        let declared = tempfile::tempdir().unwrap();
        fs::write(primary.path().join("secret.txt"), "data").unwrap();
        let link_path = declared.path().join("link-to-primary");
        #[cfg(windows)]
        let sym_res = std::os::windows::fs::symlink_dir(primary.path(), &link_path);
        #[cfg(not(windows))]
        let sym_res = std::os::unix::fs::symlink(primary.path(), &link_path);
        if sym_res.is_err() {
            println!("symlink creation not permitted, skipping test: {sym_res:?}");
            return;
        }
        let boundary = select_root_boundary(
            &[(
                "root-b".to_string(),
                declared.path().to_string_lossy().into_owned(),
            )],
            "root-b",
        )
        .unwrap();
        let err = resolve_read_path_for_root(
            "link-to-primary/secret.txt",
            boundary.host_path.to_str().unwrap(),
            "root-b",
        )
        .unwrap_err();
        assert!(
            matches!(err, RuntimeError::SymlinkEscape { .. }),
            "cross-root symlink must be SymlinkEscape, got {err}"
        );
        // The symlink target itself resolves fine under the primary-root
        // boundary: the boundary, not the path string, is what D39-5 pins down.
        let legacy = resolve_read_path_for_root(
            "secret.txt",
            primary.path().to_str().unwrap(),
            "ws-1",
        );
        assert!(
            legacy.is_ok(),
            "primary-root resolution of its own file must succeed: {legacy:?}"
        );
    }

    #[test]
    fn resolve_write_path_for_root_matches_legacy_default() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let legacy = resolve_write_path("new_file.txt", ws).unwrap();
        let per_root = resolve_write_path_for_root("new_file.txt", ws, "root-a").unwrap();
        assert_eq!(legacy, per_root);
    }
