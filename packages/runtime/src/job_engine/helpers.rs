use super::*;

pub(crate) fn reject_reserved_service_env<'a>(
    keys: impl Iterator<Item = &'a str>,
) -> Result<(), JobEngineError> {
    for key in keys {
        if crate::security_defaults::is_reserved_service_secret_key(key) {
            return Err(JobEngineError::PolicyDenied(format!(
                "internal service credential is not allowed in a child environment: {key}"
            )));
        }
    }
    Ok(())
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(crate) fn harden_mxc_policy_env(policy_json: &str) -> Result<String, JobEngineError> {
    let mut policy: serde_json::Value = serde_json::from_str(policy_json)
        .map_err(|error| JobEngineError::PolicyDenied(format!("malformed MXC policy: {error}")))?;
    let process = policy
        .get_mut("process")
        .and_then(serde_json::Value::as_object_mut)
        .ok_or_else(|| {
            JobEngineError::PolicyDenied("MXC policy has no process object".to_string())
        })?;
    if let Some(entries) = process.get("env").and_then(serde_json::Value::as_array) {
        for entry in entries {
            let key = entry
                .as_str()
                .and_then(|value| value.split_once('=').map(|(key, _)| key))
                .ok_or_else(|| {
                    JobEngineError::PolicyDenied("MXC policy env entry is malformed".to_string())
                })?;
            reject_reserved_service_env(std::iter::once(key))?;
        }
    } else {
        let env = crate::process_guard::resolve_mxc_env(&Default::default(), true)
            .map_err(|error| JobEngineError::PolicyDenied(error.code().to_string()))?;
        process.insert(
            "env".to_string(),
            serde_json::Value::Array(
                env.into_iter()
                    .map(|(key, value)| serde_json::Value::String(format!("{key}={value}")))
                    .collect(),
            ),
        );
    }
    serde_json::to_string(&policy)
        .map_err(|error| JobEngineError::PolicyDenied(format!("MXC policy serialization: {error}")))
}

impl Drop for JobEngine {
    fn drop(&mut self) {
        let _ = self.shutdown_all();
    }
}
