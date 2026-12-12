pub const MXC_SDK_VERSION: &str = "1.1.0";

/// IsolationSession lifecycle is published at `0.9.0-alpha`; one-shot
/// ProcessContainer requests use `1.0.0`. Keeping them as separate constants
/// prevents a ProcessContainer policy upgrade from silently changing the
/// IsolationSession contract.
pub const MXC_SDK_CREATE_CONTRACT_VERSION: &str = "1.0.0";

pub const MXC_SDK_ISOLATION_SESSION_CONTRACT_VERSION: &str = "0.9.0-alpha";

pub const MXC_PARENT_READONLY_CHILD_READWRITE_PRIORITY: &str = "child-write-wins";

pub const SDK_UNAVAILABLE_CODE: &str = "MXC_SDK_UNAVAILABLE";

pub const SDK_UNSUPPORTED_CODE: &str = "UNSUPPORTED";

pub const SDK_TRANSIENT_CODE: &str = "MXC_SDK_TRANSIENT";

pub const SDK_INVALID_CODE: &str = "MXC_SDK_INVALID";

pub const SDK_ALREADY_GONE_CODE: &str = "MXC_SDK_ALREADY_GONE";
