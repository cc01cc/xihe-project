use super::*;

/// Normalize a Windows-style or POSIX-style path for comparison.
///
/// Rules:
/// - `\` and `/` are equivalent.
/// - Drive letters are upper-cased; the rest of the path is lower-cased so
///   NTFS' ordinary case-insensitive semantics apply.
/// - `..` is rejected outright instead of resolved. A permission decision must
///   be unambiguous; accepting `..` and resolving it later is exactly how a
///   sibling-root escape slips through.
/// - Trailing separators are dropped, except for the root component itself
///   (`C:/`, `/`).
///
/// The result is a display/matching string, not a filesystem object.
pub fn normalize_path(raw: &str) -> Result<String, CallScopeError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(CallScopeError::EmptyTarget);
    }
    let raw_separators = trimmed.replace('\\', "/");
    let normalized_separators = raw_separators
        .strip_prefix("//?/")
        .unwrap_or(&raw_separators);
    if normalized_separators
        .split('/')
        .any(|segment| segment == "..")
    {
        return Err(CallScopeError::ParentTraversal);
    }
    let mut drive_prefix = String::new();
    let mut rest = normalized_separators;
    let bytes = normalized_separators.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        drive_prefix = format!("{}:", (bytes[0] as char).to_ascii_uppercase());
        rest = &normalized_separators[2..];
    }
    let mut components = Vec::new();
    for segment in rest.split('/') {
        if segment.is_empty() || segment == "." {
            continue;
        }
        components.push(segment.to_ascii_lowercase());
    }
    let body = components.join("/");
    Ok(if body.is_empty() {
        if drive_prefix.is_empty() {
            "/".to_string()
        } else {
            format!("{drive_prefix}/")
        }
    } else if drive_prefix.is_empty() {
        format!("/{body}")
    } else {
        format!("{drive_prefix}/{body}")
    })
}

/// `true` when `parent` contains `child` under normalized Windows semantics.
pub fn path_within(child: &str, parent: &str) -> bool {
    if child == parent {
        return true;
    }
    let child = child.trim_end_matches('/');
    let parent = parent.trim_end_matches('/');
    child
        .strip_prefix(parent)
        .is_some_and(|suffix| suffix.starts_with('/'))
}

/// The frozen Run grant set must be internally coherent before any narrowing.
///
/// An empty grant list is a valid CP result (`scoped` with no roots = deny
/// all), but a `target` call cannot select any root from it; that is
/// `EmptyGrantSet`, not a silent allow.
pub fn validate_frozen(roots: &ResolvedRoots) -> Result<(), CallScopeError> {
    if roots.roots.is_empty() {
        return Err(CallScopeError::EmptyGrantSet);
    }
    let mut paths_by_root: Vec<(String, String)> = Vec::with_capacity(roots.roots.len());
    for root in &roots.roots {
        if root.root_id.trim().is_empty() {
            return Err(CallScopeError::InvalidRootPath);
        }
        let normalized = normalize_path(&root.host_path)?;
        if !is_absolute_windows_path(&normalized) {
            return Err(CallScopeError::InvalidRootPath);
        }
        if paths_by_root.iter().any(|(existing_id, existing_path)| {
            existing_id == &root.root_id || existing_path == &normalized
        }) {
            return Err(CallScopeError::DuplicateRoot);
        }
        // Declared roots may legitimately nest. The deepest containing root wins for
        // one target; checkpoint capture excludes the child from the parent.
        // `.git` remains an independent metadata root.
        for (existing_id, existing_path) in &paths_by_root {
            let self_git = is_git_root(root) || is_git_metadata_root_by_path(&normalized);
            let existing_git =
                existing_id.ends_with(":git") || is_git_metadata_root_by_path(existing_path);
            if self_git
                && existing_git
                && (path_within(&normalized, existing_path)
                    || path_within(existing_path, &normalized))
            {
                return Err(CallScopeError::DuplicateRoot);
            }
        }
        paths_by_root.push((root.root_id.clone(), normalized));
    }
    Ok(())
}

/// Narrow the frozen set for a call with an explicit target path.
///
/// The target must be absolute on Windows (`C:/...`). A relative target is
/// accepted only when `base` is supplied, and the caller is responsible for
/// having derived `base` from one of the frozen roots. This function still
/// re-checks containment after joining.
pub fn narrow_to_target(
    roots: &ResolvedRoots,
    target: &str,
    base: Option<&str>,
) -> Result<CallScope, CallScopeError> {
    validate_frozen(roots)?;
    let target_path = if is_absolute_windows_path(&normalize_path(target)?) {
        target.to_string()
    } else {
        let base = base.ok_or(CallScopeError::EmptyTarget)?;
        Path::new(base).join(target).to_string_lossy().into_owned()
    };
    let normalized_target = normalize_path(&target_path)?;
    let mut selected: Option<DeclaredRoot> = None;
    let mut selected_depth = 0usize;
    for root in &roots.roots {
        let normalized_root = normalize_path(&root.host_path)?;
        if path_within(&normalized_target, &normalized_root) {
            let depth = normalized_root.matches('/').count();
            if selected.is_none() || depth > selected_depth {
                selected = Some(root.clone());
                selected_depth = depth;
            }
        }
    }
    let Some(selected_root) = selected else {
        return Err(CallScopeError::TargetOutsideFrozenRoots);
    };
    if is_git_metadata_target(&normalized_target) && !is_git_root(&selected_root) {
        return Err(CallScopeError::GitMetadataRootRequired);
    }
    Ok(CallScope {
        narrowing: Narrowing::TargetPath,
        roots: ResolvedRoots {
            isolation: roots.isolation,
            roots: vec![selected_root],
        },
        matched_path: Some(normalized_target),
    })
}

pub(crate) fn is_git_metadata_target(normalized_target: &str) -> bool {
    normalized_target
        .split('/')
        .any(|segment| segment == ".git")
}

pub(crate) fn is_git_root(root: &DeclaredRoot) -> bool {
    root.root_id.ends_with(":git")
        || normalize_path(&root.host_path).is_ok_and(|path| path.ends_with("/.git"))
}

pub(crate) fn is_git_metadata_root_by_path(path: &str) -> bool {
    path.ends_with("/.git")
}

/// `C:/...` or `/...`. This deliberately does not use `Path::is_absolute`
/// because the decision vocabulary is Windows MXC/ProcessContainer even when
/// the Rust test process runs on a non-Windows host.
pub(crate) fn is_absolute_windows_path(normalized: &str) -> bool {
    normalized.starts_with('/')
        || (normalized.len() >= 3
            && normalized.as_bytes()[1] == b':'
            && normalized.as_bytes()[2] == b'/')
}
