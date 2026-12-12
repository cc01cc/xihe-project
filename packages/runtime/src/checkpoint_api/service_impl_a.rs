use super::*;

impl CheckpointService {
    pub fn new(host_root: impl Into<PathBuf>) -> Self {
        Self {
            engine: ShadowGit::new(host_root),
            captures: StdMutex::new(HashMap::new()),
            max_slices: DEFAULT_RETENTION_MAX_SLICES,
            ttl_days: DEFAULT_RETENTION_TTL_DAYS,
            auto_gc: true,
            gc_enabled: true,
            last_gc: StdMutex::new(None),
        }
    }

    /// Runtime switch (`XIHE_CHECKPOINT_GC=off`): off must be explicit and
    /// disables both the best-effort sweep and the explicit GC endpoint.
    pub fn with_gc_enabled(mut self, enabled: bool) -> Self {
        self.gc_enabled = enabled;
        self.auto_gc = enabled && self.auto_gc;
        self
    }

    /// Test/embedding hook: override the host git binary (probe failures).
    pub fn with_git_binary(mut self, git_binary: impl Into<String>) -> Self {
        self.engine = self.engine.with_git_binary(git_binary);
        self
    }

    /// Test/embedding hook: override the retention policy defaults.
    pub fn with_retention(mut self, max_slices: usize, ttl_days: u64) -> Self {
        self.max_slices = max_slices;
        self.ttl_days = ttl_days;
        self
    }

    /// Test/embedding hook: disable the best-effort post-capture sweep.
    pub fn with_auto_gc(mut self, enabled: bool) -> Self {
        self.auto_gc = enabled;
        self
    }

    /// Test/embedding hook: choose the nested-repository policy (`Reject`
    /// refuses a capture that finds a nested repository).
    pub fn with_nested_repo_policy(mut self, policy: NestedRepoPolicy) -> Self {
        self.engine = self.engine.with_nested_repo_policy(policy);
        self
    }

    /// Configure the checkpoint storage mode. `Store::init` runs now so a bad
    /// path/VERSION fails startup rather than surfacing only on the first capture.
    pub fn with_checkpoint_storage(
        mut self,
        mode: CheckpointStorageMode,
        store_root: impl AsRef<std::path::Path>,
    ) -> Result<Self, StoreError> {
        self.engine.configure_checkpoint_storage(mode, store_root)?;
        Ok(self)
    }

    pub fn engine(&self) -> &ShadowGit {
        &self.engine
    }
}
