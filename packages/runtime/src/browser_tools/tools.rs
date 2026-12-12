use super::*;

/// Per-runtime-instance browser session. Serialized by a mutex: a session has one page,
/// so concurrent tool calls queue instead of racing.
#[derive(Clone)]
pub struct BrowserTools {
    pub(crate) workspace: PathBuf,
    pub(crate) explicit_allowed_origins: Option<Vec<String>>,
    pub(crate) session: Arc<Mutex<Option<Session>>>,
}

impl BrowserTools {
    pub fn new(workspace: impl AsRef<Path>) -> Self {
        Self {
            workspace: workspace.as_ref().to_path_buf(),
            explicit_allowed_origins: None,
            session: Arc::new(Mutex::new(None)),
        }
    }

    /// Explicit-origin constructor (tests).
    #[cfg(test)]
    pub fn with_origins(workspace: impl AsRef<Path>, allowed_origins: Vec<String>) -> Self {
        Self {
            workspace: workspace.as_ref().to_path_buf(),
            explicit_allowed_origins: Some(
                allowed_origins
                    .into_iter()
                    .filter_map(|origin| normalize_origin(&origin))
                    .collect(),
            ),
            session: Arc::new(Mutex::new(None)),
        }
    }

    pub(crate) fn allowed_origins(&self) -> Vec<String> {
        self.explicit_allowed_origins
            .clone()
            .unwrap_or_else(load_runtime_allowlist)
    }

    pub(crate) async fn ensure_session(&self, slot: &mut Option<Session>) -> BrowserResult<()> {
        if slot.is_none() {
            *slot = Some(launch_session(&self.workspace).await?);
        }
        if slot.is_some() {
            Ok(())
        } else {
            Err(BrowserError::new(
                ERROR_LAUNCH_FAILED,
                "browser session unavailable after launch",
            ))
        }
    }

    pub async fn navigate(&self, url: &str) -> BrowserResult<NavigateOutcome> {
        let allowed_origins = self.allowed_origins();
        let target = check_origin(url, &allowed_origins)?;
        let mut guard = self.session.lock().await;
        self.ensure_session(&mut guard).await?;
        let session = guard
            .as_mut()
            .ok_or_else(|| BrowserError::new(ERROR_LAUNCH_FAILED, "browser session unavailable"))?;
        let nav = tokio::time::timeout(NAV_TIMEOUT, session.page.goto(target.clone())).await;
        match nav {
            Ok(Ok(_)) => {}
            Ok(Err(error)) => {
                *guard = None;
                return Err(BrowserError::new(ERROR_NAV_FAILED, error.to_string()));
            }
            Err(_) => {
                *guard = None;
                return Err(BrowserError::new(
                    ERROR_TIMEOUT,
                    format!("navigation to {target} exceeded {}s", NAV_TIMEOUT.as_secs()),
                ));
            }
        }
        // Redirects are re-validated: the allowlist gates every hop we can observe.
        let final_url = session
            .page
            .url()
            .await
            .ok()
            .flatten()
            .unwrap_or(target.clone());
        check_origin(&final_url, &allowed_origins).map_err(|error| {
            BrowserError::new(
                ERROR_ORIGIN_BLOCKED,
                format!("redirect landed outside the allowlist: {}", error.message),
            )
        })?;
        session.last_url = final_url.clone();
        session.refs.clear();
        let title = page_title(session).await;
        Ok(NavigateOutcome {
            url: final_url,
            title,
            note: "browser runs on the host process (not inside the MXC sandbox): default is not isolated"
                .to_string(),
        })
    }

    pub async fn snapshot(&self) -> BrowserResult<SnapshotOutcome> {
        let mut guard = self.session.lock().await;
        let session = guard
            .as_mut()
            .ok_or_else(|| BrowserError::new(ERROR_NOT_READY, "navigate first; no page is open"))?;
        let raw = evaluate(session, SNAPSHOT_JS).await.map_err(|error| {
            BrowserError::new(ERROR_NOT_READY, format!("snapshot failed: {error}"))
        })?;
        let parsed: SnapshotPayload = serde_json::from_value(raw).map_err(|error| {
            BrowserError::new(
                ERROR_NOT_READY,
                format!("snapshot payload unreadable: {error}"),
            )
        })?;
        session.refs = parsed
            .refs
            .iter()
            .map(|entry| (entry.ref_id.clone(), entry.selector.clone()))
            .collect();
        let (text, truncated) = truncate_chars(&parsed.outline, SNAPSHOT_MAX_CHARS);
        let title = page_title(session).await;
        Ok(SnapshotOutcome {
            url: session.last_url.clone(),
            title,
            text,
            truncated,
            refs: session.refs.len(),
        })
    }

    pub async fn click(&self, target: &str) -> BrowserResult<ClickOutcome> {
        let trimmed = target.trim();
        if trimmed.is_empty() {
            return Err(BrowserError::new(
                ERROR_TARGET_NOT_FOUND,
                "target is empty; pass a ref from browser_snapshot or a CSS selector",
            ));
        }
        let allowed_origins = self.allowed_origins();
        let mut guard = self.session.lock().await;
        let session = guard.as_mut().ok_or_else(|| {
            BrowserError::new(
                ERROR_NOT_READY,
                "navigate and snapshot first; no page is open",
            )
        })?;
        let selector = if let Some(selector) = session.refs.get(trimmed) {
            selector.clone()
        } else if is_ref_shaped(trimmed) {
            return Err(BrowserError::new(
                ERROR_TARGET_NOT_FOUND,
                format!("ref '{trimmed}' is not in the current snapshot; re-run browser_snapshot"),
            ));
        } else {
            trimmed.to_string()
        };
        let clicked = tokio::time::timeout(OP_TIMEOUT, async {
            let element = session.page.find_element(selector.clone()).await?;
            element.click().await.map(|_| ())
        })
        .await;
        match clicked {
            Ok(Ok(_)) => {}
            Ok(Err(error)) => {
                return Err(BrowserError::new(
                    ERROR_TARGET_NOT_FOUND,
                    format!("no clickable element for target '{trimmed}': {error}"),
                ));
            }
            Err(_) => {
                return Err(BrowserError::new(
                    ERROR_TIMEOUT,
                    format!("click on '{trimmed}' exceeded {}s", OP_TIMEOUT.as_secs()),
                ));
            }
        }
        let url = session
            .page
            .url()
            .await
            .ok()
            .flatten()
            .unwrap_or_else(|| session.last_url.clone());
        if url != session.last_url {
            check_origin(&url, &allowed_origins)?;
            session.last_url = url.clone();
            session.refs.clear();
        }
        let title = page_title(session).await;
        Ok(ClickOutcome {
            target: trimmed.to_string(),
            url,
            title,
        })
    }

    pub async fn screenshot(&self) -> BrowserResult<ScreenshotOutcome> {
        let mut guard = self.session.lock().await;
        let session = guard
            .as_mut()
            .ok_or_else(|| BrowserError::new(ERROR_NOT_READY, "navigate first; no page is open"))?;
        let png = tokio::time::timeout(
            OP_TIMEOUT,
            session.page.screenshot(ScreenshotParams::builder().build()),
        )
        .await;
        let png = match png {
            Ok(Ok(bytes)) => bytes,
            Ok(Err(error)) => {
                return Err(BrowserError::new(
                    ERROR_SCREENSHOT_FAILED,
                    error.to_string(),
                ));
            }
            Err(_) => {
                return Err(BrowserError::new(
                    ERROR_TIMEOUT,
                    format!("screenshot exceeded {}s", OP_TIMEOUT.as_secs()),
                ));
            }
        };
        let artifact_dir = self.workspace.join(".xihe").join("browser-artifacts");
        tokio::fs::create_dir_all(&artifact_dir)
            .await
            .map_err(|error| {
                BrowserError::new(ERROR_SCREENSHOT_FAILED, format!("artifact dir: {error}"))
            })?;
        let name = format!("browser-{}.png", uuid::Uuid::now_v7());
        let path = artifact_dir.join(&name);
        tokio::fs::write(&path, &png).await.map_err(|error| {
            BrowserError::new(ERROR_SCREENSHOT_FAILED, format!("write artifact: {error}"))
        })?;
        let relative = format!(".xihe/browser-artifacts/{name}");
        let preview = small_preview(session).await.unwrap_or_default();
        Ok(ScreenshotOutcome {
            artifact_path: path.to_string_lossy().to_string(),
            relative_path: relative,
            bytes: png.len(),
            preview_data_url: preview,
        })
    }

    /// Drop the current session (used by tests and by a future idle reaper).
    #[allow(dead_code)]
    pub async fn shutdown(&self) {
        let mut guard = self.session.lock().await;
        guard.take();
    }
}
