use super::*;

#[derive(Clone)]
pub struct ImportManager {
    pub(crate) jobs: Arc<Mutex<HashMap<String, Arc<Job>>>>,
}

pub(crate) struct Job {
    pub(crate) status: Mutex<ImportStatus>,
    pub(crate) cancel: AtomicBool,
}

impl ImportManager {
    pub fn new() -> Self {
        Self {
            jobs: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub async fn start(
        &self,
        workspace_id: String,
        host_root: PathBuf,
        request: ImportRequest,
    ) -> Result<ImportStatus, String> {
        let source = canonical_source(&request.source_path)?;
        if !source.is_dir() {
            return Err("source path is not a directory".to_string());
        }
        let target = host_root.join(&workspace_id);
        if target.exists() {
            let entries = fs::read_dir(&target).map_err(|error| {
                format!("target workspace directory cannot be inspected: {error}")
            })?;
            let mut unexpected = Vec::new();
            for entry in entries {
                let entry = entry.map_err(|error| error.to_string())?;
                let name = entry.file_name().to_string_lossy().into_owned();
                if !is_runtime_managed_entry(&name) {
                    unexpected.push(name);
                }
            }
            if !unexpected.is_empty() {
                return Err("target workspace directory is not empty".to_string());
            }
        }
        let import_id = request
            .import_id
            .clone()
            .unwrap_or_else(|| Uuid::new_v4().to_string());
        let job = Arc::new(Job {
            status: Mutex::new(ImportStatus {
                import_id: import_id.clone(),
                workspace_id: workspace_id.clone(),
                status: "running".to_string(),
                files_scanned: 0,
                files_copied: 0,
                files_skipped: 0,
                bytes_copied: 0,
                bytes_skipped: 0,
                current_path: None,
                error_code: None,
                error_detail: None,
            }),
            cancel: AtomicBool::new(false),
        });
        self.jobs.lock().await.insert(import_id, job.clone());
        let worker_job = job.clone();
        tokio::task::spawn_blocking(move || {
            let result = copy_tree(&source, &target, &request.exclude_rules, &worker_job);
            let runtime = tokio::runtime::Handle::current();
            runtime.block_on(async move {
                let mut status = worker_job.status.lock().await;
                match result {
                    Ok(()) => status.status = "completed".to_string(),
                    Err((code, detail)) => {
                        status.status = if code == "IMPORT_CANCELLED" {
                            "cancelled"
                        } else {
                            "failed"
                        }
                        .to_string();
                        status.error_code = Some(code);
                        status.error_detail = Some(detail);
                        let _ = fs::remove_dir_all(&target);
                    }
                }
            });
        });
        Ok(job.status.lock().await.clone())
    }

    pub async fn get(&self, import_id: &str) -> Option<ImportStatus> {
        let jobs = self.jobs.lock().await;
        let job = jobs.get(import_id)?.clone();
        Some(job.status.lock().await.clone())
    }

    pub async fn cancel(&self, import_id: &str) -> Option<ImportStatus> {
        let jobs = self.jobs.lock().await;
        let job = jobs.get(import_id)?.clone();
        job.cancel.store(true, Ordering::Release);
        Some(job.status.lock().await.clone())
    }
}

pub(crate) fn copy_tree(
    source: &Path,
    target: &Path,
    excludes: &[String],
    job: &Job,
) -> Result<(), (String, String)> {
    fs::create_dir_all(target)
        .map_err(|error| ("IMPORT_TARGET_CREATE_FAILED".to_string(), error.to_string()))?;
    for entry in WalkDir::new(source).follow_links(false) {
        if job.cancel.load(Ordering::Acquire) {
            return Err((
                "IMPORT_CANCELLED".to_string(),
                "import cancelled".to_string(),
            ));
        }
        let entry = entry.map_err(|error| ("IMPORT_SCAN_FAILED".to_string(), error.to_string()))?;
        let relative = entry.path().strip_prefix(source).unwrap_or(entry.path());
        if relative.as_os_str().is_empty() {
            continue;
        }
        let relative_text = relative.to_string_lossy().replace('\\', "/");
        let ignored = excludes
            .iter()
            .any(|rule| relative_text == *rule || relative_text.starts_with(&format!("{rule}/")));
        let metadata = entry
            .metadata()
            .map_err(|error| ("IMPORT_SCAN_FAILED".to_string(), error.to_string()))?;
        if metadata.is_file() {
            let mut status = job.status.blocking_lock();
            status.files_scanned += 1;
        }
        if ignored {
            let mut status = job.status.blocking_lock();
            status.files_skipped += u64::from(metadata.is_file());
            status.bytes_skipped += metadata.len();
            continue;
        }
        if metadata.file_type().is_symlink() {
            let mut status = job.status.blocking_lock();
            status.files_skipped += 1;
            continue;
        }
        let destination = target.join(relative);
        if metadata.is_dir() {
            fs::create_dir_all(&destination)
                .map_err(|error| ("IMPORT_COPY_FAILED".to_string(), error.to_string()))?;
            continue;
        }
        if !metadata.is_file() {
            continue;
        }
        if let Some(parent) = destination.parent() {
            fs::create_dir_all(parent)
                .map_err(|error| ("IMPORT_COPY_FAILED".to_string(), error.to_string()))?;
        }
        fs::copy(entry.path(), &destination)
            .map_err(|error| ("IMPORT_COPY_FAILED".to_string(), error.to_string()))?;
        let mut status = job.status.blocking_lock();
        status.files_copied += 1;
        status.bytes_copied += metadata.len();
        status.current_path = Some(relative_text);
    }
    Ok(())
}
