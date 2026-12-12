/// Explicit operator override; highest priority and checksum-exempt by design.
pub const MXC_EXECUTABLE_ENV: &str = "XIHE_MXC_EXECUTABLE";

/// Product-owned install directory. Shared with CP so both processes agree.
pub const MXC_INSTALL_DIR_ENV: &str = "XIHE_WORKSPACE_MXC_INSTALL_DIR";

pub const WXC_EXEC_NAME: &str = "wxc-exec.exe";

pub const INSTALL_MANIFEST_NAME: &str = "install.json";

pub const INSTANCE_OVERRIDE_NAME: &str = "override.json";
