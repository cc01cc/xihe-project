    /// task-958 (R50/R54/R55): the executable matrix is
    /// `execution mode × primary/declared root × read/write`.
    ///
    /// * primary root → supported on every mode (delegation keeps pre-M7 behavior);
    /// * any declared root → supported on `windows-host` and `windows-mxc`;
    /// * `docker` declared-root → explicit per-root code, never a silent
    ///   primary-root fallback.
    ///
    /// 反证: dropping `windows-host` from [`MULTI_ROOT_EXECUTION_MODES`] turns
    /// every host/declared cell red (tested during task-958 evidence).
    #[test]
    fn declared_root_support_matrix_covers_mode_root_and_access() {
        let read_ops = [
            "read_file",
            "read_file_range",
            "list_directory",
            "get_file_info",
        ];
        let write_ops = [
            "write_file",
            "write_binary",
            "delete_file",
            "mkdir",
            "edit_file",
        ];
        for mode in ["windows-host", "windows-mxc", "docker"] {
            for is_primary in [true, false] {
                for (access, operations) in [
                    (RootAccess::ReadOnly, read_ops.as_slice()),
                    (RootAccess::Write, write_ops.as_slice()),
                ] {
                    for operation in operations {
                        let expected_supported =
                            is_primary || MULTI_ROOT_EXECUTION_MODES.contains(&mode);
                        let result = declared_root_operation_support(mode, is_primary, operation);
                        assert_eq!(
                            result.is_ok(),
                            expected_supported,
                            "mode={mode} primary={is_primary} access={access:?} op={operation}"
                        );
                        if let Err(code) = result {
                            let prefix = match access {
                                RootAccess::ReadOnly => "PER_ROOT_READ_UNSUPPORTED:",
                                RootAccess::Write => "PER_ROOT_WRITE_UNSUPPORTED:",
                            };
                            assert!(
                                code.starts_with(prefix) && code.ends_with(mode),
                                "unsupported cell must carry an explicit code, got {code}"
                            );
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn root_access_classification_splits_reads_and_writes() {
        for operation in [
            "read_file",
            "list_directory",
            "glob",
            "grep",
            "search_files",
        ] {
            assert_eq!(root_access_for_operation(operation), RootAccess::ReadOnly);
        }
        for operation in [
            "write_file",
            "write_binary",
            "delete_file",
            "mkdir",
            "apply_patch",
        ] {
            assert_eq!(root_access_for_operation(operation), RootAccess::Write);
        }
    }

    #[test]
    fn mutation_payload_cap_is_checked_before_dispatch() {
        let payload = serde_json::json!({"path": "large.txt", "content": "x".repeat(FILE_OPERATION_MAX_PAYLOAD_BYTES)});
        let error = validate_file_operation_payload("write_file", &payload)
            .expect_err("serialized payload must exceed the cap");
        assert!(matches!(error, RuntimeError::PayloadTooLarge { .. }));
    }

    #[test]
    fn capability_projection_fails_closed_without_mxc_probe() {
        let projection = WorkspaceExecutionRouter::file_operations_capability("windows-mxc", None);
        assert_eq!(
            projection["fileOperations"]["maxMutationBytes"],
            FILE_OPERATION_MAX_PAYLOAD_BYTES
        );
        assert_eq!(
            projection["fileOperations"]["operations"]["write_binary"]["available"],
            false
        );
        assert_eq!(
            projection["fileOperations"]["operations"]["write_binary"]["reason"],
            "PROBE_REQUIRED"
        );
        assert_eq!(
            WorkspaceExecutionRouter::file_operations_capability("docker", None)["fileOperations"]
                ["operations"]["write_file"]["reason"],
            "DEFERRED_DOCKER_FILE_WORKER"
        );
    }

    #[test]
    fn file_worker_error_codes_keep_boundary_and_cap_distinct() {
        assert!(matches!(
            WorkspaceExecutionRouter::map_sandbox_error("BOUNDARY_DENIED", "outside".into()),
            RuntimeError::PathTraversal { .. }
        ));
        assert!(matches!(
            WorkspaceExecutionRouter::map_sandbox_error("PAYLOAD_TOO_LARGE", "too large".into()),
            RuntimeError::PayloadTooLarge { .. }
        ));
        assert!(matches!(
            WorkspaceExecutionRouter::map_sandbox_error("UNSUPPORTED", "deferred".into()),
            RuntimeError::Unsupported { .. }
        ));
    }

    /// task-1723 反证: a primary-root MXC file-worker request must still fetch
    /// task-1723 反证: primary-root requests must fetch the spec too. Before
    /// the fix, `root_id = None` skipped `declared_roots`, so the MXC launch
    /// fell back to the legacy whole-workspace grant and a `scoped` run became
    /// writable. This guard pins the production source; reintroducing the
    /// `if root_id.is_some()` gate turns it red.
    #[test]
    fn primary_root_mxc_file_worker_fetch_is_unconditional() {
        let source = include_str!("router.rs");
        let anchor = source
            .split("pub(super) async fn execute_mxc_file_operation")
            .nth(1)
            .expect("execute_mxc_file_operation body");
        let fetch = anchor
            .split("let roots =")
            .nth(1)
            .expect("roots fetch");
        assert!(
            fetch.trim_start().starts_with("self.ensurer.declared_roots(workspace_id).await?;"),
            "primary-root MXC worker must fetch the spec unconditionally: {}",
            fetch.lines().next().unwrap_or("")
        );
        assert!(
            !anchor.contains("if root_id.is_some()"),
            "root_id must not gate the declared-root fetch"
        );
    }
