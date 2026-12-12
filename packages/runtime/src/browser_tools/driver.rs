use super::*;

pub(crate) async fn launch_session(workspace: &Path) -> BrowserResult<Session> {
    let executable = resolve_executable()?;
    let profile_dir = workspace.join(".xihe").join("browser-profile");
    if let Err(error) = tokio::fs::create_dir_all(&profile_dir).await {
        return Err(BrowserError::new(
            ERROR_LAUNCH_FAILED,
            format!("profile dir: {error}"),
        ));
    }
    let config = BrowserConfig::builder()
        .chrome_executable(&executable)
        .user_data_dir(&profile_dir)
        .arg("disable-gpu")
        .arg("no-first-run")
        .arg("no-default-browser-check")
        .arg("disable-extensions")
        .arg("disable-background-networking")
        .arg("mute-audio")
        .arg("hide-scrollbars")
        .no_sandbox()
        .build()
        .map_err(|error| BrowserError::new(ERROR_LAUNCH_FAILED, format!("config: {error}")))?;
    let launched = tokio::time::timeout(LAUNCH_TIMEOUT, Browser::launch(config)).await;
    let (browser, mut handler) = match launched {
        Ok(Ok(pair)) => pair,
        Ok(Err(error)) => {
            return Err(BrowserError::new(
                ERROR_LAUNCH_FAILED,
                format!("launch {}: {error}", executable.display()),
            ));
        }
        Err(_) => {
            return Err(BrowserError::new(
                ERROR_LAUNCH_FAILED,
                format!("launch exceeded {}s", LAUNCH_TIMEOUT.as_secs()),
            ));
        }
    };
    let handler = tokio::spawn(async move {
        while let Some(message) = handler.next().await {
            if message.is_err() {
                break;
            }
        }
    });
    let page = match tokio::time::timeout(LAUNCH_TIMEOUT, browser.new_page("about:blank")).await {
        Ok(Ok(page)) => page,
        Ok(Err(error)) => {
            handler.abort();
            return Err(BrowserError::new(
                ERROR_LAUNCH_FAILED,
                format!("new page: {error}"),
            ));
        }
        Err(_) => {
            handler.abort();
            return Err(BrowserError::new(ERROR_LAUNCH_FAILED, "new page timed out"));
        }
    };
    Ok(Session {
        browser,
        page,
        handler,
        refs: HashMap::new(),
        last_url: "about:blank".to_string(),
    })
}

pub(crate) async fn page_title(session: &Session) -> String {
    session
        .page
        .evaluate_expression("document.title")
        .await
        .ok()
        .and_then(|result| result.into_value::<String>().ok())
        .unwrap_or_default()
}

pub(crate) async fn evaluate(session: &Session, expression: &str) -> Result<Value, String> {
    let result = session
        .page
        .evaluate_expression(expression)
        .await
        .map_err(|error| error.to_string())?;
    result
        .into_value::<Value>()
        .map_err(|error| error.to_string())
}

pub(crate) async fn small_preview(session: &Session) -> Option<String> {
    let size = evaluate(session, "({w: window.innerWidth, h: window.innerHeight})")
        .await
        .ok()?;
    let width = size.get("w")?.as_f64()?;
    let height = size.get("h")?.as_f64()?;
    if width <= 0.0 || height <= 0.0 {
        return None;
    }
    let params = ScreenshotParams::builder()
        .format(chromiumoxide::cdp::browser_protocol::page::CaptureScreenshotFormat::Jpeg)
        .quality(35)
        .clip(chromiumoxide::cdp::browser_protocol::page::Viewport {
            x: 0.0,
            y: 0.0,
            width,
            height,
            scale: 0.25,
        })
        .build();
    let bytes = session.page.screenshot(params).await.ok()?;
    let encoded = base64::Engine::encode(&*xihe_runtime::BASE64_STANDARD_ENGINE, bytes);
    Some(format!("data:image/jpeg;base64,{encoded}"))
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SnapshotPayload {
    pub(crate) outline: String,
    pub(crate) refs: Vec<SnapshotRef>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SnapshotRef {
    #[serde(rename = "ref")]
    pub(crate) ref_id: String,
    pub(crate) selector: String,
}

/// DOM outline + ref tagging. Bounded by construction on the Rust side; the JS side
/// also avoids pulling whole page HTML into the tool result.
pub(crate) const SNAPSHOT_JS: &str = r#"(() => {
  const MAX = 400;
  document.querySelectorAll('[data-xihe-ref]').forEach((el) => el.removeAttribute('data-xihe-ref'));
  const candidates = Array.from(document.querySelectorAll(
    'a,button,input,textarea,select,[role],h1,h2,h3,h4,label,[contenteditable="true"]'
  )).filter((el) => {
    const box = el.getBoundingClientRect();
    return box.width > 0 && box.height > 0;
  });
  const lines = [];
  const refs = [];
  let index = 0;
  for (const el of candidates) {
    if (index >= MAX) break;
    index += 1;
    const ref = 'r' + index;
    el.setAttribute('data-xihe-ref', ref);
    const tag = el.tagName.toLowerCase();
    const role = el.getAttribute('role') || '';
    const name = (el.getAttribute('aria-label') || el.getAttribute('placeholder')
      || (el.innerText || '').trim().split('\n')[0] || '').slice(0, 80);
    const type = el.getAttribute('type') || '';
    const parts = [ref, tag];
    if (role) parts.push('role=' + role);
    if (type) parts.push('type=' + type);
    if (name) parts.push(JSON.stringify(name));
    lines.push(parts.join(' '));
    refs.push({ ref, selector: '[data-xihe-ref="' + ref + '"]' });
  }
  const body = (document.body ? document.body.innerText : '').trim();
  const outline = '# ' + document.title + '\n' + lines.join('\n')
    + '\n--- text ---\n' + body.slice(0, 1200)
    + (body.length > 1200 ? '\n[text truncated]' : '');
  return { outline, refs };
})()"#;
