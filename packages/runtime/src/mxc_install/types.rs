use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MxcExecutableSource {
    /// `XIHE_MXC_EXECUTABLE` — operator escape hatch, checksum intentionally skipped.
    EnvOverride,
    /// `<installDir>/override.json` — instance-level path chosen by the instance owner.
    InstanceOverride,
    /// `<installDir>/install.json` — product-managed version, checksum enforced.
    ManagedManifest,
    /// `wxc-exec.exe` found on PATH — somebody else's install, not version controlled.
    Path,
}

impl MxcExecutableSource {
    pub fn as_wire(self) -> &'static str {
        match self {
            Self::EnvOverride => "env(override)",
            Self::InstanceOverride => "instance(override)",
            Self::ManagedManifest => "managed",
            Self::Path => "path",
        }
    }
}

#[derive(Debug, Clone)]
pub struct ResolvedMxcExecutable {
    pub path: PathBuf,
    pub source: MxcExecutableSource,
    /// Only the managed manifest knows a version; everything else is "unknown".
    pub version: Option<String>,
    /// True only when a manifest checksum was verified successfully.
    pub checksum_verified: bool,
    /// The source that would have answered if no higher-priority source existed.
    /// Used by the CP snapshot so `env(override)` is visible next to `managed`.
    pub shadowed: Option<MxcExecutableSource>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MxcResolveError {
    EnvOverrideMissing(PathBuf),
    OverrideInvalid(String),
    InstanceOverrideMissing(PathBuf),
    ManifestInvalid(String),
    ChecksumMismatch { expected: String, actual: String },
    NotFound,
}

impl MxcResolveError {
    /// Stable, user-readable code surfaced by the capability probe / job start.
    pub fn code(&self) -> &'static str {
        match self {
            Self::EnvOverrideMissing(_) => "MXC_EXECUTABLE_MISSING",
            Self::OverrideInvalid(_) => "MXC_OVERRIDE_INVALID",
            Self::InstanceOverrideMissing(_) => "MXC_INSTANCE_OVERRIDE_MISSING",
            Self::ManifestInvalid(_) => "MXC_MANIFEST_INVALID",
            Self::ChecksumMismatch { .. } => "MXC_CHECKSUM_MISMATCH",
            Self::NotFound => "MXC_NOT_INSTALLED",
        }
    }
}

impl fmt::Display for MxcResolveError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::EnvOverrideMissing(path) => write!(
                f,
                "{} points at {}, which is not a file",
                MXC_EXECUTABLE_ENV,
                path.display()
            ),
            Self::OverrideInvalid(detail) => write!(f, "instance override unreadable: {detail}"),
            Self::InstanceOverrideMissing(path) => {
                write!(
                    f,
                    "instance override points at {}, which is not a file",
                    path.display()
                )
            }
            Self::ManifestInvalid(detail) => write!(f, "managed manifest invalid: {detail}"),
            Self::ChecksumMismatch { expected, actual } => write!(
                f,
                "managed executable checksum mismatch (expected {expected}, got {actual})"
            ),
            Self::NotFound => write!(f, "no managed, overridden or PATH MXC installation found"),
        }
    }
}

impl std::error::Error for MxcResolveError {}

#[derive(Debug, Deserialize)]
pub(crate) struct InstallManifest {
    pub(crate) version: String,
    pub(crate) executable: String,
    pub(crate) sha256: String,
}

#[derive(Debug, Deserialize)]
pub(crate) struct InstanceOverride {
    pub(crate) executable: String,
}
