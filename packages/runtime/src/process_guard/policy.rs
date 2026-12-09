// task-1331: moved verbatim out of process_guard.rs (pure split, no behaviour change).
//
// task-2169: this module is NOT Windows-gated. `job_mxc_adapter` is compiled on
// every host and calls the policy builder directly, so the builder must stay
// available on Linux even though MXC itself reports `UNSUPPORTED_PLATFORM` there.

use super::*;

use std::collections::BTreeSet;

/// Inputs for the shared MXC policy builder (PLAN-0394 decision #5): both the
/// one-shot path and the job adapter must generate the same field set.
pub struct MxcPolicyRequest {
    pub program: String,
    pub args: Vec<String>,
    pub cwd: PathBuf,
    pub env: BTreeMap<String, String>,
    pub timeout_ms: u64,
    pub read_only_roots: Vec<PathBuf>,
    pub read_write_roots: Vec<PathBuf>,
}

/// Builds the MXC v0.8 policy for one process.
///
/// Field set is the M0-verified minimum (`internal/A03-xihe/docs/evidence/
/// 2026-09-19-mxc-process-sandbox/chrome-run.json` + 0393 probe3): a missing
/// `readonlyPaths` entry for the program directory makes real programs die with
/// `0xC0000142` before Rust could report anything.
/// Environment variables a sandboxed child needs to initialize on Windows.
///
/// task-544: this list is the **only** bridge between the Runtime's own
/// process environment and the sandbox. The previous implementation merged
/// `std::env::vars()` whenever the caller supplied any variable, which handed
/// the child every CP/agent/provider secret the Runtime had loaded.
///
/// Do not treat this as 「the minimal set we chose」: MXC's `process.env`
/// **replaces** the child environment instead of extending it. Measured
/// 2026-11-14 (task-545): a policy carrying a single variable and no
/// `SystemRoot`/`PATH` fails with `CreateProcessW(PROC_THREAD_ATTRIBUTE_SECURITY_ENVIRONMENT)`
/// `failed: WIN32_ERROR(203)`. So these entries are the minimum the child needs
/// to launch at all — adding a variable is not harmless, and removing one breaks
/// process creation.
pub const SANDBOX_ENV_ALLOWLIST: &[&str] = &[
    "PATH",
    "Path",
    "SystemRoot",
    "SystemDrive",
    "windir",
    "ComSpec",
    "PATHEXT",
    "TEMP",
    "TMP",
    "USERPROFILE",
    "APPDATA",
    "LOCALAPPDATA",
    "NUMBER_OF_PROCESSORS",
    "OS",
    "PROCESSOR_ARCHITECTURE",
];

#[cfg(windows)]
const REQUIRED_STARTUP_ENV_KEYS: &[&str] = &["PATH", "SYSTEMROOT"];

/// A rejected MXC environment. Keys may be named, values never are.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MxcEnvError {
    InvalidKey { index: usize },
    DuplicateKey { key: String },
    InvalidValue { key: String },
    MissingStartupKey { key: &'static str },
}

impl MxcEnvError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::InvalidKey { .. } => "MXC_ENV_KEY_INVALID",
            Self::DuplicateKey { .. } => "MXC_ENV_KEY_DUPLICATE",
            Self::InvalidValue { .. } => "MXC_ENV_VALUE_INVALID",
            Self::MissingStartupKey { .. } => "MXC_ENV_SYSTEM_KEY_MISSING",
        }
    }
}

impl std::fmt::Display for MxcEnvError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidKey { index } => {
                write!(formatter, "MXC env key at index {index} is invalid")
            }
            Self::DuplicateKey { key } => {
                write!(formatter, "MXC env keys differ only by case: {key}")
            }
            Self::InvalidValue { key } => {
                write!(formatter, "MXC env value for {key} contains NUL")
            }
            Self::MissingStartupKey { key } => {
                write!(formatter, "MXC sandbox startup env key is missing: {key}")
            }
        }
    }
}

impl std::error::Error for MxcEnvError {}

type MxcEnvResult<T> = std::result::Result<T, MxcEnvError>;

fn normalized_env_key(raw: &str, index: usize) -> MxcEnvResult<String> {
    let mut bytes = raw.bytes();
    let first_is_valid = bytes
        .next()
        .is_some_and(|byte| byte.is_ascii_alphabetic() || byte == b'_');
    let rest_is_valid = bytes.all(|byte| byte.is_ascii_alphanumeric() || byte == b'_');
    if raw.is_empty() || raw.len() > 128 || !first_is_valid || !rest_is_valid {
        return Err(MxcEnvError::InvalidKey { index });
    }
    Ok(raw.to_ascii_uppercase())
}

/// Resolves the explicit env plus the allowlisted parent variables. The lookup
/// is intentionally narrower than `std::env::vars()`: a parent-only secret has
/// no code path into this map.
fn resolve_mxc_env_with_lookup<F>(
    extra: &BTreeMap<String, String>,
    include_startup_env: bool,
    mut lookup: F,
) -> MxcEnvResult<BTreeMap<String, String>>
where
    F: FnMut(&str) -> Option<String>,
{
    let mut resolved = BTreeMap::<String, (String, String)>::new();
    if include_startup_env {
        for allowlisted_key in SANDBOX_ENV_ALLOWLIST {
            let canonical_key = allowlisted_key.to_ascii_uppercase();
            if resolved.contains_key(&canonical_key) {
                continue;
            }
            let Some(value) = lookup(allowlisted_key) else {
                continue;
            };
            if value.contains('\0') {
                return Err(MxcEnvError::InvalidValue { key: canonical_key });
            }
            resolved.insert(canonical_key, ((*allowlisted_key).to_string(), value));
        }
    }

    let mut explicit_keys = BTreeSet::new();
    for (index, (raw_key, value)) in extra.iter().enumerate() {
        let canonical_key = normalized_env_key(raw_key, index)?;
        if !explicit_keys.insert(canonical_key.clone()) {
            return Err(MxcEnvError::DuplicateKey { key: canonical_key });
        }
        if value.contains('\0') {
            return Err(MxcEnvError::InvalidValue { key: canonical_key });
        }
        if let Some((_, current_value)) = resolved.get_mut(&canonical_key) {
            *current_value = value.clone();
        } else {
            resolved.insert(canonical_key.clone(), (canonical_key, value.clone()));
        }
    }

    #[cfg(windows)]
    if include_startup_env {
        for required_key in REQUIRED_STARTUP_ENV_KEYS {
            if !resolved.contains_key(*required_key) {
                return Err(MxcEnvError::MissingStartupKey { key: required_key });
            }
        }
    }

    Ok(resolved.into_values().collect())
}

/// Builds the replacement environment for MXC. `include_startup_env` stays true
/// whenever any explicit env is present; the file-worker path also forces it
/// without inventing a caller variable.
pub fn resolve_mxc_env(
    extra: &BTreeMap<String, String>,
    include_startup_env: bool,
) -> MxcEnvResult<BTreeMap<String, String>> {
    resolve_mxc_env_with_lookup(extra, include_startup_env, |key| std::env::var(key).ok())
}

pub fn build_mxc_policy_checked(request: &MxcPolicyRequest) -> MxcEnvResult<serde_json::Value> {
    let command_line = std::iter::once(request.program.clone())
        .chain(request.args.iter().cloned())
        .map(|part| quote_windows_argument(&part))
        .collect::<Vec<_>>()
        .join(" ");
    let mut process = serde_json::json!({
        "commandLine": command_line,
        "cwd": mxc_path(&request.cwd),
        // MXC requires a numeric timeout; the engine owns the real deadline.
        "timeout": if request.timeout_ms == 0 {
            MXC_UNBOUNDED_TIMEOUT_MS
        } else {
            request.timeout_ms
        },
    });
    if !request.env.is_empty() {
        let environment = resolve_mxc_env(&request.env, true)?;
        process["env"] = serde_json::json!(
            environment
                .iter()
                .map(|(key, value)| format!("{key}={value}"))
                .collect::<Vec<_>>()
        );
    }
    let mut readonly: Vec<String> = request
        .read_only_roots
        .iter()
        .map(|path| mxc_path(path))
        .collect();
    // The program's own directory must stay readable, otherwise the sandboxed
    // process cannot initialize its DLLs.
    if let Some(program_dir) = Path::new(&request.program).parent()
        && !program_dir.as_os_str().is_empty()
    {
        let program_dir = mxc_path(program_dir);
        if !readonly.contains(&program_dir) {
            readonly.push(program_dir);
        }
    }
    Ok(serde_json::json!({
        // Contract 0.8.0-alpha remains the legacy `wxc-exec.exe` debug/probe
        // shape. The SDK adapter upgrades a copy to 1.0.0 before calling
        // `mxc_sdk`, so the explicit exe path keeps working and production
        // never silently depends on it.
        "version": "0.8.0-alpha",
        "containment": "processcontainer",
        "process": process,
        "filesystem": {
            "readonlyPaths": readonly,
            "readwritePaths": request
                .read_write_roots
                .iter()
                .map(|path| mxc_path(path))
                .collect::<Vec<_>>(),
        },
        "fallback": { "allowDaclMutation": true },
        "network": {
            "egress": { "default": "allow" },
            "ingress": { "default": "allow", "hostLoopback": "allow" }
        },
        "processContainer": {
            "capabilities": ["internetClient", "privateNetworkClientServer"]
        },
        "ui": { "disable": false }
    }))
}

/// Strips the Windows extended-length prefix so the policy carries a path MXC
/// accepts. This is policy serialization, not probe execution: it stays
/// available on every host because the policy builder is compiled on every host.
pub fn mxc_path(path: &Path) -> String {
    let value = path.to_string_lossy();
    if let Some(unc) = value.strip_prefix(r"\\?\UNC\") {
        format!(r"\\{unc}")
    } else {
        value.strip_prefix(r"\\?\").unwrap_or(&value).to_string()
    }
}

pub fn quote_windows_argument(value: &str) -> String {
    if value.is_empty() || value.chars().any(char::is_whitespace) {
        format!("\"{}\"", value.replace('"', "\\\""))
    } else {
        value.to_string()
    }
}

/// MXC policy `process.timeout` when the caller asks for no deadline.
const MXC_UNBOUNDED_TIMEOUT_MS: u64 = 86_400_000;

#[cfg(test)]
pub fn build_mxc_policy_for_test(request: &MxcPolicyRequest) -> serde_json::Value {
    build_mxc_policy_checked(request).expect("test MXC environment must be valid")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn policy_request(env: BTreeMap<String, String>) -> MxcPolicyRequest {
        MxcPolicyRequest {
            program: r"C:\tools\node\node.exe".to_string(),
            args: Vec::new(),
            cwd: PathBuf::from(r"C:\ws"),
            env,
            timeout_ms: 1_000,
            read_only_roots: Vec::new(),
            read_write_roots: vec![PathBuf::from(r"C:\ws")],
        }
    }

    #[cfg(windows)]
    #[test]
    fn explicit_env_always_keeps_windows_startup_keys() {
        let mut extra = BTreeMap::new();
        extra.insert("node_env".to_string(), "test".to_string());
        extra.insert("EMPTY_VALUE".to_string(), String::new());
        let resolved = resolve_mxc_env_with_lookup(&extra, true, |key| match key {
            "PATH" => Some(r"C:\Windows\System32".to_string()),
            "SystemRoot" => Some(r"C:\Windows".to_string()),
            _ => None,
        })
        .expect("valid environment");

        assert_eq!(resolved.get("NODE_ENV").map(String::as_str), Some("test"));
        assert_eq!(resolved.get("EMPTY_VALUE").map(String::as_str), Some(""));
        assert_eq!(
            resolved.get("PATH").map(String::as_str),
            Some(r"C:\Windows\System32")
        );
        assert_eq!(
            resolved.get("SystemRoot").map(String::as_str),
            Some(r"C:\Windows")
        );
        let keys = resolved.keys().cloned().collect::<Vec<_>>();
        assert!(keys.windows(2).all(|pair| pair[0] <= pair[1]));
    }

    #[test]
    fn parent_secret_is_never_read_or_forwarded() {
        let mut extra = BTreeMap::new();
        extra.insert("NODE_ENV".to_string(), "test".to_string());
        let mut requested = Vec::new();
        let resolved = resolve_mxc_env_with_lookup(&extra, true, |key| {
            requested.push(key.to_string());
            match key {
                "PATH" => Some(r"C:\Windows\System32".to_string()),
                "SystemRoot" => Some(r"C:\Windows".to_string()),
                "OPENAI_API_KEY" => Some("must-never-cross".to_string()),
                _ => None,
            }
        })
        .expect("valid environment");

        assert!(
            requested
                .iter()
                .all(|key| SANDBOX_ENV_ALLOWLIST.contains(&key.as_str()))
        );
        assert!(!resolved.contains_key("OPENAI_API_KEY"));
        assert!(!resolved.values().any(|value| value == "must-never-cross"));
    }

    #[test]
    fn invalid_and_case_duplicate_keys_fail_without_echoing_values() {
        let mut duplicate = BTreeMap::new();
        duplicate.insert("NODE_ENV".to_string(), "first-secret".to_string());
        duplicate.insert("node_env".to_string(), "second-secret".to_string());
        let error = resolve_mxc_env_with_lookup(&duplicate, false, |_| None)
            .expect_err("case-only duplicate must fail");
        assert_eq!(error.code(), "MXC_ENV_KEY_DUPLICATE");
        assert!(!error.to_string().contains("secret"));

        let mut invalid_key = BTreeMap::new();
        invalid_key.insert("NODE=ENV".to_string(), "not-a-secret".to_string());
        let error = resolve_mxc_env_with_lookup(&invalid_key, false, |_| None)
            .expect_err("unsupported key syntax must fail");
        assert_eq!(error.code(), "MXC_ENV_KEY_INVALID");
        assert!(!error.to_string().contains("not-a-secret"));

        let mut nul_value = BTreeMap::new();
        nul_value.insert("NODE_ENV".to_string(), "test\0leak".to_string());
        let error =
            resolve_mxc_env_with_lookup(&nul_value, false, |_| None).expect_err("NUL must fail");
        assert_eq!(error.code(), "MXC_ENV_VALUE_INVALID");
        assert!(!error.to_string().contains("leak"));
    }

    #[test]
    fn empty_environment_keeps_the_legacy_policy_shape() {
        let policy = build_mxc_policy_checked(&policy_request(BTreeMap::new()))
            .expect("empty environment is compatible");
        assert!(policy["process"].get("env").is_none());
    }
}
