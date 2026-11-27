//! Engine construction, configuration, accessors and git capability probing.
//!
//! task-1263: moved verbatim out of `checkpoint.rs` (pure split, no behaviour change).

use super::*;

impl ShadowGit {
    pub fn new(host_root: impl Into<PathBuf>) -> Self {
        let host_root = absolutize_host_root_lossy(host_root.into());
        Self {
            host_root,
            git_binary: "git".to_string(),
            locks: StdMutex::new(HashMap::new()),
            work_tree_overrides: StdMutex::new(HashMap::new()),
            declared_roots: StdMutex::new(HashMap::new()),
            git_tree_cache: StdMutex::new(HashMap::new()),
            active_capture_locks: Arc::new(AtomicUsize::new(0)),
            active_restore_locks: Arc::new(AtomicUsize::new(0)),
            probe_cache: StdMutex::new(ProbeCache::default()),
            max_untracked_file_bytes: DEFAULT_MAX_UNTRACKED_FILE_BYTES,
            nested_repo_policy: NestedRepoPolicy::Flatten,
            checkpoint_storage: CheckpointStorageMode::Git,
            store: None,
            store_failures: Arc::new(AtomicU64::new(0)),
            shadow_backup_failures: Arc::new(AtomicU64::new(0)),
            call_timeout: GIT_CALL_TIMEOUT,
        }
    }

    pub fn with_git_binary(mut self, git_binary: impl Into<String>) -> Self {
        self.git_binary = git_binary.into();
        self
    }

    pub fn with_max_untracked_file_bytes(mut self, max_bytes: u64) -> Self {
        self.max_untracked_file_bytes = max_bytes;
        self
    }

    pub fn with_nested_repo_policy(mut self, policy: NestedRepoPolicy) -> Self {
        self.nested_repo_policy = policy;
        self
    }

    pub fn nested_repo_policy(&self) -> NestedRepoPolicy {
        self.nested_repo_policy
    }

    pub fn checkpoint_storage(&self) -> CheckpointStorageMode {
        self.checkpoint_storage
    }

    pub fn store_failures(&self) -> u64 {
        self.store_failures.load(Ordering::SeqCst)
    }

    /// P3 T2.5: how many best-effort shadow backup attempts failed after a
    /// successful self capture (visibility requirement: never silent).
    pub fn shadow_backup_failures(&self) -> u64 {
        self.shadow_backup_failures.load(Ordering::SeqCst)
    }

    pub fn store_root(&self) -> Option<&Path> {
        self.store.as_ref().map(Store::root)
    }

    /// Configure P1 dual-write. `Git` never opens/creates a store; `Dual`/`Self_`
    /// initialize the store now so a bad path or VERSION fails at startup.
    pub fn configure_checkpoint_storage(
        &mut self,
        mode: CheckpointStorageMode,
        store_root: impl AsRef<Path>,
    ) -> std::result::Result<(), StoreError> {
        self.checkpoint_storage = mode;
        match mode {
            CheckpointStorageMode::Git => {
                self.store = None;
            }
            CheckpointStorageMode::Dual | CheckpointStorageMode::Self_ => {
                self.store = Some(Store::init(store_root)?);
            }
        }
        Ok(())
    }

    pub fn with_call_timeout(mut self, timeout: Duration) -> Self {
        self.call_timeout = timeout;
        self
    }

    pub fn host_root(&self) -> &Path {
        &self.host_root
    }

    /// `<hostRoot>/.xihe-shadow/<rootId>.git`.
    ///
    /// PLAN-0639 M1: the parameter is a **root id** (not a workspace id).  For the primary
    /// root the root id equals the workspace id, so the legacy single-root shadow path
    /// `<hostRoot>/.xihe-shadow/<workspaceId>.git` is byte-for-byte unchanged.  Additional
    /// roots get their own shadow repo under the same directory.
    pub fn shadow_git_dir(&self, root_id: &str) -> Result<PathBuf> {
        validate_workspace_id(root_id)?;
        Ok(self
            .host_root
            .join(SHADOW_DIR_NAME)
            .join(format!("{root_id}.git")))
    }

    /// Effective workspace work tree: the validated ExecutionSpec/materialized
    /// path registered by the handler (PLAN-0470 decision #17), falling back to
    /// the legacy `<hostRoot>/<workspaceId>` layout when no override is set.
    pub fn work_tree(&self, workspace_id: &str) -> Result<PathBuf> {
        validate_workspace_id(workspace_id)?;
        let overrides = self
            .work_tree_overrides
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if let Some(path) = overrides.get(workspace_id) {
            return Ok(path.clone());
        }
        Ok(self.host_root.join(workspace_id))
    }

    /// Registers the effective work tree for one workspace (callers refresh it
    /// from the registry before every checkpoint operation).
    pub fn set_work_tree_override(&self, workspace_id: &str, path: PathBuf) {
        if validate_workspace_id(workspace_id).is_err() {
            return;
        }
        self.work_tree_overrides
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(workspace_id.to_string(), path);
    }

    /// Drops a stale override (workspace destroyed or no longer materialized).
    pub fn clear_work_tree_override(&self, workspace_id: &str) {
        self.work_tree_overrides
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .remove(workspace_id);
    }

    /// PLAN-0639 M1: the effective work tree for one **root** of a multi-root workspace.
    /// Falls back to the workspace-wide override, then to the legacy
    /// `<hostRoot>/<rootId>` layout.
    pub fn work_tree_for_root(&self, root_id: &str) -> Result<PathBuf> {
        validate_workspace_id(root_id)?;
        let overrides = self
            .work_tree_overrides
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if let Some(path) = overrides.get(root_id) {
            return Ok(path.clone());
        }
        Ok(self.host_root.join(root_id))
    }

    /// PLAN-0639 M1: registers the effective work tree for one root.
    pub fn set_work_tree_override_for_root(&self, root_id: &str, path: PathBuf) {
        if validate_workspace_id(root_id).is_err() {
            return;
        }
        self.work_tree_overrides
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(root_id.to_string(), path);
    }

    /// PLAN-0639 M7 (VM11/VM13): registers the ordered declared roots of one
    /// workspace `(root_id, host_path)` and points the per-root work-tree map at
    /// each of them. This is the single registration seam for per-root capture:
    /// before it, `work_tree_for_root` had no production caller and every capture
    /// silently used the workspace path.
    pub fn set_declared_roots(&self, workspace_id: &str, roots: Vec<(String, String)>) {
        if validate_workspace_id(workspace_id).is_err() {
            return;
        }
        {
            let mut map = self
                .declared_roots
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            map.insert(workspace_id.to_string(), roots.clone());
        }
        for (root_id, host_path) in roots {
            if host_path.trim().is_empty() {
                continue;
            }
            self.set_work_tree_override_for_root(&root_id, PathBuf::from(host_path));
        }
    }

    /// Drops the declared-root registration of a destroyed/unmaterialized workspace.
    ///
    /// The per-root work-tree overrides are intentionally left in place: they are
    /// keyed by root id (not workspace id) and a root may outlive one runtime
    /// process's view of the workspace; a stale path is only ever read by a
    /// capture for that same root id.
    pub fn clear_declared_roots(&self, workspace_id: &str) {
        self.declared_roots
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .remove(workspace_id);
    }

    /// The declared roots registered for one workspace (empty = none registered).
    pub fn declared_roots(&self, workspace_id: &str) -> Vec<(String, String)> {
        self.declared_roots
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .get(workspace_id)
            .cloned()
            .unwrap_or_default()
    }

    /// PLAN-0639 M7 (VM13): declared roots that live **strictly inside**
    /// `work_tree`, as workspace-relative POSIX prefixes (`sub/root`).
    ///
    /// Lookup is across every registered workspace rather than one id: the
    /// exclusion has to be identical on the capture path (which knows the
    /// workspace) and on the restore path (which only knows the work tree), and
    /// two roots declaring the same host path is not a supported shape.
    pub(crate) fn nested_declared_root_prefixes(&self, work_tree: &Path) -> Vec<String> {
        let roots: Vec<(String, String)> = {
            let map = self
                .declared_roots
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            map.values().flat_map(|rows| rows.iter().cloned()).collect()
        };
        let base = normalize_path_for_git(work_tree).to_ascii_lowercase();
        let base = base.trim_end_matches('/').to_string();
        if base.is_empty() {
            return Vec::new();
        }
        let mut prefixes: Vec<String> = Vec::new();
        for (_, host_path) in roots {
            if host_path.trim().is_empty() {
                continue;
            }
            let candidate = normalize_path_for_git(Path::new(&host_path)).to_ascii_lowercase();
            if candidate == base {
                continue; // the captured root itself
            }
            let Some(rest) = candidate.strip_prefix(&base) else {
                continue;
            };
            let rest = rest.trim_start_matches('/').trim_end_matches('/');
            if rest.is_empty() || rest.starts_with("..") {
                continue;
            }
            if !prefixes.iter().any(|existing| existing == rest) {
                prefixes.push(rest.to_string());
            }
        }
        prefixes.sort();
        prefixes
    }

    /// PLAN-0639 M8: is `root_id` routable for this workspace?
    ///
    /// Accepts the primary root (`root_id == workspace_id`, the primary-root
    /// invariant) and any **registered declared root**. Restore/preview call this so
    /// a caller-supplied id cannot address an unregistered directory under the host
    /// root: without the check the resolver would join `<hostRoot>/<id>`
    /// unconditionally, which turns a bad `rootId` into a path probe.
    pub(crate) fn is_routable_root(&self, workspace_id: &str, root_id: &str) -> bool {
        if root_id == workspace_id {
            return true;
        }
        self.declared_roots(workspace_id)
            .iter()
            .any(|(id, _)| id == root_id)
    }

    /// Cached host-git probe (`git --version` ≥ 2.20). Failures are retried after a
    /// backoff; the result is a structured value and never panics, even when git is
    /// missing entirely.
    /// P3 T2.5: synchronous `git --version` probe used by the sync self
    /// startup gate to degrade shadow validation when git is absent.
    pub fn git_binary_available(&self) -> bool {
        let mut command = std::process::Command::new(&self.git_binary);
        command
            .arg("--version")
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            // task-890: same `CREATE_NO_WINDOW` (`0x0800_0000`) that
            // `process_guard::hide_console_window` applies; without it the
            // probe flashes a console window and steals focus.
            command.creation_flags(0x0800_0000);
        }
        command
            .status()
            .map(|status| status.success())
            .unwrap_or(false)
    }

    pub async fn probe(&self) -> GitCapability {
        {
            let cache = self
                .probe_cache
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            if let Some(capability) = &cache.capability {
                if capability.available {
                    return capability.clone();
                }
                if cache
                    .checked_at
                    .is_some_and(|at| at.elapsed() < PROBE_RETRY_BACKOFF)
                {
                    return capability.clone();
                }
            }
        }
        let capability = self.run_probe().await;
        let mut cache = self
            .probe_cache
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        cache.capability = Some(capability.clone());
        cache.checked_at = Some(Instant::now());
        capability
    }
}
