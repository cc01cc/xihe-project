//! Split out of `browser_tools.rs` to keep the file-size gate green.

use super::*;

fn origins(list: &[&str]) -> Vec<String> {
    list.iter()
        .filter_map(|raw| normalize_origin(raw))
        .collect()
}

#[test]
fn only_four_tools_are_exported() {
    assert_eq!(BROWSER_TOOL_NAMES.len(), 4);
    for name in BROWSER_TOOL_NAMES {
        assert!(name.starts_with("browser_"));
        assert!(is_browser_tool(name));
    }
    for forbidden in [
        "browser_evaluate",
        "browser_run_code_unsafe",
        "browser_cookie",
    ] {
        assert!(
            !is_browser_tool(forbidden),
            "{forbidden} must stay off the surface"
        );
    }
}

#[test]
fn origin_allowlist_is_fail_closed() {
    let allow = origins(&["http://127.0.0.1:12640"]);
    assert!(check_origin("http://127.0.0.1:12640/login", &allow).is_ok());
    let err = check_origin("http://127.0.0.1:9999/", &allow).unwrap_err();
    assert_eq!(err.code, ERROR_ORIGIN_BLOCKED);
    // Default ports normalize so `https://example.com` and `https://example.com:443` match.
    let https = origins(&["https://example.com"]);
    assert!(check_origin("https://example.com:443/page", &https).is_ok());
}

#[test]
fn empty_allowlist_blocks_everything() {
    let err = check_origin("http://127.0.0.1:12640/", &[]).unwrap_err();
    assert_eq!(err.code, ERROR_ORIGIN_BLOCKED);
    assert!(err.message.contains("allowlist is empty"));
    assert!(err.message.contains("http://127.0.0.1:12640"));
    assert!(err.message.contains("Settings > Instance > Browser Tools"));
}

#[test]
fn loopback_allowlist_entries_require_an_explicit_port() {
    for raw in [
        "http://127.0.0.1",
        "http://localhost",
        "http://[::1]",
        "http://127.0.0.1:0",
    ] {
        assert_eq!(normalize_origin(raw), None, "{raw} must not normalize");
    }
    // A portless entry is dropped; the pinned entry survives and is the only one enforced.
    let allow = origins(&["http://127.0.0.1", "http://localhost:12641"]);
    assert_eq!(allow, vec!["http://localhost:12641".to_string()]);
    assert!(check_origin("http://127.0.0.1:5199/", &allow).is_err());
    assert!(check_origin("http://localhost:12641/", &allow).is_ok());
}

#[test]
fn loopback_ports_are_exact_and_do_not_cover_other_instances() {
    // Instance A binds 12640; instance B binds 12641 on the same machine.
    let instance_a = origins(&["http://127.0.0.1:12640"]);
    assert!(check_origin("http://127.0.0.1:12640/console", &instance_a).is_ok());
    assert!(check_origin("http://127.0.0.1:12641/", &instance_a).is_err());
    let err = check_origin("http://127.0.0.1:5199/", &instance_a).unwrap_err();
    assert_eq!(err.code, ERROR_ORIGIN_BLOCKED);
}

#[test]
fn loopback_aliases_do_not_substitute_for_each_other() {
    let ipv4 = origins(&["http://127.0.0.1:12640"]);
    assert!(check_origin("http://localhost:12640/", &ipv4).is_err());
    assert!(check_origin("http://[::1]:12640/", &ipv4).is_err());
    let name = origins(&["http://localhost:12640"]);
    assert!(check_origin("http://localhost:12640/", &name).is_ok());
    assert!(check_origin("http://127.0.0.1:12640/", &name).is_err());
}

#[test]
fn malformed_loopback_ports_fail_closed() {
    let allow = origins(&["http://127.0.0.1:12640"]);
    for raw in [
        "http://127.0.0.1:",
        "http://127.0.0.1:0",
        "http://127.0.0.1:65536",
        "http://127.0.0.1:not-a-port",
    ] {
        assert_eq!(normalize_origin(raw), None, "{raw} must not normalize");
    }
    assert!(check_origin("http://127.0.0.1:99999/", &allow).is_err());
    assert!(check_origin("http://127.0.0.1:/", &allow).is_err());
}

#[test]
fn saved_allowlist_file_is_reloaded_on_each_read() {
    let dir = tempfile::tempdir().expect("temp allowlist dir");
    let path = dir
        .path()
        .join("browser-tools")
        .join("allowed-origins.json");
    std::fs::create_dir_all(path.parent().expect("parent")).expect("create dir");

    std::fs::write(
        &path,
        r#"{"version":1,"origins":["http://127.0.0.1:5199"]}"#,
    )
    .expect("first write");
    let first = load_allowlist_file(&path).expect("first load");
    assert!(check_origin("http://127.0.0.1:5199/", &first).is_ok());
    assert!(check_origin("http://127.0.0.1:5200/", &first).is_err());

    std::fs::write(
        &path,
        r#"{"version":1,"origins":["http://127.0.0.1:5200"]}"#,
    )
    .expect("second write");
    let second = load_allowlist_file(&path).expect("second load");
    assert!(check_origin("http://127.0.0.1:5200/", &second).is_ok());
    assert!(check_origin("http://127.0.0.1:5199/", &second).is_err());
}

#[test]
fn non_http_schemes_are_rejected() {
    let allow = origins(&["https://example.com"]);
    for url in [
        "file:///C:/secret.txt",
        "about:blank",
        "chrome://settings",
        "ftp://example.com",
    ] {
        let err = check_origin(url, &allow).unwrap_err();
        assert_eq!(err.code, ERROR_ORIGIN_BLOCKED, "{url}");
        assert!(
            err.message.contains("not allowed"),
            "{url}: {}",
            err.message
        );
    }
}

#[test]
fn normalize_origin_drops_path_and_rejects_bad_scheme() {
    assert_eq!(
        normalize_origin("http://127.0.0.1:12640/login?x=1"),
        Some("http://127.0.0.1:12640".to_string())
    );
    assert_eq!(normalize_origin("file:///C:/tmp"), None);
    assert_eq!(normalize_origin("http://*"), None);
    assert_eq!(normalize_origin("not a url"), None);
}

#[test]
fn snapshot_text_is_bounded() {
    let long = "x".repeat(SNAPSHOT_MAX_CHARS + 50);
    let (text, truncated) = truncate_chars(&long, SNAPSHOT_MAX_CHARS);
    assert!(truncated);
    assert_eq!(text.chars().count(), SNAPSHOT_MAX_CHARS);
    let (short, truncated) = truncate_chars("ok", SNAPSHOT_MAX_CHARS);
    assert!(!truncated);
    assert_eq!(short, "ok");
}

#[test]
fn error_render_keeps_code_as_first_token() {
    let error = BrowserError::new(ERROR_TARGET_NOT_FOUND, "nothing here");
    let rendered = error.render();
    assert_eq!(rendered.split(':').next(), Some(ERROR_TARGET_NOT_FOUND));
}

#[test]
fn click_target_classification() {
    // Ref-shaped tokens that are not in the snapshot must fail closed rather than be
    // treated as CSS selectors (which would silently target a different element).
    let looks_like_ref = is_ref_shaped;
    assert!(looks_like_ref("r12"));
    for css in ["#submit", ".btn", "button[type=submit]", "r"] {
        assert!(!looks_like_ref(css), "{css} is a CSS selector, not a ref");
    }
}

const PROBE_PAGE: &str = r#"<!doctype html>
<html><head><title>task-993 browser probe</title></head>
<body>
  <h1>Browser probe</h1>
  <span id="status">idle</span>
  <button id="go" onclick="document.getElementById('status').textContent='clicked'">Go</button>
</body></html>"#;

/// Real-browser tests share a profile directory per temp workspace only within
/// one test, but the OS still serialises singleton profile locks per browser
/// install. Two tests launching pages concurrently make Edge fail with
/// `ProcessSingleton ... Error code: 32` (seen in the full `--bin` run). The
/// product intentionally keeps one page per session, so serialise the whole
/// browser lifecycle per test instead of masking it with `--test-threads=1`.
static BROWSER_TEST_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

async fn serve_probe_page() -> (String, tokio::task::JoinHandle<()>) {
    use axum::routing::get;
    let app = axum::Router::new().route("/", get(|| async { axum::response::Html(PROBE_PAGE) }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind probe listener");
    let port = listener.local_addr().expect("probe addr").port();
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    (format!("http://127.0.0.1:{port}"), handle)
}

/// The real-browser face: navigate → snapshot → click → snapshot → screenshot.
///
/// Skips only when no Chromium-compatible browser exists; set
/// `XIHE_BROWSER_TEST_REQUIRED=1` to turn that skip into a failure in acceptance runs.
#[tokio::test]
async fn real_browser_navigate_snapshot_click_screenshot() {
    let _serial = BROWSER_TEST_LOCK.lock().await;
    if let Err(error) = resolve_executable() {
        assert_eq!(error.code, ERROR_NOT_INSTALLED);
        if std::env::var("XIHE_BROWSER_TEST_REQUIRED").as_deref() == Ok("1") {
            panic!(
                "real browser E2E required but no browser is installed: {}",
                error.message
            );
        }
        eprintln!("SKIP real browser E2E: {}", error.message);
        return;
    }
    let (origin, server) = serve_probe_page().await;
    let allowed = vec![normalize_origin(&origin).expect("probe origin normalizes")];
    let workspace = tempfile::tempdir().expect("temp workspace");
    let tools = BrowserTools::with_origins(workspace.path(), allowed);

    let nav = tools
        .navigate(&format!("{origin}/"))
        .await
        .expect("navigate");
    eprintln!("REAL_BROWSER nav url={} title={}", nav.url, nav.title);
    assert_eq!(nav.title, "task-993 browser probe");
    assert!(
        nav.note.contains("not isolated"),
        "host-mode disclaimer missing"
    );

    let first = tools.snapshot().await.expect("snapshot");
    assert!(
        first.text.contains("idle"),
        "snapshot should expose page text"
    );
    let go_ref = first
        .text
        .lines()
        .find(|line| line.contains("button") && line.contains("\"Go\""))
        .and_then(|line| line.split_whitespace().next())
        .map(str::to_string)
        .expect("button ref present in snapshot");
    assert!(is_ref_shaped(&go_ref), "unexpected ref shape: {go_ref}");

    let click = tools.click(&go_ref).await.expect("click ref");
    assert_eq!(click.target, go_ref);
    let second = tools.snapshot().await.expect("snapshot after click");
    assert!(
        second.text.contains("clicked"),
        "page text must change after click:\n{}",
        second.text
    );

    let shot = tools.screenshot().await.expect("screenshot");
    eprintln!(
        "REAL_BROWSER shot artifact={} bytes={} preview_chars={}",
        shot.artifact_path,
        shot.bytes,
        shot.preview_data_url.len()
    );
    let artifact = std::path::Path::new(&shot.artifact_path);
    assert!(
        artifact.is_file(),
        "artifact file missing: {}",
        shot.artifact_path
    );
    assert!(shot.bytes > 0, "empty screenshot");
    assert!(
        shot.preview_data_url.starts_with("data:image/jpeg;base64,"),
        "preview must be a bounded JPEG data url"
    );
    assert!(
        shot.preview_data_url.len() < 200_000,
        "preview too large: {} bytes",
        shot.preview_data_url.len()
    );
    assert!(shot.relative_path.starts_with(".xihe/browser-artifacts/"));

    tools.shutdown().await;
    server.abort();
}

#[tokio::test]
async fn unlisted_origin_is_rejected_before_any_browser_launch() {
    let (origin, server) = serve_probe_page().await;
    let workspace = tempfile::tempdir().expect("temp workspace");
    let tools = BrowserTools::with_origins(
        workspace.path(),
        vec![normalize_origin("http://127.0.0.1:1").expect("valid origin")],
    );
    let error = tools.navigate(&format!("{origin}/")).await.unwrap_err();
    assert_eq!(error.code, ERROR_ORIGIN_BLOCKED);
    assert!(error.message.contains("not in the allowlist"));
    assert!(error.message.contains(&origin));
    assert!(
        error
            .message
            .contains("Settings > Instance > Browser Tools")
    );
    server.abort();
}

/// task-1008 regression: the page must survive **across handles**, because CP opens a new
/// MCP protocol session per tool call. Two handles for the same `(workspace, session)` key
/// behave like one page; a different session (or a different workspace) must not see it.
#[tokio::test]
async fn registry_shares_one_page_per_session_and_isolates_others() {
    let _serial = BROWSER_TEST_LOCK.lock().await;
    if let Err(error) = resolve_executable() {
        assert_eq!(error.code, ERROR_NOT_INSTALLED);
        if std::env::var("XIHE_BROWSER_TEST_REQUIRED").as_deref() == Ok("1") {
            panic!(
                "real browser E2E required but no browser is installed: {}",
                error.message
            );
        }
        eprintln!("SKIP real browser registry E2E: {}", error.message);
        return;
    }
    let (origin, server) = serve_probe_page().await;
    let allowed = vec![normalize_origin(&origin).expect("probe origin normalizes")];
    let workspace = tempfile::tempdir().expect("temp workspace");
    let registry = BrowserSessionRegistry::new();

    let build = || BrowserTools::with_origins(workspace.path(), allowed.clone());
    // Two handles for the SAME key: exactly the shape of two MCP sessions in one Xihe session.
    let first = registry.tools_for(BrowserSessionKey::new("ws-1", "sess-1"), build);
    let second = registry.tools_for(BrowserSessionKey::new("ws-1", "sess-1"), build);

    let nav = first
        .navigate(&format!("{origin}/"))
        .await
        .expect("navigate through handle A");
    assert_eq!(nav.title, "task-993 browser probe");

    // The old failure: this handle never navigated, yet must see the same page.
    let snap = second
        .snapshot()
        .await
        .expect("BROWSER_NOT_READY regression: handle B must see handle A's page");
    assert!(snap.text.contains("idle"), "snapshot text: {}", snap.text);
    let go_ref = snap
        .text
        .lines()
        .find(|line| line.contains("button") && line.contains("\"Go\""))
        .and_then(|line| line.split_whitespace().next())
        .map(str::to_string)
        .expect("button ref present in snapshot");

    let click = second.click(&go_ref).await.expect("click through handle B");
    assert_eq!(click.target, go_ref);
    let after = first
        .snapshot()
        .await
        .expect("snapshot after click through handle A");
    assert!(
        after.text.contains("clicked"),
        "the click from handle B must be visible on handle A:\n{}",
        after.text
    );
    let shot = first
        .screenshot()
        .await
        .expect("screenshot through handle A");
    assert!(shot.bytes > 0, "empty screenshot");
    assert!(std::path::Path::new(&shot.artifact_path).is_file());

    // Isolation: another session in the same workspace, and the same session id in another
    // workspace, must not inherit the page.
    let other_session = registry.tools_for(BrowserSessionKey::new("ws-1", "sess-2"), build);
    let error = other_session.snapshot().await.unwrap_err();
    assert_eq!(error.code, ERROR_NOT_READY, "{}", error.message);
    let other_workspace = registry.tools_for(BrowserSessionKey::new("ws-2", "sess-1"), build);
    let error = other_workspace.snapshot().await.unwrap_err();
    assert_eq!(error.code, ERROR_NOT_READY, "{}", error.message);
    assert_eq!(registry.len(), 3, "one entry per distinct key");

    first.shutdown().await;
    // shutdown on the shared slot is visible through the other handle as well.
    let error = second.snapshot().await.unwrap_err();
    assert_eq!(error.code, ERROR_NOT_READY, "{}", error.message);
    server.abort();
}

#[test]
fn registry_returns_the_same_slot_for_the_same_key_only() {
    let registry = BrowserSessionRegistry::new();
    let a = registry.tools_for(BrowserSessionKey::new("ws", "s1"), || {
        BrowserTools::with_origins(".", Vec::new())
    });
    let b = registry.tools_for(BrowserSessionKey::new("ws", "s1"), || {
        BrowserTools::with_origins(".", Vec::new())
    });
    let c = registry.tools_for(BrowserSessionKey::new("ws", "s2"), || {
        BrowserTools::with_origins(".", Vec::new())
    });
    // Same key ⇒ same shared slot (Arc identity), different key ⇒ distinct slot.
    assert!(Arc::ptr_eq(&a.session, &b.session));
    assert!(!Arc::ptr_eq(&a.session, &c.session));
    assert_eq!(registry.len(), 2);
}

/// task-1008 lifecycle: an evicted (capacity or idle-TTL) entry drops its page; the next
/// navigate for that key launches a fresh browser and works again. Handles are used
/// per-call (like `XiheRuntime`, which dies with each MCP protocol session).
#[tokio::test]
async fn registry_evicts_by_capacity_and_idle_ttl_then_rebuilds_on_navigate() {
    let _serial = BROWSER_TEST_LOCK.lock().await;
    if let Err(error) = resolve_executable() {
        assert_eq!(error.code, ERROR_NOT_INSTALLED);
        if std::env::var("XIHE_BROWSER_TEST_REQUIRED").as_deref() == Ok("1") {
            panic!(
                "real browser E2E required but no browser is installed: {}",
                error.message
            );
        }
        eprintln!("SKIP real browser lifecycle E2E: {}", error.message);
        return;
    }
    let (origin, server) = serve_probe_page().await;
    let allowed = vec![normalize_origin(&origin).expect("probe origin normalizes")];
    let workspace = tempfile::tempdir().expect("temp workspace");
    let build = || BrowserTools::with_origins(workspace.path(), allowed.clone());

    // --- capacity eviction (max = 1) -----------------------------------------------------
    let capped = BrowserSessionRegistry::with_limits(1, Duration::from_secs(3600));
    let key_a = BrowserSessionKey::new("ws-cap", "sess-a");
    let key_b = BrowserSessionKey::new("ws-cap", "sess-b");
    {
        let handle = capped.tools_for(key_a.clone(), build);
        let nav = handle
            .navigate(&format!("{origin}/"))
            .await
            .expect("navigate A");
        assert_eq!(nav.title, "task-993 browser probe");
    } // per-call handle drops; only the registry keeps the page alive
    assert_eq!(capped.len(), 1, "one live page before eviction");

    let handle_b = capped.tools_for(key_b, build);
    assert_eq!(capped.len(), 1, "capacity 1: inserting B evicts A");
    drop(handle_b);

    let rebuilt = capped.tools_for(key_a.clone(), build);
    let error = rebuilt.snapshot().await.unwrap_err();
    assert_eq!(
        error.code, ERROR_NOT_READY,
        "the evicted page must be gone, not silently reused: {}",
        error.message
    );
    let nav = rebuilt
        .navigate(&format!("{origin}/"))
        .await
        .expect("navigate after eviction launches a fresh page");
    assert_eq!(nav.title, "task-993 browser probe");
    let snap = rebuilt.snapshot().await.expect("snapshot after rebuild");
    assert!(
        snap.text.contains("idle"),
        "rebuild snapshot: {}",
        snap.text
    );
    rebuilt.shutdown().await;
    drop(rebuilt);
    assert!(capped.remove(&key_a), "explicit teardown removes the entry");
    assert_eq!(capped.len(), 0, "no live pages after teardown");

    // --- idle TTL eviction ---------------------------------------------------------------
    let idle = BrowserSessionRegistry::with_limits(8, Duration::from_millis(150));
    let key_c = BrowserSessionKey::new("ws-ttl", "sess-c");
    {
        let handle = idle.tools_for(key_c.clone(), build);
        handle
            .navigate(&format!("{origin}/"))
            .await
            .expect("navigate C");
    }
    tokio::time::sleep(Duration::from_millis(400)).await;
    let after_ttl = idle.tools_for(key_c, build);
    assert_eq!(idle.len(), 1, "a re-entry recreates exactly one entry");
    let error = after_ttl.snapshot().await.unwrap_err();
    assert_eq!(
        error.code, ERROR_NOT_READY,
        "the idle page must have been swept: {}",
        error.message
    );
    let nav = after_ttl
        .navigate(&format!("{origin}/"))
        .await
        .expect("navigate after idle eviction");
    assert_eq!(nav.title, "task-993 browser probe");
    after_ttl.shutdown().await;

    server.abort();
}
