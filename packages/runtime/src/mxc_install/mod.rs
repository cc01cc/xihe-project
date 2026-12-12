//! The single MXC executable resolver.
//!
//! Every launch path resolves the executable here instead of reading
//! `XIHE_MXC_EXECUTABLE` on its own or trusting a bare `wxc-exec.exe` that the OS
//! resolves through PATH. The order below is the contract the CP installer and
//! the execution-mode selector both promise:
//!
//! ```text
//! XIHE_MXC_EXECUTABLE (env, operator escape hatch, checksum bypassed)
//!   > <installDir>/override.json (instance owner override, checksum bypassed)
//!   > <installDir>/install.json (managed install, checksum enforced)
//!   > PATH wxc-exec.exe (system install)
//! ```

pub(crate) use std::fmt;
pub(crate) use std::path::{Path, PathBuf};

pub(crate) use serde::Deserialize;
pub(crate) use sha2::{Digest, Sha256};
mod consts;
mod probe;
mod resolve;
mod types;
pub use consts::*;
pub use probe::*;
pub use resolve::*;
pub use types::*;

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::path::{Path, PathBuf};

    use super::*;

    fn env_of(map: &BTreeMap<String, String>) -> impl Fn(&str) -> Option<String> + Copy + '_ {
        move |key| map.get(key).cloned()
    }

    fn write_exe(dir: &Path, name: &str) -> PathBuf {
        let path = dir.join(name);
        std::fs::write(&path, b"not really wxc-exec, but a file").expect("write fixture exe");
        path
    }

    fn write_manifest(install_dir: &Path, exe: &Path, version: &str, declared_hash: &str) {
        let body = serde_json::json!({
            "version": version,
            "executable": exe.file_name().unwrap().to_string_lossy(),
            "sha256": declared_hash,
            "sourceUrl": "https://example.invalid/mxc.zip",
            "installedAt": "2026-11-24T00:00:00Z",
        });
        std::fs::write(
            install_dir.join(INSTALL_MANIFEST_NAME),
            serde_json::to_vec(&body).expect("manifest json"),
        )
        .expect("write manifest");
    }

    #[test]
    fn install_dir_defaults_to_product_owned_directory() {
        let mut env = BTreeMap::new();
        env.insert(
            "LOCALAPPDATA".to_string(),
            "workspace/localappdata".to_string(),
        );
        assert_eq!(
            install_dir_from(env_of(&env)),
            PathBuf::from("workspace/localappdata/Xihe/mxc")
        );

        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            " workspace/custom/xihe-mxc ".to_string(),
        );
        assert_eq!(
            install_dir_from(env_of(&env)),
            PathBuf::from("workspace/custom/xihe-mxc")
        );
    }

    #[test]
    fn env_override_wins_over_managed_install() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        let managed = write_exe(install_dir, "managed.exe");
        let hash = sha256_file(&managed).expect("hash");
        write_manifest(install_dir, &managed, "1.1.0", &hash);
        let explicit = write_exe(install_dir, "explicit.exe");

        let mut env = BTreeMap::new();
        env.insert(
            MXC_EXECUTABLE_ENV.to_string(),
            explicit.to_string_lossy().into_owned(),
        );
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );

        let resolved = resolve_from(env_of(&env)).expect("env override resolves");
        assert_eq!(resolved.source, MxcExecutableSource::EnvOverride);
        assert_eq!(resolved.path, explicit);
        assert!(
            !resolved.checksum_verified,
            "env override is exempt by design"
        );
        assert_eq!(
            resolved.shadowed,
            Some(MxcExecutableSource::ManagedManifest),
            "snapshot must still show that a managed build exists behind the override"
        );
    }

    #[test]
    fn env_override_pointing_at_a_missing_file_fails_closed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        let managed = write_exe(install_dir, "managed.exe");
        let hash = sha256_file(&managed).expect("hash");
        write_manifest(install_dir, &managed, "1.1.0", &hash);

        let mut env = BTreeMap::new();
        env.insert(
            MXC_EXECUTABLE_ENV.to_string(),
            install_dir.join("nope.exe").to_string_lossy().into_owned(),
        );
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );

        let error = resolve_from(env_of(&env)).expect_err("must not fall back to managed");
        assert_eq!(error.code(), "MXC_EXECUTABLE_MISSING");
    }

    #[test]
    fn instance_override_wins_over_managed_install() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        let managed = write_exe(install_dir, "managed.exe");
        let hash = sha256_file(&managed).expect("hash");
        write_manifest(install_dir, &managed, "1.1.0", &hash);
        let override_exe = write_exe(install_dir, "override.exe");
        std::fs::write(
            install_dir.join(INSTANCE_OVERRIDE_NAME),
            serde_json::json!({ "executable": override_exe.to_string_lossy() }).to_string(),
        )
        .expect("override json");

        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );

        let resolved = resolve_from(env_of(&env)).expect("override resolves");
        assert_eq!(resolved.source, MxcExecutableSource::InstanceOverride);
        assert_eq!(resolved.path, override_exe);
        assert!(!resolved.checksum_verified);
    }

    #[test]
    fn managed_manifest_is_checksum_verified_and_reports_its_version() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        let managed = write_exe(install_dir, "managed.exe");
        let hash = sha256_file(&managed).expect("hash");
        write_manifest(install_dir, &managed, "1.1.0", &hash);

        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );
        let resolved = resolve_from(env_of(&env)).expect("managed resolves");
        assert_eq!(resolved.source, MxcExecutableSource::ManagedManifest);
        assert!(resolved.checksum_verified);
        assert_eq!(resolved.version.as_deref(), Some("1.1.0"));
    }

    #[test]
    fn managed_checksum_mismatch_never_falls_back_to_path() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        let managed = write_exe(install_dir, "managed.exe");
        write_manifest(install_dir, &managed, "1.1.0", "deadbeef");

        // A different, valid PATH install exists — it must not be used instead.
        let path_dir = dir.path().join("path");
        std::fs::create_dir_all(&path_dir).expect("path dir");
        write_exe(&path_dir, WXC_EXEC_NAME);

        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );
        env.insert("PATH".to_string(), path_dir.to_string_lossy().into_owned());

        let error = resolve_from(env_of(&env)).expect_err("tampered managed build must fail");
        assert_eq!(error.code(), "MXC_CHECKSUM_MISMATCH");
    }

    #[test]
    fn invalid_manifest_fails_closed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let install_dir = dir.path();
        std::fs::write(install_dir.join(INSTALL_MANIFEST_NAME), b"{not json").expect("write");
        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            install_dir.to_string_lossy().into_owned(),
        );
        let error = resolve_from(env_of(&env)).expect_err("invalid manifest must fail");
        assert_eq!(error.code(), "MXC_MANIFEST_INVALID");
    }

    #[test]
    fn path_fallback_is_used_only_when_nothing_else_exists() {
        let dir = tempfile::tempdir().expect("tempdir");
        let path_dir = dir.path().join("path");
        std::fs::create_dir_all(&path_dir).expect("path dir");
        let exe = write_exe(&path_dir, WXC_EXEC_NAME);

        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            dir.path()
                .join("empty-install")
                .to_string_lossy()
                .into_owned(),
        );
        env.insert("PATH".to_string(), path_dir.to_string_lossy().into_owned());

        let resolved = resolve_from(env_of(&env)).expect("path fallback");
        assert_eq!(resolved.source, MxcExecutableSource::Path);
        assert_eq!(resolved.path, exe);
        assert!(!resolved.checksum_verified);
    }

    #[test]
    fn nothing_installed_reports_mxc_not_installed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let mut env = BTreeMap::new();
        env.insert(
            MXC_INSTALL_DIR_ENV.to_string(),
            dir.path().to_string_lossy().into_owned(),
        );
        env.insert(
            "PATH".to_string(),
            dir.path().join("empty").to_string_lossy().into_owned(),
        );
        let error = resolve_from(env_of(&env)).expect_err("nothing to resolve");
        assert_eq!(error.code(), "MXC_NOT_INSTALLED");
    }

    /// The probe gate and the launch resolver must agree on the same env.
    /// A bare `wxc-exec.exe` must look unavailable to both the probe (OS/PATH
    /// lookup) and `resolve_from` (literal `is_file`), so pinning the probe result
    /// cannot make job start 501 with `MXC_EXECUTABLE_MISSING`.
    #[test]
    fn probe_gate_agrees_with_launch_resolver() {
        let bare = |key: &str| match key {
            MXC_EXECUTABLE_ENV => Some(WXC_EXEC_NAME.to_string()),
            other => std::env::var(other).ok(),
        };
        let probed = resolve_answering_probe_from(bare);
        let launched = resolve_from(bare);
        eprintln!("[mxc] bare probe={probed:?} launch={launched:?}");
        assert_eq!(probed, None, "bare name must not look available");
        assert!(
            matches!(launched, Err(MxcResolveError::EnvOverrideMissing(_))),
            "launch resolver must reject the bare name"
        );

        // Live env: a probe result must be the exact file the launch resolver returns;
        // a resolver error must make the probe unavailable. "Installed but not answering
        // --probe" (Ok launch, None probe) is a legitimate state, not a divergence.
        let probed = resolve_answering_probe();
        match (resolve_mxc_executable(), &probed) {
            (Ok(resolved), Some(path)) => {
                eprintln!(
                    "[mxc] live probe={path:?} launch={:?} source={:?}",
                    resolved.path, resolved.source
                );
                assert_eq!(*path, resolved.path, "probe must resolve the launch path");
                assert!(path.is_file(), "pinned value must be a literal file");
            }
            (Ok(resolved), None) => {
                eprintln!(
                    "[mxc] installed but not answering --probe: {:?}",
                    resolved.path
                );
            }
            (Err(_), None) => {}
            (Err(error), Some(path)) => {
                panic!("probe said Some({path:?}) while launch resolver errored: {error:?}")
            }
        }
    }
}
