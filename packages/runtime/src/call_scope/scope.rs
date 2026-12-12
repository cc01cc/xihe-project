use super::*;

/// Narrow the frozen set for a `cwd` argument.
///
/// `cwd` is an execution parameter, not a grant. It selects the roots that
/// contain the directory, but it does not itself add write access.
pub fn narrow_to_cwd(roots: &ResolvedRoots, cwd: &str) -> Result<CallScope, CallScopeError> {
    narrow_to_target(roots, cwd, None)
}

/// `run-default`: no explicit target/cwd was available. The frozen set is
/// passed through unchanged and explicitly labelled as not minimal.
pub fn run_default(roots: &ResolvedRoots) -> CallScope {
    CallScope {
        narrowing: Narrowing::RunDefault,
        roots: roots.clone(),
        matched_path: None,
    }
}

/// Target paths supplied by one tool call, as `(access, path)` pairs.
///
/// The map is intentionally tool-specific: the same wire key (`path`) means a
/// different thing per face, and a command string must never be treated as a
/// permission target.
pub(crate) fn target_paths_for<'a>(
    tool: &str,
    arguments: &'a serde_json::Map<String, serde_json::Value>,
) -> Vec<(RootAccess, &'a str)> {
    let mut out = Vec::new();
    let mut push = |access: RootAccess, key: &str| {
        if let Some(value) = arguments.get(key).and_then(serde_json::Value::as_str)
            && !value.trim().is_empty()
        {
            out.push((access, value));
        }
    };
    match tool {
        "read_file" | "read_file_range" | "list_directory" | "glob" | "grep" | "get_file_info"
        | "watch_directory" | "extract_pdf_text" => {
            push(RootAccess::Read, "path");
        }
        "write_file" | "mkdir" => push(RootAccess::Write, "path"),
        "edit_file" => push(RootAccess::Write, "file_path"),
        "delete_file" | "delete_directory" => push(RootAccess::Write, "path"),
        "move_file" | "copy_file" => {
            push(RootAccess::Read, "from");
            push(RootAccess::Write, "to");
        }
        "apply_patch" => {
            if let Some(patches) = arguments.get("patches").and_then(|v| v.as_array()) {
                for patch in patches {
                    if let Some(path) = patch.get("path").and_then(|v| v.as_str())
                        && !path.trim().is_empty()
                    {
                        out.push((RootAccess::Write, path));
                    }
                }
            }
        }
        _ => {}
    }
    out
}

/// Narrow one file-tool call to the roots named by its own target paths.
///
/// All target paths must resolve into the frozen set; the result is the union
/// of the selected roots (write access wins for a path present as both sides of
/// a move/copy). A relative target is resolved against the Run's frozen working
/// root, never against the first grant or the workspace host path.
pub fn narrow_target_paths(
    roots: &ResolvedRoots,
    working_root_id: &str,
    tool: &str,
    arguments: &serde_json::Map<String, serde_json::Value>,
) -> Result<CallScope, CallScopeError> {
    validate_frozen(roots)?;
    let targets = target_paths_for(tool, arguments);
    if targets.is_empty() {
        return narrow_to_target(roots, working_root_id, None);
    }
    let base = roots
        .roots
        .iter()
        .find(|root| root.root_id == working_root_id)
        .map(|root| root.host_path.as_str())
        .ok_or(CallScopeError::WorkingRootRequired)?;
    let mut selected: Vec<DeclaredRoot> = Vec::new();
    let mut matched_path: Option<String> = None;
    for (access, target) in targets {
        let scope = narrow_to_target(roots, target, Some(base))?;
        let root = scope
            .roots
            .roots
            .first()
            .cloned()
            .ok_or(CallScopeError::InvalidRootPath)?;
        if access.is_write() && !root.access.is_write() {
            return Err(CallScopeError::ReadOnlyRoot);
        }
        matched_path = Some(scope.matched_path.unwrap_or_else(|| target.to_string()));
        if !selected
            .iter()
            .any(|existing| existing.root_id == root.root_id && existing.access == root.access)
        {
            selected.push(root);
        }
    }
    Ok(CallScope {
        narrowing: Narrowing::TargetPath,
        roots: ResolvedRoots {
            isolation: roots.isolation,
            roots: selected,
        },
        matched_path,
    })
}

/// Select one declared root by id for a directoryless file operation.
pub fn root_by_id(roots: &ResolvedRoots, root_id: &str) -> Result<DeclaredRoot, CallScopeError> {
    validate_frozen(roots)?;
    roots
        .roots
        .iter()
        .find(|root| root.root_id == root_id)
        .cloned()
        .ok_or(CallScopeError::TargetOutsideFrozenRoots)
}

/// A stable `(rootId, access)` projection for logs. Never includes a path
/// outside the frozen set, and never includes a secret.
pub fn audit_signature(scope: &CallScope) -> String {
    let roots: Vec<String> = scope
        .roots
        .roots
        .iter()
        .map(|root| format!("{}={}", root.root_id, root.access.as_str()))
        .collect();
    format!(
        "narrowing={} roots=[{}]",
        scope.narrowing.as_str(),
        roots.join(",")
    )
}
