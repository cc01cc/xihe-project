//! Directory listing, glob, search, grep, stat and watch.
//!
//! task-1269: moved verbatim out of `fs.rs` (pure split, no behaviour change).

use super::*;

pub fn list_directory(path: &str, workspace: &str) -> Result<Vec<FileInfo>> {
    let socket = file_socket_path(workspace);
    if socket.exists() {
        let rt = tokio::runtime::Handle::current();
        let lines = rt.block_on(call_file_service(&socket, "list", path, None))?;
        let entries = lines
            .iter()
            .map(|name| {
                let full = Path::new(workspace).join(name);
                let meta = full.metadata().ok();
                FileInfo {
                    name: name.clone(),
                    path: name.clone(),
                    is_dir: meta.as_ref().map(|m| m.is_dir()).unwrap_or(false),
                    is_symlink: meta.as_ref().map(|m| m.is_symlink()).unwrap_or(false),
                    size: meta.as_ref().map(|m| m.len()).unwrap_or(0),
                    modified: meta
                        .as_ref()
                        .and_then(|m| m.modified().ok())
                        .map(to_rfc3339)
                        .unwrap_or_default(),
                    created: meta.as_ref().and_then(|m| m.created().ok()).map(to_rfc3339),
                }
            })
            .collect();
        return Ok(entries);
    }
    let full_path = resolve_read_path(path, workspace)?;

    if !full_path.is_dir() {
        return Err(RuntimeError::InvalidPath(format!(
            "Not a directory: {path}"
        )));
    }

    let ws_str = workspace.to_string();
    let entries = WalkDir::new(&full_path)
        .max_depth(1)
        .follow_links(false)
        .into_iter()
        .filter_map(|e| e.ok())
        .skip(1)
        .map(|entry| {
            let meta = entry.metadata().ok();
            FileInfo {
                name: entry.file_name().to_string_lossy().to_string(),
                path: strip_workspace(entry.path(), &ws_str)
                    .to_string_lossy()
                    .to_string(),
                is_dir: entry.file_type().is_dir(),
                is_symlink: entry.file_type().is_symlink(),
                size: meta.as_ref().map(|m| m.len()).unwrap_or(0),
                modified: meta
                    .as_ref()
                    .and_then(|m| m.modified().ok())
                    .map(to_rfc3339)
                    .unwrap_or_default(),
                created: meta.as_ref().and_then(|m| m.created().ok()).map(to_rfc3339),
            }
        })
        .collect();

    Ok(entries)
}

pub fn glob_files(pattern: &str, path: &str, workspace: &str) -> Result<Vec<String>> {
    let full_path = resolve_read_path(path, workspace)?;
    let glob = Glob::new(pattern)?.compile_matcher();
    let ws_str = workspace.to_string();

    let matches = Walk::new(&full_path)
        .filter_map(|e| e.ok())
        .filter(|e| e.file_type().is_some_and(|t| t.is_file()))
        .filter(|e| {
            let rel = strip_workspace(e.path(), &ws_str);
            glob.is_match(rel)
        })
        .map(|e| {
            strip_workspace(e.path(), &ws_str)
                .to_string_lossy()
                .to_string()
        })
        .collect();

    Ok(matches)
}

/// task-77: one-shot filename search over a workspace subtree.
///
/// This is the REST twin of the Agent-facing `glob` tool: it answers "which
/// names contain this substring", which `glob_files` cannot do without turning
/// into a glob-pattern matcher — and it must not, because that is the existing
/// tool contract. `glob_files` is left byte-identical on purpose.
///
/// Traversal reuses the SAME engine as [`glob_files`] (`ignore::Walk`, i.e.
/// ripgrep walker) so `.gitignore` / global excludes / `.git/info/exclude`
/// semantics are identical; a bare `walkdir` would drag `node_modules`, build
/// output and `.git` into the result set.
///
/// `query` is a case-insensitive substring on the entry NAME. There is
/// deliberately no glob parameter: glob has its own endpoint.
pub fn search_files(
    query: &str,
    path: &str,
    workspace: &str,
    limit: Option<usize>,
) -> Result<FileSearchResult> {
    let full_path = resolve_read_path(path, workspace)?;

    if !full_path.is_dir() {
        return Err(RuntimeError::InvalidPath(format!(
            "Not a directory: {path}"
        )));
    }

    let needle = query.to_lowercase();
    let ws_str = workspace.to_string();
    let cap = limit.filter(|n| *n > 0);

    let mut items: Vec<FileSearchItem> = Vec::new();
    let mut scanned = 0usize;
    let mut truncated = false;
    let mut seek_more = false;
    let started = std::time::Instant::now();

    let walker = WalkBuilder::new(&full_path)
        .hidden(false)
        .git_ignore(true)
        .git_global(true)
        .git_exclude(true)
        .require_git(false)
        .build();

    for entry in walker.filter_map(|e| e.ok()) {
        let file_type = match entry.file_type() {
            Some(t) => t,
            None => continue,
        };
        // Directories are hits too: a folder whose name matches is a result the
        // caller asked for (hence `isDir` on the wire).
        if !file_type.is_file() && !file_type.is_dir() {
            continue;
        }
        if entry.depth() == 0 {
            continue; // the searched directory itself is never a hit
        }
        scanned += 1;
        let name = match entry.file_name().to_str() {
            Some(n) => n,
            None => continue,
        };
        if !name.to_lowercase().contains(&needle) {
            continue;
        }
        if seek_more {
            // One hit beyond the cap proves the answer is a prefix.
            truncated = true;
            break;
        }
        items.push(FileSearchItem {
            path: strip_workspace(entry.path(), &ws_str)
                .to_string_lossy()
                .to_string(),
            name: name.to_string(),
            is_dir: file_type.is_dir(),
        });
        if let Some(cap) = cap
            && items.len() >= cap
        {
            seek_more = true;
        }
    }
    // `truncated` means "there are MORE hits than returned". Breaking the
    // instant the cap is reached cannot tell that apart from "the cap happens
    // to equal the total" — that would claim truncation on an exact fit and
    // send the user hunting for results that do not exist. So the cap stops
    // the COLLECTION but the scan continues until one more hit is actually
    // observed (or the tree ends).

    let (ignored_skipped, ignored_rules) = count_ignored_surface(&full_path, &ws_str);

    Ok(FileSearchResult {
        items,
        truncated,
        ignored_skipped,
        ignored_rules,
        scanned_files: scanned,
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

/// task-77: exact ignore-surface accounting.
///
/// Why a second pass instead of reading it off the search walk: `ignore` prunes
/// an ignored directory BEFORE yielding it (`Walk::filter_entry` sees 21,382
/// calls for 21,383 yielded entries — ratio 1.00 over the `one` workspace), so
/// the search walk can never report what it skipped. This pass disables the
/// built-in rules and drives the same `Gitignore` matcher by hand, counting
/// nodes that match and NOT descending there — so its cost stays proportional
/// to the visible tree (measured 133 ms) instead of the ignored one (4.4 s for
/// a full descent).
///
/// The matcher is built from exactly `.gitignore` + `.git/info/exclude` of the
/// searched root. Nested per-directory `.gitignore` files below the root are
/// NOT loaded here: the root-level rules are what explain "my file is inside an
/// ignored area" for the common case, and claiming per-nested-file fidelity
/// would require a matcher stack the walker does not expose. This is a known,
/// stated approximation — it can under-report, never over-report.
fn count_ignored_surface(full_path: &Path, ws_str: &str) -> (usize, Vec<FileSearchIgnoredRule>) {
    let mut builder = ignore::gitignore::GitignoreBuilder::new(full_path);
    let mut loaded = false;
    for candidate in [
        full_path.join(".gitignore"),
        full_path.join(".git").join("info").join("exclude"),
    ] {
        if candidate.exists() && builder.add(&candidate).is_none() {
            loaded = true;
        }
    }
    if !loaded {
        return (0, Vec::new());
    }
    let matcher = match builder.build() {
        Ok(m) => std::sync::Arc::new(m),
        Err(_) => return (0, Vec::new()),
    };

    // `filter_entry` is a shared `Fn`, so the counters and the collected rules
    // live behind mutexes. Contention is irrelevant here: the walker calls
    // them from its own thread(s) and each visit is a handful of nanoseconds.
    let state = std::sync::Arc::new(std::sync::Mutex::new((
        0usize,
        Vec::<FileSearchIgnoredRule>::new(),
    )));
    let prune = {
        let matcher = std::sync::Arc::clone(&matcher);
        let state = std::sync::Arc::clone(&state);
        let ws_owned = ws_str.to_string();
        WalkBuilder::new(full_path)
            .hidden(false)
            .git_ignore(false)
            .git_global(false)
            .git_exclude(false)
            .require_git(false)
            .filter_entry(move |entry| {
                if entry.depth() == 0 {
                    return true;
                }
                let is_dir = entry.file_type().is_some_and(|t| t.is_dir());
                match matcher.matched_path_or_any_parents(entry.path(), is_dir) {
                    ignore::Match::Ignore(glob) => {
                        let pattern = glob.original().to_string();
                        let source = glob
                            .from()
                            .map(|p| strip_workspace(p, &ws_owned).to_string_lossy().to_string())
                            .unwrap_or_default();
                        if let Ok(mut guard) = state.lock() {
                            guard.0 += 1;
                            if !guard.1.iter().any(|r| r.pattern == pattern) {
                                guard.1.push(FileSearchIgnoredRule { pattern, source });
                            }
                        }
                        false
                    }
                    _ => true,
                }
            })
            .build()
    };
    for _ in prune.filter_map(|e| e.ok()) {}

    let mut state = state.lock().map(|g| g.clone()).unwrap_or((0, Vec::new()));
    state.1.sort_by(|a, b| a.pattern.cmp(&b.pattern));
    (state.0, state.1)
}

pub fn grep_files(pattern: &str, path: &str, workspace: &str) -> Result<Vec<MatchResult>> {
    let full_path = resolve_read_path(path, workspace)?;
    let re = Regex::new(pattern)?;
    let ws_str = workspace.to_string();

    let mut results = Vec::new();

    for entry in Walk::new(&full_path).filter_map(|e| e.ok()) {
        if !entry.file_type().is_some_and(|t| t.is_file()) {
            continue;
        }

        let rel_path = strip_workspace(entry.path(), &ws_str)
            .to_string_lossy()
            .to_string();

        if let Ok(content) = std::fs::read_to_string(entry.path()) {
            for (i, line) in content.lines().enumerate() {
                if let Some(mat) = re.find(line) {
                    results.push(MatchResult {
                        file: rel_path.clone(),
                        line: i + 1,
                        column: mat.start() + 1,
                        content: line.to_string(),
                    });
                }
            }
        }
    }

    Ok(results)
}

pub fn get_file_info(path: &str, workspace: &str) -> Result<FileInfo> {
    let socket = file_socket_path(workspace);
    if socket.exists() {
        let rt = tokio::runtime::Handle::current();
        let lines = rt.block_on(call_file_service(&socket, "stat", path, None))?;
        return Ok(FileInfo {
            name: Path::new(path)
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_default(),
            path: path.to_string(),
            is_dir: lines.iter().any(|l| l.contains('d') && l.starts_with('d')),
            is_symlink: lines.iter().any(|l| l.starts_with('l')),
            size: 0,
            modified: String::new(),
            created: None,
        });
    }
    let full_path = resolve_read_path(path, workspace)?;

    if !full_path.exists() {
        return Err(RuntimeError::FileNotFound(path.to_string()));
    }

    let meta = full_path.metadata()?;

    Ok(FileInfo {
        name: full_path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default(),
        path: path.to_string(),
        is_dir: meta.is_dir(),
        is_symlink: full_path.is_symlink(),
        size: meta.len(),
        modified: meta.modified().ok().map(to_rfc3339).unwrap_or_default(),
        created: meta.created().ok().map(to_rfc3339),
    })
}

pub fn watch_directory(path: &str, workspace: &str) -> Result<Vec<FileEvent>> {
    let full_path = resolve_read_path(path, workspace)?;

    let (tx, rx) = std::sync::mpsc::channel();

    let mut watcher = notify::RecommendedWatcher::new(
        move |res| {
            if let Ok(event) = res {
                let _ = tx.send(event);
            }
        },
        notify::Config::default(),
    )
    .map_err(|e| RuntimeError::Watch(e.to_string()))?;

    watcher
        .watch(&full_path, notify::RecursiveMode::Recursive)
        .map_err(|e| RuntimeError::Watch(e.to_string()))?;

    let start = std::time::Instant::now();
    let duration = std::time::Duration::from_secs(2);
    let mut events = Vec::new();

    while start.elapsed() < duration {
        match rx.try_recv() {
            Ok(event) => {
                for ep in event.paths {
                    events.push(FileEvent {
                        kind: format!("{:?}", event.kind),
                        path: ep.to_string_lossy().to_string(),
                    });
                }
            }
            Err(std::sync::mpsc::TryRecvError::Empty) => {
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            Err(std::sync::mpsc::TryRecvError::Disconnected) => break,
        }
    }

    drop(watcher);
    Ok(events)
}
