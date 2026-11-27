// task-1331: moved verbatim out of process_guard.rs (pure split, no behaviour change).

use super::*;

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

/// Builds the sandbox environment: allowlisted host variables plus the caller's
/// explicit variables. Nothing else from the Runtime's environment crosses.
pub fn sandbox_env(extra: &BTreeMap<String, String>) -> BTreeMap<String, String> {
    let mut environment = SANDBOX_ENV_ALLOWLIST
        .iter()
        .filter_map(|key| {
            std::env::var(key)
                .ok()
                .map(|value| ((*key).to_string(), value))
        })
        .collect::<BTreeMap<_, _>>();
    environment.extend(extra.iter().map(|(k, v)| (k.clone(), v.clone())));
    environment
}

pub fn build_mxc_policy(request: &MxcPolicyRequest) -> serde_json::Value {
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
        let environment = sandbox_env(&request.env);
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
    serde_json::json!({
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
    })
}

/// MXC policy `process.timeout` when the caller asks for no deadline.
const MXC_UNBOUNDED_TIMEOUT_MS: u64 = 86_400_000;
