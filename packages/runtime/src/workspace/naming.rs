use super::*;

/// Default (stack-1) sandbox container prefix.
pub(crate) const CONTAINER_PREFIX_DEFAULT: &str = "xihe-workspace-ws_";

/// Label carrying the owning stack. A missing label means stack-1.
pub(crate) const STACK_LABEL: &str = "xihe.stack-id";

/// Sandbox container prefix for the current stack.
///
/// Deployment authority is `XIHE_SANDBOX_CONTAINER_PREFIX`, a derived env the
/// launcher computes from `XIHE_STACK_ID`. The runtime intentionally does not
/// read `XIHE_STACK_ID` itself; only `/version` may.
pub(crate) fn container_prefix_from(lookup: impl Fn(&str) -> Option<String>) -> String {
    lookup("XIHE_SANDBOX_CONTAINER_PREFIX")
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| CONTAINER_PREFIX_DEFAULT.to_string())
}

/// Stack id used for the container label; defaults to stack-1.
pub(crate) fn sandbox_stack_id_from(lookup: impl Fn(&str) -> Option<String>) -> String {
    lookup("XIHE_SANDBOX_STACK_ID")
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| "stack-1".to_string())
}

pub(crate) fn env_lookup(key: &str) -> Option<String> {
    std::env::var(key).ok()
}

pub(crate) fn container_name(ws_id: &str) -> String {
    format!("{}{ws_id}", container_prefix_from(env_lookup))
}

/// Ownership predicate shared by orphan cleanup: name prefix AND stack label.
/// A container without the label is stack-1.
pub(crate) fn is_stack_container(
    name: &str,
    labels: Option<&HashMap<String, String>>,
    prefix: &str,
    stack_id: &str,
) -> bool {
    if !name.starts_with(&format!("/{prefix}")) {
        return false;
    }
    let labelled = labels
        .and_then(|map| map.get(STACK_LABEL))
        .map(String::as_str)
        .unwrap_or("stack-1");
    labelled == stack_id
}
